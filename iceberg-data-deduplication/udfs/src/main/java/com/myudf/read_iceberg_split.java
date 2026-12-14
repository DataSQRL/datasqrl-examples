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
import java.util.List;
import java.util.Map;
import java.util.Optional;
import javax.annotation.Nullable;
import org.apache.flink.table.catalog.DataTypeFactory;
import org.apache.flink.table.data.RowData;
import org.apache.flink.table.data.conversion.RowRowConverter;
import org.apache.flink.table.functions.FunctionContext;
import org.apache.flink.table.functions.TableFunction;
import org.apache.flink.table.types.DataType;
import org.apache.flink.table.types.inference.TypeInference;
import org.apache.flink.table.types.logical.RowType;
import org.apache.flink.table.types.logical.utils.LogicalTypeParser;
import org.apache.flink.table.types.utils.TypeConversions;
import org.apache.flink.types.Row;
import org.apache.iceberg.BaseCombinedScanTask;
import org.apache.iceberg.CatalogProperties;
import org.apache.iceberg.Schema;
import org.apache.iceberg.ScanTaskParser;
import org.apache.iceberg.Table;
import org.apache.iceberg.TableProperties;
import org.apache.iceberg.aws.glue.GlueCatalog;
import org.apache.iceberg.catalog.Catalog;
import org.apache.iceberg.catalog.TableIdentifier;
import org.apache.iceberg.flink.source.DataIterator;
import org.apache.iceberg.flink.source.RowDataFileScanTaskReader;
import org.apache.iceberg.hadoop.HadoopCatalog;
import org.apache.iceberg.types.Types;

/**
 * Reads one serialized Iceberg file scan task (produced by {@code plan_iceberg_scan}) and emits
 * its rows, with format-version-2 delete files applied. The output row type is declared by the
 * caller as a constant DDL-style string (e.g. {@code 'account_id BIGINT NOT NULL, time_bucket
 * BIGINT'}), which drives both the planner-visible schema and the Iceberg projection - one
 * generic function serves every table this way.
 *
 * <p>Runs once per split row, so parallelism follows however the split rows are distributed -
 * shuffle them (e.g. GROUP BY split_json) before the lateral call to spread file reads across
 * subtasks.
 */
@AutoService(TableFunction.class)
public class read_iceberg_split extends TableFunction<Row> {

  private static final String DEFAULT_DB = "default_database";

  // Per-subtask lazy state: the catalog must stay open while emitted tasks stream file contents,
  // so this does not use CatalogUtils.executeInCatalog (which closes the catalog per call).
  private transient Catalog catalog;
  private transient AutoCloseable catalogCloseable;
  private transient Table table;
  private transient RowDataFileScanTaskReader reader;
  private transient RowRowConverter converter;
  private transient String openedForTable;

  @Override
  public TypeInference getTypeInference(DataTypeFactory typeFactory) {
    var stringType =
        TypeConversions.fromLogicalToDataType(
            LogicalTypeParser.parse("STRING", Thread.currentThread().getContextClassLoader()));
    var argTypes = new ArrayList<DataType>();
    for (int i = 0; i < 7; i++) {
      argTypes.add(stringType);
    }
    return TypeInference.newBuilder()
        .typedArguments(argTypes)
        .outputTypeStrategy(
            callContext -> {
              Optional<String> rowTypeString = callContext.getArgumentValue(5, String.class);
              if (rowTypeString.isEmpty()) {
                return callContext.fail(
                    true, "read_iceberg_split requires the row type argument to be a literal");
              }
              return Optional.of(parseRowType(rowTypeString.get()));
            })
        .build();
  }

