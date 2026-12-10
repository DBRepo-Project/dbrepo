import logging

import pandas
from numpy import dtype
from pandas import DataFrame

from dbrepo.api.dto import Subset, QueryDefinition, Database, Image, Filter, Order, CreateTableColumn, \
    CreateTableConstraints, ColumnType, SubsetColumn, FilterType, Join, Conditional
from pydantic import ValidationError
from dbrepo.api.exceptions import ValidationException


def query_to_subset(database: Database, image: Image, query: QueryDefinition) -> Subset:
    try:
        query = QueryDefinition.model_validate(query)
    except ValidationError as error:
        raise ValidationException.from_pydantic(error) from None
    if not query.columns:
        raise ValidationException.field("columns", "select at least one column")
    if not query.datasources:
        raise ValidationException.field("datasources", "select at least one datasource")
    sources = {source.internal_name: source for source in [*database.tables, *database.views]}
    columns = {f"{name}.{column.internal_name}": column.id
               for name, source in sources.items() for column in source.columns}

    def column_id(value, field):
        if not value or len(value.split(".")) != 2 or not all(value.split(".")):
            raise ValidationException.field(field, "use a column name in table.column format")
        if value not in columns:
            raise ValidationException.field(field, "column does not exist in this database")
        return columns[value]

    def source_id(name, field):
        if name not in sources:
            raise ValidationException.field(field, "datasource does not exist in this database")
        return sources[name].id

    select_columns = [SubsetColumn(id=column_id(name, f"columns[{i}]")) for i, name in enumerate(query.columns)]
    datasource_ids = [source_id(name, f"datasources[{i}]") for i, name in enumerate(query.datasources)]
    for field in ("columns", "datasources"):
        seen = set()
        for i, name in enumerate(getattr(query, field)):
            if name in seen:
                raise ValidationException.field(f"{field}[{i}]", "is a duplicate")
            seen.add(name)

    joins = []
    for i, join in enumerate(query.joins or []):
        path = f"joins[{i}]"
        conditionals = [Conditional(column_id=column_id(c.column, f"{path}.conditionals[{j}].column"),
                                    foreign_column_id=column_id(c.foreign_column, f"{path}.conditionals[{j}].foreign_column"))
                        for j, c in enumerate(join.conditionals)]
        joins.append(Join(type=join.type, datasource_id=source_id(join.datasource, f"{path}.datasource"),
                          conditionals=conditionals))

    filters = []
    for i, item in enumerate(query.filters or []):
        path = f"filters[{i}]"
        if (i % 2 == 0) != (item.type == FilterType.WHERE):
            raise ValidationException.field(f"{path}.type", "alternate WHERE filters with AND or OR")
        if item.type != FilterType.WHERE:
            if i == len(query.filters) - 1:
                raise ValidationException.field(f"{path}.type", "a connector must be followed by a WHERE filter")
            filters.append(Filter(type=item.type))
            continue
        selected = column_id(item.column, f"{path}.column")
        op = next((op for op in image.operators if op.value == item.operator), None)
        if op is None:
            raise ValidationException.field(f"{path}.operator", "select an operator supported by the database image")
        filters.append(Filter(type=item.type, column_id=selected, operator_id=op.id, value=item.value))
    orders = [Order(column_id=column_id(order.column, f"orders[{i}].column"), direction=order.direction)
              for i, order in enumerate(query.orders or [])]
    return Subset(columns=select_columns, datasource_ids=datasource_ids, joins=joins, filters=filters, orders=orders)


def dataframe_to_table_definition(dataframe: DataFrame) -> ([CreateTableColumn], CreateTableConstraints):
    if not isinstance(dataframe, DataFrame):
        raise ValidationException.field("dataframe", "must be a pandas DataFrame")
    if not all(name is not None for name in dataframe.index.names):
        raise ValidationException.field("dataframe.index", "a named index is required for the primary key")
    if not dataframe.columns.is_unique:
        raise ValidationException.field("dataframe.columns", "column names must be distinct")
    if any(name in dataframe.columns for name in dataframe.index.names) or len(set(dataframe.index.names)) != len(dataframe.index.names):
        raise ValidationException.field("dataframe.index", "index names must be distinct from each other and the data columns")
    constraints = CreateTableConstraints(uniques=[],
                                         checks=[],
                                         foreign_keys=[],
                                         primary_key=dataframe.index.names)
    dataframe = dataframe.reset_index()
    columns = []
    for name, series in dataframe.items():
        column = CreateTableColumn(name=str(name),
                                   type=ColumnType.TEXT,
                                   null_allowed=bool(contains_null(dataframe[name])))
        if series.dtype == dtype('float64'):
            if pandas.to_numeric(dataframe[name], errors='coerce').notnull().all():
                logging.debug(f"mapped column {name} from float64 to decimal")
                column.type = ColumnType.DECIMAL
                column.size = 40
                column.d = 20
            else:
                logging.debug(f"mapped column {name} from float64 to text")
                column.type = ColumnType.TEXT
        elif series.dtype == dtype('int64'):
            min_val = min(dataframe[name])
            max_val = max(dataframe[name])
            if 0 <= min_val <= 1 and 0 <= max_val <= 1 and 'id' not in name:
                logging.debug(f"mapped column {name} from int64 to bool")
                column.type = ColumnType.BOOL
                columns.append(column)
                continue
            logging.debug(f"mapped column {name} from int64 to bigint")
            column.type = ColumnType.BIGINT
        elif series.dtype == dtype('O'):
            try:
                pandas.to_datetime(dataframe[name], format='mixed')
                if dataframe[name].str.contains(':').any():
                    logging.debug(f"mapped column {name} from O to timestamp")
                    column.type = ColumnType.TIMESTAMP
                    columns.append(column)
                    continue
                logging.debug(f"mapped column {name} from O to date")
                column.type = ColumnType.DATE
                columns.append(column)
                continue
            except ValueError:
                pass
            max_size = max(dataframe[name].astype(str).map(len))
            if max_size <= 1:
                logging.debug(f"mapped column {name} from O to char")
                column.type = ColumnType.CHAR
                column.size = 1
            if 0 <= max_size <= 255:
                logging.debug(f"mapped column {name} from O to varchar")
                column.type = ColumnType.VARCHAR
                column.size = 255
            else:
                logging.debug(f"mapped column {name} from O to text")
                column.type = ColumnType.TEXT
        elif series.dtype == dtype('bool'):
            logging.debug(f"mapped column {name} from bool to bool")
            column.type = ColumnType.BOOL
        elif series.dtype == dtype('datetime64'):
            logging.debug(f"mapped column {name} from datetime64 to datetime")
            column.type = ColumnType.DATETIME
        else:
            logging.warning(f'default to \'text\' for column {name} and type {dtype}')
        columns.append(column)
    return columns, constraints


def contains_null(dataframe: DataFrame) -> bool:
    if '\\N' in dataframe.values:
        return True
    return dataframe.isnull().values.any()
