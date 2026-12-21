# Iceberg and Lake Formation test job

Staging E2E job for cloud-frontend's Lake Formation test: a streaming Flink job reads the 100 rows of
`addresses.jsonl` and writes them to Iceberg and to Postgres.

- `AddressArchive` is hinted to Iceberg. The planner stores the source rows, `_Addresses`, as the Iceberg table
  `<deployment>__addresses` in the data group's Glue database, and serves `AddressArchive` from it through DuckDB.
  The first deployment of the project promotes a view of that table, `<project>__addresses`, which a Lake
  Formation reader queries through Athena. The DuckDB endpoint cannot read the Glue warehouse yet. A table hinted
  `no_query` would not help: with no endpoint and no other reader, it is dropped from the plan.
- `AddressByCity` is computed by Postgres (`engine(postgres)`) and served by the API. The API is also what makes
  the first deployment promote itself, so the view exists without a manual promote. Iceberg next to the API
  needs a query engine, hence `duckdb`.

The doc comment on `CREATE TABLE Addresses` in `connectors/tables.sqrl` describes the table and its columns. The platform
publishes it as the view's description and column comments in Glue, and the cloud-frontend test compares them word for
word. A doc comment on the `IMPORT` does not reach the Iceberg plan.

`addresses.jsonl` is `iceberg-batch`'s fixture without `zip`: schema inference types it as a number, which would
drop leading zeros (`03301` → `3301`) in the table and the view.

The file source keeps watching the file (`source.monitor-interval`), so the job keeps running after it read the rows.
The package sets the warehouse and `catalog-impl`; the platform picks the Glue database and table names.

`dogbsmi4nm1iqq0ue` in the warehouse path is the data group key of the staging E2E org `frontend-test-datasqrl`
(the `cc-<key>` part of its Kubernetes namespaces). Update it if that data group is recreated, or to deploy the job
in another org.
