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

import com.google.auto.service.AutoService;
import java.util.function.Function;
import javax.annotation.Nullable;
import org.apache.flink.table.annotation.DataTypeHint;
import org.apache.flink.table.annotation.FunctionHint;
import org.apache.flink.table.functions.TableFunction;
import org.apache.flink.types.Row;
import org.apache.iceberg.ScanTaskParser;
import org.apache.iceberg.Table;
import org.apache.iceberg.expressions.Expressions;
import org.apache.iceberg.types.Type;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

@AutoService(TableFunction.class)
public class plan_iceberg_scan extends TableFunction<Row> {

  private static final Logger LOG = LoggerFactory.getLogger(plan_iceberg_scan.class);

  /**
   * Plans an Iceberg scan for one compaction target and emits one row per file scan task,
   * serialized as JSON. The partition and time-bucket predicates are applied at manifest level
   * inside Iceberg's own planning, so only files whose partition values satisfy
   * {@code partitionCol = partitionValue AND timeBucketCol <= maxTimeBucket} are ever planned -
   * unlike a SQL join predicate, which this connector cannot push into the scan.
   *
   * <p>The emitted tasks are self-contained (data file, delete files, residual, schema), so the
   * companion reader {@code read_iceberg_split} opens the referenced files directly without
   * re-scanning the table - results stay consistent even if new snapshots commit in between.
   *
   * @param warehouse The warehouse path or URI for the catalog
   * @param catalogType The type of catalog (optional, e.g., "hadoop", "hive")
   * @param catalogName The name of the catalog
   * @param databaseName The database/schema name (optional)
   * @param tableName The name of the table to scan
   * @param partitionColName The primary partition column name
   * @param partitionValue The partition value to scan, as a string (cast per the table schema)
   * @param timeBucketColName The time-bucket partition column name
   * @param maxTimeBucket Upper bound (inclusive) on the time bucket; the base bucket 0 is included
   */
  @FunctionHint(output = @DataTypeHint("ROW<split_json STRING, file_size_bytes BIGINT>"))
  public void eval(
      String warehouse,
      @Nullable String catalogType,
      String catalogName,
      @Nullable String databaseName,
      String tableName,
      String partitionColName,
      String partitionValue,
      String timeBucketColName,
      Long maxTimeBucket) {

    if (warehouse == null
        || catalogName == null
        || tableName == null
        || partitionColName == null
        || partitionValue == null
        || timeBucketColName == null
        || maxTimeBucket == null) {
      LOG.warn("plan_iceberg_scan called with a null argument; emitting no splits");
      return;
    }

    Function<Table, Void> planFn =
        table -> {
          var partitionType = table.schema().findType(partitionColName);
          var typedValue = castStringToColumnType(partitionValue, partitionType);
          var filter =
              Expressions.and(
                  Expressions.equal(partitionColName, typedValue),
                  Expressions.lessThanOrEqual(timeBucketColName, maxTimeBucket));

          try (var tasks = table.newScan().filter(filter).planFiles()) {
            for (var task : tasks) {
              collect(Row.of(ScanTaskParser.toJson(task), task.file().fileSizeInBytes()));
            }
          } catch (Exception e) {
            throw new RuntimeException(
                "Failed to plan scan for %s=%s of table %s"
                    .formatted(partitionColName, partitionValue, tableName),
                e);
          }
          return null;
        };

    CatalogUtils.executeInCatalog(
        warehouse, catalogType, catalogName, databaseName, tableName, planFn);
  }

  private Object castStringToColumnType(String value, Type type) {
    if (type == null) {
      return value;
    }
    switch (type.typeId()) {
      case STRING:
        return value;
      case INTEGER:
        return Integer.parseInt(value);
      case LONG:
        return Long.parseLong(value);
      case DOUBLE:
        return Double.parseDouble(value);
      case FLOAT:
        return Float.parseFloat(value);
      case BOOLEAN:
        return Boolean.parseBoolean(value);
      default:
        return value;
    }
  }
}
