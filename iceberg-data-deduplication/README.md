# Iceberg Data Deduplication

- **Builds:** lake maintenance for operational pipelines: batch jobs that compact and deduplicate an Iceberg table that a CDC pipeline keeps appending to.
- **Shows:** Iceberg · batch
- **Built with:** SQRL compiled to Flink in batch mode, with Java user-defined functions that read Iceberg partition metadata and delete compacted files.

Operational pipelines that capture changes (CDC) from a database append every change to the lake. The table then holds many versions of each row, spread across many small files, and every reader has to deduplicate them. This example runs as scheduled batch jobs next to such a pipeline and keeps the table clean: one current version per key, in fewer, larger files.

## How it works

The `DedupData` table has the primary key (`account_id`, `id`) and is partitioned by `account_id`, `id` and `time_bucket`; the jobs treat `account_id` as the partition column (`partitionCol`). New data lands in buckets greater than 0; bucket 0 holds the compacted, deduplicated data. Three jobs work on it:

| Job | Script | What it does |
| --- | --- | --- |
| Generate data | [`datagen.sqrl`](datagen.sqrl) | Writes sample CDC records from [`tables/min_source_records.jsonl`](tables/min_source_records.jsonl) into `DedupData`, each in a time bucket. |
| Compact | [`data_compaction.sqrl`](data_compaction.sqrl) | Reads the partition sizes, scores each partition by how much new data it holds, and picks the partitions to compact within a size budget. The highest-scoring partition is always picked; if it is over the budget on its own, only its oldest buckets that fit are compacted. For the picked partitions it keeps the latest row for each value of `distinctKeyCol` (ordered by `timestampCol`), drops the keys that `deleteFlagCol` marks as deleted, and overwrites bucket 0 with the result. The shipped packages set `distinctKeyCol` to `account_id`, so one row per account survives. It records each compaction in the `CompactionTracker` table. |
| Delete | [`data_delete.sqrl`](data_delete.sqrl) | Reads `CompactionTracker` and, once a compaction has committed, deletes the now-duplicated data in the compacted partitions' newer buckets. It first checks that the partition has a bucket 0, so that data is never deleted without a compacted copy. If the compaction left no rows because every key was deleted, it deletes bucket 0 as well. It records the outcome in `CompactionTracker`. |

The user-defined functions in [`udfs`](udfs) talk to the Iceberg catalog directly: `read_partition_sizes`, `delete_duplicated_data`, and the pair `plan_iceberg_scan` and `read_iceberg_split`, which read only the data files of the picked partitions. The prebuilt JAR is checked in; rebuild it with `mvn package` in that folder.

Everything that is specific to a table is a script parameter in the package files: the catalog and table, the key, partition, time bucket and timestamp columns, an optional delete-flag column, the bucket size, and the compaction size budget. Point the parameters at your own table to reuse the jobs.

These parameters are optional:

| Parameter | Job | Effect |
| --- | --- | --- |
| `deleteFlagCol` | Compact | A boolean column or expression, for example `op = 'D'`. A key whose latest row matches it is removed. On equal timestamps the matching row wins. |
| `sortKey` | Compact | Extra sort columns for the rewritten data, after the partition column. |
| `skipGlobalSort` | Compact | Set to `true` to write the compacted data unsorted. The sort runs in a single task, which is slow for large partitions. |
| `timeBucketIsDate` | Compact | Set to `true` when the time buckets are `yyyyMMdd` numbers, in the Flink session time zone. By default they are epoch milliseconds. |
| `rowTypeString` | Compact | The table's columns with their Flink types, in table order. When it is set, the job reads only the files of the picked partitions. Without it, the job scans the whole table and drops the other rows at a join. [`data_compaction_package_planned_scan.json`](data_compaction_package_planned_scan.json) sets it for the sample table. |
| `stopDeleteFilter` | Delete | An extra SQL condition on the tracker rows, for example `AND action_time > NOW() - INTERVAL '7' DAY`, to stop retrying old deletes. |

`CompactionTracker` holds one row per compaction and one per delete attempt:

| `action` | Written by | Meaning |
| --- | --- | --- |
| `overwrite` | Compact | Bucket 0 was rewritten from the buckets up to `max_time_bucket`. |
| `overwrite_empty` | Compact | Every key in the buckets up to `max_time_bucket` ended as a delete, so nothing was written. |
| `delete` | Delete | The buckets up to `max_time_bucket` were deleted. After `overwrite_empty`, bucket 0 was deleted too. |
| `delete_failed`, `delete_failed_empty` | Delete | The delete did not happen, for example because bucket 0 is missing. The next run tries again. |

| Package files | Catalog |
| --- | --- |
| `*_package_local.json` | Hadoop catalog in the local `sqrl-iceberg-data` directory |
| `*_package_test.json` | AWS Glue catalog with an S3 warehouse; needs AWS credentials |

## Run locally

Run the three jobs in order from this directory:

```bash
docker run -it --rm -p 8081:8081 -p 8888:8888 -p 9092:9092 -v $PWD:/workspace datasqrl/cmd:latest run datagen_package_local.json
docker run -it --rm -p 8081:8081 -p 8888:8888 -p 9092:9092 -v $PWD:/workspace datasqrl/cmd:latest run data_compaction_package_local.json
docker run -it --rm -p 8081:8081 -p 8888:8888 -p 9092:9092 -v $PWD:/workspace datasqrl/cmd:latest run data_delete_package_local.json
```

To read only the picked partitions, pass the overlay package as well:

```bash
docker run -it --rm -p 8081:8081 -p 8888:8888 -p 9092:9092 -v $PWD:/workspace datasqrl/cmd:latest run data_compaction_package_local.json data_compaction_package_planned_scan.json
```

The Iceberg data is written to `sqrl-iceberg-data`. Run `data_compaction` again to see that partitions which were already compacted are skipped: compaction only picks up a partition's data in time buckets later than the last bucket it compacted. Rerunning `datagen` does not count as new data, because it writes the same records into the same buckets.

To compile a job without running it, replace `run` with `compile`.

To run against AWS Glue and S3, use the `*_package_test.json` files and pass your AWS credentials with `-e AWS_ACCESS_KEY_ID -e AWS_SECRET_ACCESS_KEY -e AWS_REGION`.

## Build this with the DataSQRL plugin

Install the [DataSQRL plugin](https://github.com/DataSQRL/datasqrl-plugin) in Claude Code, Codex, Cursor, or Copilot, then paste this prompt:

```text
Build a DataSQRL batch job that compacts an Iceberg table written by a CDC pipeline. The table
is partitioned by account_id, id and a time bucket. Keep only the latest row per account_id by
timestamp, rewrite the compacted partitions, and track every compaction in a separate Iceberg
table so a second job can delete the duplicated data once the compaction has committed.
```
