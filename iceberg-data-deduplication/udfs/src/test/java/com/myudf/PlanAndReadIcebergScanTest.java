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

import static com.myudf.IcebergTestTable.CATALOG_NAME;
import static com.myudf.IcebergTestTable.CATALOG_TYPE;
import static com.myudf.IcebergTestTable.DB;
import static com.myudf.IcebergTestTable.PARTITION_COL;
import static com.myudf.IcebergTestTable.TABLE;
import static com.myudf.IcebergTestTable.TIME_BUCKET_COL;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.apache.flink.types.Row;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PlanAndReadIcebergScanTest {

  private static final String ROW_TYPE =
      "account_id BIGINT NOT NULL, record_id STRING, event_time TIMESTAMP(6),"
          + " attributes MAP<STRING, STRING>, is_deleted BOOLEAN,"
          + " ingested_at TIMESTAMP(6) WITH LOCAL TIME ZONE, time_bucket BIGINT";

  @TempDir Path warehouseDir;
  private String warehouse;

  @BeforeEach
  void setUp() throws IOException {
    warehouse = "file://" + warehouseDir;
    IcebergTestTable.create(warehouse);
    // account 1: base bucket 0 and pending buckets 10 and 20; account 2: pending bucket 10
    IcebergTestTable.writeFile(warehouse, 1L, 0L, "1-base");
    IcebergTestTable.writeFile(warehouse, 1L, 10L, "1-old");
    IcebergTestTable.writeFile(warehouse, 1L, 20L, "1-new");
    IcebergTestTable.writeFile(warehouse, 2L, 10L, "2-old");
  }

  @Test
  void plansOnlyMatchingPartitionsAndReadsTheirRows() {
    var splits = plan("1", 10L);

    // bucket 0 and bucket 10 of account 1 qualify; its bucket 20 and all of account 2 are pruned
    assertEquals(2, splits.size());

    var rows = read(splits, ROW_TYPE);
    var recordIds = rows.stream().map(r -> (String) r.getField(1)).collect(Collectors.toSet());
    assertEquals(Set.of("1-base", "1-old"), recordIds);

    for (var row : rows) {
      assertEquals(7, row.getArity());
      assertEquals(1L, row.getField(0));
      assertEquals(IcebergTestTable.EVENT_TIME, row.getField(2));
      assertEquals(Map.of("k", "v"), row.getField(3));
      assertEquals(Boolean.FALSE, row.getField(4));
      assertEquals(IcebergTestTable.INGESTED_AT.toInstant(), row.getField(5));
      assertTrue((Long) row.getField(6) <= 10L);
    }
  }

  @Test
  void emitsNoSplitsWhenNothingMatches() {
    assertEquals(0, plan("3", 99L).size());
  }

  @Test
  void narrowRowTypeReadsOnlyDeclaredColumns() {
    var rows =
        read(plan("1", 10L), "account_id BIGINT NOT NULL, record_id STRING, is_deleted BOOLEAN");

    assertEquals(2, rows.size());
    for (var row : rows) {
      assertEquals(3, row.getArity());
      assertEquals(1L, row.getField(0));
      assertEquals(Boolean.FALSE, row.getField(2));
    }
  }

  private List<Row> plan(String partitionValue, long maxTimeBucket) {
    var fn = new plan_iceberg_scan();
    var collected = IcebergTestTable.collectorFor(fn);
    fn.eval(
        warehouse,
        CATALOG_TYPE,
        CATALOG_NAME,
        DB,
        TABLE,
        PARTITION_COL,
        partitionValue,
        TIME_BUCKET_COL,
        maxTimeBucket);
    return collected;
  }

  private List<Row> read(List<Row> splits, String rowType) {
    var fn = new read_iceberg_split();
    var collected = IcebergTestTable.collectorFor(fn);
    try {
      for (var split : splits) {
        fn.eval(
            warehouse, CATALOG_TYPE, CATALOG_NAME, DB, TABLE, rowType, (String) split.getField(0));
      }
      fn.close();
    } catch (Exception e) {
      throw new RuntimeException(e);
    }
    return collected;
  }
}
