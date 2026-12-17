/*
 * Copyright © 2025 DataSQRL (contact@datasqrl.com)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.myudf;

import java.io.IOException;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import org.apache.flink.table.functions.TableFunction;
import org.apache.flink.types.Row;
import org.apache.flink.util.Collector;
import org.apache.hadoop.conf.Configuration;
import org.apache.iceberg.DataFile;
import org.apache.iceberg.FileFormat;
import org.apache.iceberg.PartitionKey;
import org.apache.iceberg.PartitionSpec;
import org.apache.iceberg.Schema;
import org.apache.iceberg.Table;
import org.apache.iceberg.catalog.TableIdentifier;
import org.apache.iceberg.data.GenericFileWriterFactory;
import org.apache.iceberg.data.GenericRecord;
import org.apache.iceberg.data.InternalRecordWrapper;
import org.apache.iceberg.encryption.EncryptedFiles;
import org.apache.iceberg.hadoop.HadoopCatalog;
import org.apache.iceberg.types.Types;

/** A small Iceberg table in a local Hadoop catalog, partitioned like the example's data table. */
final class IcebergTestTable {

  static final String CATALOG_TYPE = "hadoop";
  static final String CATALOG_NAME = "test_catalog";
  static final String DB = "testdb";
  static final String TABLE = "dedup_test";
  static final String PARTITION_COL = "account_id";
  static final String TIME_BUCKET_COL = "time_bucket";

  static final LocalDateTime EVENT_TIME = LocalDateTime.of(2025, 1, 1, 12, 0);
  static final OffsetDateTime INGESTED_AT =
      OffsetDateTime.of(2025, 1, 1, 12, 0, 0, 0, ZoneOffset.UTC);

  private static final Schema SCHEMA =
      new Schema(
          Types.NestedField.required(1, "account_id", Types.LongType.get()),
          Types.NestedField.optional(2, "record_id", Types.StringType.get()),
          Types.NestedField.optional(3, "event_time", Types.TimestampType.withoutZone()),
          Types.NestedField.optional(
              4,
              "attributes",
              Types.MapType.ofOptional(10, 11, Types.StringType.get(), Types.StringType.get())),
          Types.NestedField.optional(5, "is_deleted", Types.BooleanType.get()),
          Types.NestedField.optional(6, "ingested_at", Types.TimestampType.withZone()),
          Types.NestedField.optional(7, "time_bucket", Types.LongType.get()));

  private static final PartitionSpec SPEC =
      PartitionSpec.builderFor(SCHEMA).identity(PARTITION_COL).identity(TIME_BUCKET_COL).build();

  static void create(String warehouse) throws IOException {
    try (var catalog = new HadoopCatalog(new Configuration(), warehouse)) {
      catalog.createTable(TableIdentifier.of(DB, TABLE), SCHEMA, SPEC);
    }
  }

  /** Appends one data file holding one row to the partition (accountId, timeBucket). */
  static void writeFile(String warehouse, long accountId, long timeBucket, String recordId)
      throws IOException {
    try (var catalog = new HadoopCatalog(new Configuration(), warehouse)) {
      var table = catalog.loadTable(TableIdentifier.of(DB, TABLE));
      table.newAppend().appendFile(writeDataFile(table, accountId, timeBucket, recordId)).commit();
    }
  }

  /** Returns "accountId/timeBucket" for every live data file, sorted. */
  static List<String> livePartitions(String warehouse) throws IOException {
    var partitions = new ArrayList<String>();
    try (var catalog = new HadoopCatalog(new Configuration(), warehouse)) {
      var table = catalog.loadTable(TableIdentifier.of(DB, TABLE));
      try (var tasks = table.newScan().planFiles()) {
        for (var task : tasks) {
          var partition = task.file().partition();
          partitions.add(partition.get(0, Long.class) + "/" + partition.get(1, Long.class));
        }
      }
    }
    partitions.sort(null);
    return partitions;
  }

  static List<Row> collectorFor(TableFunction<Row> fn) {
    var collected = new ArrayList<Row>();
    fn.setCollector(
        new Collector<>() {
          @Override
          public void collect(Row record) {
            collected.add(record);
          }

          @Override
          public void close() {}
        });
    return collected;
  }

  private static DataFile writeDataFile(
      Table table, long accountId, long timeBucket, String recordId) throws IOException {
    // Use the table's own schema and spec: createTable reassigns the field ids.
    var schema = table.schema();
    var spec = table.spec();
    var record = GenericRecord.create(schema);
    record.setField("account_id", accountId);
    record.setField("record_id", recordId);
    record.setField("event_time", EVENT_TIME);
    var attributes = new HashMap<String, String>();
    attributes.put("k", "v");
    record.setField("attributes", attributes);
    record.setField("is_deleted", false);
    record.setField("ingested_at", INGESTED_AT);
    record.setField("time_bucket", timeBucket);

    var partitionKey = new PartitionKey(spec, schema);
    partitionKey.partition(new InternalRecordWrapper(schema.asStruct()).wrap(record));

    var location =
        table.locationProvider().newDataLocation(spec, partitionKey, recordId + ".parquet");
    var outputFile = EncryptedFiles.plainAsEncryptedOutput(table.io().newOutputFile(location));

    var writerFactory =
        new GenericFileWriterFactory.Builder(table).dataFileFormat(FileFormat.PARQUET).build();
    try (var writer = writerFactory.newDataWriter(outputFile, spec, partitionKey)) {
      writer.write(record);
      writer.close();
      return writer.toDataFile();
    }
  }

  private IcebergTestTable() {
    throw new UnsupportedOperationException();
  }
}
