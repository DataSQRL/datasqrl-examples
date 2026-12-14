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
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class DeleteDuplicatedDataTest {

  @TempDir Path warehouseDir;
  private String warehouse;

  @BeforeEach
  void setUp() throws IOException {
    warehouse = "file://" + warehouseDir;
    IcebergTestTable.create(warehouse);
    // account 1: pending buckets 10 and 20; account 2: base bucket 0 and pending bucket 10
    IcebergTestTable.writeFile(warehouse, 1L, 10L, "1-old");
    IcebergTestTable.writeFile(warehouse, 1L, 20L, "1-new");
    IcebergTestTable.writeFile(warehouse, 2L, 0L, "2-base");
    IcebergTestTable.writeFile(warehouse, 2L, 10L, "2-old");
  }

  @Test
  void deletesPendingBucketsUpToMaxAndKeepsBase() throws IOException {
    IcebergTestTable.writeFile(warehouse, 1L, 0L, "1-base");

    assertTrue(delete("1", 10L, false));

    assertEquals(List.of("1/0", "1/20", "2/0", "2/10"), IcebergTestTable.livePartitions(warehouse));
  }

  @Test
  void skipsDeleteWhenNoBaseExists() throws IOException {
    assertFalse(delete("1", 10L, false));

    assertEquals(
        List.of("1/10", "1/20", "2/0", "2/10"), IcebergTestTable.livePartitions(warehouse));
  }

  @Test
  void eightArgumentCallKeepsTheBaseGuard() throws IOException {
    var fn = new delete_duplicated_data();

    assertFalse(fn.eval(warehouse, CATALOG_TYPE, CATALOG_NAME, DB, TABLE, PARTITION_COL, "1", 10L));

    assertEquals(
        List.of("1/10", "1/20", "2/0", "2/10"), IcebergTestTable.livePartitions(warehouse));
  }

  @Test
  void emptyResultPurgesBaseTogetherWithPendingBuckets() throws IOException {
    assertTrue(delete("2", 10L, true));

    assertEquals(List.of("1/10", "1/20"), IcebergTestTable.livePartitions(warehouse));
  }

  @Test
  void emptyResultNeedsNoBase() throws IOException {
    assertTrue(delete("1", 10L, true));

    assertEquals(List.of("1/20", "2/0", "2/10"), IcebergTestTable.livePartitions(warehouse));
  }

  private boolean delete(String partitionId, long maxTimeBucket, boolean emptyResult) {
    return new delete_duplicated_data()
        .eval(
            warehouse,
            CATALOG_TYPE,
            CATALOG_NAME,
            DB,
            TABLE,
            PARTITION_COL,
            partitionId,
            maxTimeBucket,
            emptyResult);
  }
}