  /**
   * @param warehouse The warehouse path or URI for the catalog
   * @param catalogType The type of catalog (optional, e.g., "hadoop", "hive")
   * @param catalogName The name of the catalog
   * @param databaseName The database/schema name (optional)
   * @param tableName The name of the table the split belongs to
   * @param rowTypeString Comma-separated {@code name TYPE} list declaring the output row type;
   *     must be a constant and match the table's schema for the selected columns, in order
   * @param splitJson One serialized file scan task from {@code plan_iceberg_scan}
   */
  public void eval(
      String warehouse,
      @Nullable String catalogType,
      String catalogName,
      @Nullable String databaseName,
      String tableName,
      String rowTypeString,
      String splitJson) {

    if (splitJson == null) {
      return;
    }
    if (warehouse == null || catalogName == null || tableName == null || rowTypeString == null) {
      throw new IllegalArgumentException("read_iceberg_split called with a null argument");
    }

    ensureOpen(warehouse, catalogType, catalogName, databaseName, tableName, rowTypeString);

    var task = ScanTaskParser.fromJson(splitJson, true);
    try (var rows =
        new DataIterator<RowData>(
            reader, new BaseCombinedScanTask(task), table.io(), table.encryption())) {
      while (rows.hasNext()) {
        collect(converter.toExternal(rows.next()));
      }
    } catch (Exception e) {
      throw new RuntimeException(
          "Failed to read split of table %s: %s".formatted(tableName, task.file().location()), e);
    }
  }

  private void ensureOpen(
      String warehouse,
      String catalogType,
      String catalogName,
      String databaseName,
      String tableName,
      String rowTypeString) {

    var tableKey = warehouse + "|" + databaseName + "|" + tableName;
    if (tableKey.equals(openedForTable)) {
      return;
    }
    closeCatalog();

    if ("hadoop".equalsIgnoreCase(catalogType)) {
      var hadoopCatalog =
          new HadoopCatalog(new org.apache.hadoop.conf.Configuration(), warehouse);
      catalog = hadoopCatalog;
      catalogCloseable = hadoopCatalog;
    } else {
      var glueCatalog = new GlueCatalog();
      glueCatalog.initialize(
          catalogName, Map.of(CatalogProperties.WAREHOUSE_LOCATION, warehouse));
      catalog = glueCatalog;
      catalogCloseable = glueCatalog;
    }

    var database = databaseName == null ? DEFAULT_DB : databaseName;
    table = catalog.loadTable(TableIdentifier.of(database, tableName));

    var outputType = parseRowType(rowTypeString);
    var projectedSchema = projectSchema(table.schema(), (RowType) outputType.getLogicalType());
    var nameMapping = table.properties().get(TableProperties.DEFAULT_NAME_MAPPING);

    reader =
        new RowDataFileScanTaskReader(table.schema(), projectedSchema, nameMapping, true, List.of());
    converter = RowRowConverter.create(outputType);
    converter.open(Thread.currentThread().getContextClassLoader());
    openedForTable = tableKey;
  }

  private static DataType parseRowType(String rowTypeString) {
    return TypeConversions.fromLogicalToDataType(
        LogicalTypeParser.parse(
            "ROW<" + rowTypeString + ">", Thread.currentThread().getContextClassLoader()));
  }

  /** Projects the table schema to the declared fields, preserving the declared order. */
  private static Schema projectSchema(Schema tableSchema, RowType rowType) {
    var fields = new ArrayList<Types.NestedField>();
    for (var fieldName : rowType.getFieldNames()) {
      var field = tableSchema.findField(fieldName);
      if (field == null) {
        throw new IllegalArgumentException(
            "Declared output column '%s' does not exist in the Iceberg table schema"
                .formatted(fieldName));
      }
      fields.add(field);
    }
    return new Schema(fields);
  }

  @Override
  public void close() throws Exception {
    closeCatalog();
    super.close();
  }

  private void closeCatalog() {
    openedForTable = null;
    table = null;
    reader = null;
    converter = null;
    if (catalogCloseable != null) {
      try {
        catalogCloseable.close();
      } catch (Exception e) {
        // best effort; nothing actionable at task teardown
      }
      catalogCloseable = null;
      catalog = null;
    }
  }

  @Override
  public void open(FunctionContext context) throws Exception {
    super.open(context);
  }
}
