# Iceberg and Lake Formation test job

Staging E2E job for cloud-frontend's Lake Formation test: a streaming Flink job reads the 100 rows of
`addresses.jsonl` and writes them twice.

- `addressarchive` goes to Iceberg. The platform registers it in the data group's Glue database, and the first
  deployment of the project promotes a view of it, `<project>_addressarchive`, which a Lake Formation reader
  queries through Athena. Its API endpoint reads through DuckDB, which cannot read the Glue warehouse yet. It
  stays an endpoint because a table without one (`no_query`) and without other readers is dropped from the plan.
- `addressbycity` is computed by Postgres (`engine(postgres)`) and served by the API. The API is also what makes
  the first deployment promote itself, so the view exists without a manual promote. Iceberg next to the API
  needs a query engine, hence `duckdb`.

The file source keeps watching the file (`source.monitor-interval`), so the job keeps running after it read the rows.
The package sets the warehouse and `catalog-impl`; the platform picks the Glue database and table names.

`dpui1pa7to9i1daka` in the warehouse path is the data group key of the org the job is deployed in (the `cc-<key>`
part of its Kubernetes namespaces). Update it for another data group.
