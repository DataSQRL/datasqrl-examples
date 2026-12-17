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
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import javax.annotation.Nullable;
import org.apache.flink.table.functions.ScalarFunction;
import org.apache.iceberg.DataFile;
import org.apache.iceberg.PartitionField;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.apache.iceberg.PartitionSpec;
import org.apache.iceberg.Table;
import org.apache.iceberg.expressions.Expression;
import org.apache.iceberg.expressions.Expressions;
import org.apache.iceberg.types.Type;

@AutoService(ScalarFunction.class)
public class delete_duplicated_data extends ScalarFunction {

  private static final Logger LOG = LoggerFactory.getLogger(delete_duplicated_data.class);

  private static final String DEFAULT_TIME_BUCKET = "time_bucket";

  /**
   * Backward-compatible overload for callers that don't distinguish an empty compaction result.
   * Equivalent to {@code eval(..., maxTimeBucket, false)}: the time_bucket=0 base-existence guard
   * is enforced as before.
   */
  public boolean eval(
      String warehouse,
      @Nullable String catalogType,
      String catalogName,
      @Nullable String databaseName,
      String tableName,
      String partitionColName,
      String partitionId,
      Long maxTimeBucket) {
    return eval(
        warehouse,
        catalogType,
        catalogName,
        databaseName,
        tableName,
        partitionColName,
        partitionId,
        maxTimeBucket,
        Boolean.FALSE);
  }

  /**
   * Deletes duplicated data from an Iceberg table based on partition and time bucket constraints.
   *
   * @param warehouse        The warehouse path or URI for the catalog
   * @param catalogType      The type of catalog (optional, e.g., "hadoop", "hive")
   * @param catalogName      The name of the catalog
   * @param databaseName     The database/schema name (optional)
   * @param tableName        The name of the Iceberg table to delete from
   * @param partitionColName The partition column name used to identify duplicated data
   * @param partitionId      The partition column value to match for deletion
   * @param maxTimeBucket    The maximum time bucket value (inclusive) for records to delete
   * @param emptyResult      True when the upstream compaction run produced no surviving rows for
   *                         this partition (every pending record's terminal state was a soft
   *                         delete). In that case Iceberg's dynamic overwrite never wrote a new
   *                         base, so the time_bucket=0 base-existence guard is skipped, and the
   *                         delete additionally purges time_bucket=0 for this partition - any
   *                         pre-existing base still holds the rows that were just deleted, and
   *                         with no surviving data there is nothing left to keep. Null is treated
   *                         as false.
   * @return true if deletion was successful, false otherwise
   */
  public boolean eval(
      String warehouse,
      @Nullable String catalogType,
      String catalogName,
      @Nullable String databaseName,
      String tableName,
      String partitionColName,
      String partitionId,
      Long maxTimeBucket,
      @Nullable Boolean emptyResult) {

    var invalid = new ArrayList<String>();
    if (warehouse == null) invalid.add("warehouse");
    if (catalogName == null) invalid.add("catalogName");
    if (maxTimeBucket == null) invalid.add("maxTimeBucket");
    if (tableName == null) invalid.add("tableName");
    if (partitionColName == null) invalid.add("partitionColName");
    if (partitionId == null) invalid.add("partitionId");
    if (!invalid.isEmpty()) {
      LOG.warn("Invalid arguments: {}", invalid);
      return false;
    }

    var purgeBase = Boolean.TRUE.equals(emptyResult);

    try {
      Function<Table, Boolean> delFn =
          table -> {
            var spec = table.spec();
            var timeBucketCol = findTimeBucketColumn(spec, Set.of(partitionColName));

            if (timeBucketCol == null) {
              return false;
            }

            if (!purgeBase
                && !baseExistsForPartition(table, partitionColName, partitionId, timeBucketCol)) {
              LOG.warn(
                  "No time_bucket=0 base rows found for {}={}; skipping delete this run so"
                      + " pending data isn't purged before a compacted copy exists",
                  partitionColName, partitionId);
              return false;
            }

            if (purgeBase) {
              LOG.info(
                  "Partition {}={} compacted to an empty result set; purging base together with"
                      + " pending buckets <= {}",
                  partitionColName, partitionId, maxTimeBucket);
            }

            var delExpr = buildGeneralizedPartitionDelete(
                spec,
                Set.of(Map.of(partitionColName, partitionId)),
                timeBucketCol,
                maxTimeBucket,
                purgeBase);

            var delFiles = table.newDelete().deleteFromRowFilter(delExpr);
            delFiles.commit();

            return true;
          };

      return CatalogUtils.executeInCatalog(warehouse, catalogType, catalogName, databaseName, tableName, delFn);

    } catch (Exception e) {
      LOG.warn("Failed to delete partition %s=%s from table %s".formatted(partitionColName, partitionId, tableName), e);
      return false;
    }
  }

  private String findTimeBucketColumn(PartitionSpec spec, Set<String> partitionColumns) {
    // Handle unpartitioned tables
    if (spec.isUnpartitioned()) {
      return null;
    }

    var allPartitionFields = new HashSet<String>();
    for (PartitionField field : spec.fields()) {
      allPartitionFields.add(field.name());
    }

    // Find the time bucket column by removing known partition columns
    var remainingFields = new HashSet<>(allPartitionFields);
    remainingFields.removeAll(partitionColumns);

    if (remainingFields.size() == 1) {
      return remainingFields.iterator().next();

    } else if (remainingFields.contains(DEFAULT_TIME_BUCKET)) {
      return DEFAULT_TIME_BUCKET;
    }

    // Return null if we cannot find the time bucket column
    return null;
  }

  /**
   * Confirms at least one live row exists in the time_bucket = 0 base partition before letting
   * pending (time_bucket &gt; 0) data for the same partition be purged. This is a coarse guard:
   * it proves a base copy exists but not that every pending duplicate is represented in it (a
   * stale base that was never refreshed with the latest pending rows would still pass). Not
   * consulted when purging an empty-result partition - see the {@code emptyResult} eval overload.
   */
  private boolean baseExistsForPartition(
      Table table, String partitionColName, String partitionId, String timeBucketCol) {

    var spec = table.spec();
    Object typedPartitionValue = castValue(spec, partitionColName, partitionId);
    Expression baseFilter = Expressions.and(
        Expressions.equal(partitionColName, typedPartitionValue),
        Expressions.equal(timeBucketCol, 0));

    try (var tasks = table.newScan().filter(baseFilter).planFiles()) {
      for (var task : tasks) {
        var timeBucketValue = extractLongPartitionValue(task.spec(), task.file(), timeBucketCol);
        if (timeBucketValue != null && timeBucketValue == 0L) {
          return true;
        }
      }
    } catch (Exception e) {
      LOG.warn(
          "Failed to verify base data exists for %s=%s, skipping delete this run".formatted(
              partitionColName, partitionId), e);
      return false;
    }
    return false;
  }

  private Long extractLongPartitionValue(PartitionSpec taskSpec, DataFile file, String fieldName) {
    for (int i = 0; i < taskSpec.fields().size(); i++) {
      if (taskSpec.fields().get(i).name().equals(fieldName)) {
        var value = file.partition().get(i, Object.class);
        return value == null ? null : Long.parseLong(value.toString());
      }
    }
    return null;
  }

  /**
   * @param includeBase When true (empty-result purge case), the time_bucket lower bound is
   *                     relaxed from {@code > 0} to {@code >= 0} so the delete also removes the
   *                     stale time_bucket=0 base for this partition, alongside its pending
   *                     buckets through maxTimeBucket. When false, time_bucket=0 is left alone,
   *                     matching the original behaviour.
   */
  private Expression buildGeneralizedPartitionDelete(
      PartitionSpec spec,
      Set<Map<String, String>> partitionMaps,
      String timeBucketCol,
      Long maxTimeBucket,
      boolean includeBase) {

    // Build time bucket conditions
    Expression timeBucketExpr = Expressions.and(
        includeBase
            ? Expressions.greaterThanOrEqual(timeBucketCol, 0)
            : Expressions.greaterThan(timeBucketCol, 0),
        Expressions.lessThanOrEqual(timeBucketCol, maxTimeBucket));

    // If partition maps are empty (only time bucket column), return just time conditions
    if (partitionMaps.isEmpty() ||
        (partitionMaps.size() == 1 && partitionMaps.iterator().next().isEmpty())) {
      return timeBucketExpr;
    }

    // Build OR expression for all partition maps
    Expression partitionExpr = null;
    for (var partitionMap : partitionMaps) {
      if (partitionMap.isEmpty()) {
        // Skip empty partition maps (they would match everything)
        continue;
      }

      Expression andExpr = null;

      // Build AND expression for all columns in this partition map
      for (Map.Entry<String, String> entry : partitionMap.entrySet()) {
        String columnName = entry.getKey();
        String stringValue = entry.getValue();

        // Cast value to appropriate type based on partition field type
        Object typedValue = castValue(spec, columnName, stringValue);
        Expression colExpr = Expressions.equal(columnName, typedValue);

        if (andExpr == null) {
          andExpr = colExpr;
        } else {
          andExpr = Expressions.and(andExpr, colExpr);
        }
      }

      if (andExpr != null) {
        if (partitionExpr == null) {
          partitionExpr = andExpr;
        } else {
          partitionExpr = Expressions.or(partitionExpr, andExpr);
        }
      }
    }

    // Combine with time bucket conditions
    if (partitionExpr == null) {
      return timeBucketExpr;
    } else {
      return Expressions.and(timeBucketExpr, partitionExpr);
    }
  }

  private Object castValue(PartitionSpec spec, String columnName, String stringValue) {
    if (stringValue == null) {
      return null;
    }

    try {
      // Find the partition field type
      for (var field : spec.fields()) {
        if (field.name().equals(columnName)) {
          var fieldType = spec.schema().findType(field.sourceId());
          return castStringToExpectedColumnType(stringValue, fieldType);
        }
      }

      // If partition column not found, return the string value as fallback
      return stringValue;
    } catch (Exception e) {
      // If casting fails, return the string value as fallback
      return stringValue;
    }
  }

  private Object castStringToExpectedColumnType(String value, Type type) {
    if (value == null) {
      return null;
    }

    try {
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
        case DECIMAL:
          // For decimal types, try to parse as double or return string
          try {
            return Double.parseDouble(value);
          } catch (NumberFormatException e) {
            return value;
          }
        default:
          // For other types, use string value
          return value;
      }
    } catch (NumberFormatException e) {
      // If parsing fails, return the original string value
      return value;
    }
  }
}
