from __future__ import annotations

import datetime
from dataclasses import field
from enum import Enum
from typing import Dict, List, Optional, Annotated, Literal

from pydantic import AliasChoices, BaseModel, ConfigDict, Field, PlainSerializer, model_validator, field_validator
from pydantic.alias_generators import to_camel

Timestamp = Annotated[
    datetime.datetime, PlainSerializer(lambda v: v.strftime('%Y-%m-%dT%H:%M:%S.%f')[:-3] + 'Z', return_type=str)
]


class Operator(BaseModel):
    id: str
    display_name: str
    value: str
    documentation: str


class Image(BaseModel):
    id: str
    name: str
    version: str
    default: bool
    data_types: List[DataType] = field(default_factory=list)
    operators: List[Operator] = field(default_factory=list)


class ImageBrief(BaseModel):
    id: str
    name: str
    version: str
    default: bool


class PublishDatabase(BaseModel):
    title: str
    creator: str
    publisher: str


class CreateDatabase(BaseModel):
    name: str
    container_id: str
    is_public: bool
    is_schema_public: bool
    replica_urls: Optional[List[str]] = None


class UpdateDatabaseReplicationUrl(BaseModel):
    replica_url: str
    replica_database_id: str


class UpdateTableReplicationUrl(BaseModel):
    replica_url: str
    replica_table_id: str


class LocalDatabaseId(BaseModel):
    local_database_id: str
    replica_database_id: str

    @model_validator(mode="before")
    @classmethod
    def normalize_fields(cls, data):
        if isinstance(data, dict):
            if "localDatabaseId" in data and "local_database_id" not in data:
                data["local_database_id"] = data["localDatabaseId"]
            if "replicaDatabaseId" in data and "replica_database_id" not in data:
                data["replica_database_id"] = data["replicaDatabaseId"]
        return data


class LocalTableId(BaseModel):
    local_table_id: str
    replica_table_id: str

    @model_validator(mode="before")
    @classmethod
    def normalize_fields(cls, data):
        if isinstance(data, dict):
            if "localTableId" in data and "local_table_id" not in data:
                data["local_table_id"] = data["localTableId"]
            if "replicaTableId" in data and "replica_table_id" not in data:
                data["replica_table_id"] = data["replicaTableId"]
        return data


class UpdateView(BaseModel):
    is_public: bool
    is_schema_public: bool


class AddDatabaseReplica(BaseModel):
    replica_url: str


class ReplicationQueued(BaseModel):
    status: Literal["queued"]


class QueuedDataSynchronisation(ReplicationQueued):
    jobs: List[str]


class QueuedDatabaseSynchronisation(QueuedDataSynchronisation):
    tables: int


class DataSynchronisationResult(BaseModel):
    """Result returned by older sites that complete synchronisation inline."""
    status: str
    pages: int
    tuples: int
    replica_writes: int = Field(validation_alias=AliasChoices("replica_writes", "replicaWrites"))


class DatabaseSynchronisationResult(DataSynchronisationResult):
    tables: int


class _ReplicationResponse(BaseModel):
    """Replication services use camelCase on the wire."""
    model_config = ConfigDict(alias_generator=to_camel, populate_by_name=True)


class ReplicationOutboxEntry(_ReplicationResponse):
    id: str
    operation_type: str
    status: str
    target_site_url: str
    http_method: str
    local_database_id: Optional[str] = None
    local_table_id: Optional[str] = None
    remote_database_id: Optional[str] = None
    remote_table_id: Optional[str] = None
    payload_json: str
    dependencies: Optional[List[str]] = None
    attempts: int
    last_error: Optional[str] = None
    created_at: Optional[datetime.datetime] = None
    updated_at: Optional[datetime.datetime] = None
    next_attempt_at: Optional[datetime.datetime] = None
    cancelled_at: Optional[datetime.datetime] = None
    cancelled_by: Optional[str] = None
    cancellation_reason: Optional[str] = None


class ReplicationCancellation(BaseModel):
    reason: str = Field(min_length=1, max_length=2000)


class ReplicationTransportSelection(BaseModel):
    site: str
    transport: Literal["REST", "RABBITMQ"]


class ReplicationTransportRoute(_ReplicationResponse):
    database_id: str
    site: str
    transport: str
    remote_database_id: Optional[str] = None


class ReplicationTransports(_ReplicationResponse):
    sites: List[str]
    rabbitmq_sites: List[str]
    routes: List[ReplicationTransportRoute]


class ReplicationOwner(BaseModel):
    site_url: str
    issuer: str
    subject: str
    username: str


class ReplicationAccess(BaseModel):
    database_id: str
    database_name: str
    creation_location: Optional[str] = None
    origin_owner: Optional[ReplicationOwner] = None
    status: str
    local_username: Optional[str] = None


class ReplicationAccessMapping(BaseModel):
    local_username: str


class ReplicationJournalEvent(BaseModel):
    method: str
    payload: dict


class ReplicationJournal(_ReplicationResponse):
    through: int
    legacy_through: int
    next_after: int
    events: List[ReplicationJournalEvent]


class ReplicationServiceHealth(BaseModel):
    name: Optional[str] = None
    status: str
    http_status: Optional[int] = None
    duration_ms: Optional[int] = None
    error: Optional[str] = None


class ReplicationHealth(BaseModel):
    status: str
    metadata_service: ReplicationServiceHealth
    data_service: ReplicationServiceHealth
    replication_service: ReplicationServiceHealth
    broker: Optional[ReplicationServiceHealth] = None


class ReplicationOutboxSummary(BaseModel):
    total: int
    pending: int
    failed: int
    succeeded: int
    oldest_pending_at: Optional[datetime.datetime] = None
    next_attempt_at: Optional[datetime.datetime] = None
    available: Optional[bool] = None
    error: Optional[str] = None


class ReplicationOutboxStatus(BaseModel):
    replication_service: ReplicationOutboxSummary
    metadata_service: ReplicationOutboxSummary
    data_service: ReplicationOutboxSummary


class ReplicationStatus(BaseModel):
    health: ReplicationHealth
    outbox: ReplicationOutboxSummary
    outboxes: Optional[ReplicationOutboxStatus] = None


class MetadataReplicationOutboxEntry(BaseModel):
    id: str
    notification_type: str
    status: str
    http_method: str
    path: str
    aggregate_id: Optional[str] = None
    payload: str
    attempts: int
    last_error: Optional[str] = None
    created: Optional[datetime.datetime] = None
    last_modified: Optional[datetime.datetime] = None
    next_attempt_at: Optional[datetime.datetime] = None

    @model_validator(mode="before")
    @classmethod
    def normalize_fields(cls, data):
        if isinstance(data, dict):
            field_map = {
                "notificationType": "notification_type",
                "httpMethod": "http_method",
                "aggregateId": "aggregate_id",
                "lastError": "last_error",
                "lastModified": "last_modified",
                "nextAttemptAt": "next_attempt_at",
            }
            for source, target in field_map.items():
                if source in data and target not in data:
                    data[target] = data[source]
        return data


class DataReplicationOutboxEntry(BaseModel):
    id: str
    database_id: str
    table_id: str
    http_method: str
    payload_json: str
    status: str
    attempts: int
    last_error: Optional[str] = None
    created: Optional[datetime.datetime] = None
    last_modified: Optional[datetime.datetime] = None
    next_attempt_at: Optional[datetime.datetime] = None

    @model_validator(mode="before")
    @classmethod
    def normalize_fields(cls, data):
        if isinstance(data, dict):
            field_map = {
                "databaseId": "database_id",
                "tableId": "table_id",
                "httpMethod": "http_method",
                "payloadJson": "payload_json",
                "lastError": "last_error",
                "lastModified": "last_modified",
                "nextAttemptAt": "next_attempt_at",
            }
            for source, target in field_map.items():
                if source in data and target not in data:
                    data[target] = data[source]
        return data


class CreateContainer(BaseModel):
    name: str
    host: str
    image_id: str
    privileged_username: str
    privileged_password: str
    quota: int = 50
    readonly_username: Optional[str] = None
    readonly_password: Optional[str] = None
    ui_host: Optional[str] = None
    ui_port: Optional[int] = None
    port: Optional[int] = None


class CreateUser(BaseModel):
    username: str
    email: str
    password: str


class UpdateUser(BaseModel):
    theme: str
    language: str
    firstname: Optional[str] = None
    lastname: Optional[str] = None
    affiliation: Optional[str] = None
    orcid: Optional[str] = None


class UserBrief(BaseModel):
    username: str
    id: Optional[str] = None
    name: Optional[str] = None
    orcid: Optional[str] = None
    qualified_name: Optional[str] = None
    given_name: Optional[str] = None
    family_name: Optional[str] = None


class Container(BaseModel):
    id: str
    name: str
    internal_name: str
    image: Image
    ui_host: Optional[str] = None
    ui_port: Optional[int] = None


class ContainerBrief(BaseModel):
    id: str
    name: str
    image: ImageBrief
    internal_name: str
    running: Optional[bool] = None
    hash: Optional[str] = None


class ColumnBrief(BaseModel):
    id: str
    name: str
    database_id: str
    table_id: str
    internal_name: str
    type: ColumnType
    alias: Optional[str] = None


class TableBrief(BaseModel):
    id: str
    archived_at: Optional[str] = None
    database_id: str
    name: str
    description: Optional[str] = None
    internal_name: str
    is_versioned: bool
    is_public: bool
    is_schema_public: bool
    owned_by: str


class UserAttributes(BaseModel):
    theme: str
    language: str
    orcid: Optional[str] = None
    affiliation: Optional[str] = None


class User(BaseModel):
    username: str
    attributes: UserAttributes
    id: Optional[str] = None
    qualified_name: Optional[str] = None
    given_name: Optional[str] = None
    family_name: Optional[str] = None
    name: Optional[str] = None


class UpdateUserTheme(BaseModel):
    theme: str


class UpdateUserPassword(BaseModel):
    password: str


class AccessType(str, Enum):
    """
    Enumeration of database access.
    """
    READ = "read"
    """The user can read all data."""

    WRITE_OWN = "write_own"
    """The user can write into self-owned tables and read all data."""

    WRITE_ALL = "write_all"
    """The user can write in all tables and read all data."""


class ColumnType(str, Enum):
    """
    Enumeration of table column data types.
    """
    CHAR = "char"
    VARCHAR = "varchar"
    BINARY = "binary"
    VARBINARY = "varbinary"
    TINYBLOB = "tinyblob"
    TINYTEXT = "tinytext"
    TEXT = "text"
    BLOB = "blob"
    MEDIUMTEXT = "mediumtext"
    MEDIUMBLOB = "mediumblob"
    LONGTEXT = "longtext"
    LONGBLOB = "longblob"
    ENUM = "enum"
    SERIAL = "serial"
    SET = "set"
    BIT = "bit"
    TINYINT = "tinyint"
    BOOL = "bool"
    SMALLINT = "smallint"
    MEDIUMINT = "mediumint"
    INT = "int"
    BIGINT = "bigint"
    FLOAT = "float"
    DOUBLE = "double"
    DECIMAL = "decimal"
    DATE = "date"
    DATETIME = "datetime"
    TIMESTAMP = "timestamp"
    TIME = "time"
    YEAR = "year"


class Language(str, Enum):
    """
    Enumeration of languages.
    """
    AB = "ab"
    AA = "aa"
    AF = "af"
    AK = "ak"
    SQ = "sq"
    AM = "am"
    AR = "ar"
    AN = "an"
    HY = "hy"
    AS = "as"
    AV = "av"
    AE = "ae"
    AY = "ay"
    AZ = "az"
    BM = "bm"
    BA = "ba"
    EU = "eu"
    BE = "be"
    BN = "bn"
    BH = "bh"
    BI = "bi"
    BS = "bs"
    BR = "br"
    BG = "bg"
    MY = "my"
    CA = "ca"
    KM = "km"
    CH = "ch"
    CE = "ce"
    NY = "ny"
    ZH = "zh"
    CU = "cu"
    CV = "cv"
    KW = "kw"
    CO = "co"
    CR = "cr"
    HR = "hr"
    CS = "cs"
    DA = "da"
    DV = "dv"
    NL = "nl"
    DZ = "dz"
    EN = "en"
    EO = "eo"
    ET = "et"
    EE = "ee"
    FO = "fo"
    FJ = "fj"
    FI = "fi"
    FR = "fr"
    FF = "ff"
    GD = "gd"
    GL = "gl"
    LG = "lg"
    KA = "ka"
    DE = "de"
    KI = "ki"
    EL = "el"
    KL = "kl"
    GN = "gn"
    GU = "gu"
    HT = "ht"
    HA = "ha"
    HE = "he"
    HZ = "hz"
    HI = "hi"
    HO = "ho"
    HU = "hu"
    IS = "is"
    IO = "io"
    IG = "ig"
    ID = "id"
    IA = "ia"
    IE = "ie"
    IU = "iu"
    IK = "ik"
    GA = "ga"
    IT = "it"
    JA = "ja"
    JV = "jv"
    KN = "kn"
    KR = "kr"
    KS = "ks"
    KK = "kk"
    RW = "rw"
    KV = "kv"
    KG = "kg"
    KO = "ko"
    KJ = "kj"
    KU = "ku"
    KY = "ky"
    LO = "lo"
    LA = "la"
    LV = "lv"
    LB = "lb"
    LI = "li"
    LN = "ln"
    LT = "lt"
    LU = "lu"
    MK = "mk"
    MG = "mg"
    MS = "ms"
    ML = "ml"
    MT = "mt"
    GV = "gv"
    MI = "mi"
    MR = "mr"
    MH = "mh"
    RO = "ro"
    MN = "mn"
    NA = "na"
    NV = "nv"
    ND = "nd"
    NG = "ng"
    NE = "ne"
    SE = "se"
    NO = "no"
    NB = "nb"
    NN = "nn"
    II = "ii"
    OC = "oc"
    OJ = "oj"
    OR = "or"
    OM = "om"
    OS = "os"
    PI = "pi"
    PA = "pa"
    PS = "ps"
    FA = "fa"
    PL = "pl"
    PT = "pt"
    QU = "qu"
    RM = "rm"
    RN = "rn"
    RU = "ru"
    SM = "sm"
    SG = "sg"
    SA = "sa"
    SC = "sc"
    SR = "sr"
    SN = "sn"
    SD = "sd"
    SI = "si"
    SK = "sk"
    SL = "sl"
    SO = "so"
    ST = "st"
    NR = "nr"
    ES = "es"
    SU = "su"
    SW = "sw"
    SS = "ss"
    SV = "sv"
    TL = "tl"
    TY = "ty"
    TG = "tg"
    TA = "ta"
    TT = "tt"
    TE = "te"
    TH = "th"
    BO = "bo"
    TI = "ti"
    TO = "to"
    TS = "ts"
    TN = "tn"
    TR = "tr"
    TK = "tk"
    TW = "tw"
    UG = "ug"
    UK = "uk"
    UR = "ur"
    UZ = "uz"
    VE = "ve"
    VI = "vi"
    VO = "vo"
    WA = "wa"
    CY = "cy"
    FY = "fy"
    WO = "wo"
    XH = "xh"
    YI = "yi"
    YO = "yo"
    ZA = "za"
    ZU = "zu"


class DatabaseAccess(BaseModel):
    type: AccessType
    user: UserBrief


class CreateAccess(BaseModel):
    type: AccessType


class UpdateAccess(BaseModel):
    type: AccessType


class IdentifierTitle(BaseModel):
    """
    Title of an identifier. See external documentation: https://support.datacite.org/docs/datacite-metadata-schema-v44-mandatory-properties#3-title.
    """
    id: str
    title: str
    language: Optional[Language] = None
    type: Optional[TitleType] = None


class CreateIdentifierTitle(BaseModel):
    title: str
    language: Optional[Language] = None
    type: Optional[TitleType] = None


class SaveIdentifierTitle(CreateIdentifierTitle):
    id: str


class IdentifierDescription(BaseModel):
    id: str
    description: str
    language: Optional[Language] = None
    type: Optional[DescriptionType] = None


class CreateIdentifierDescription(BaseModel):
    description: str
    language: Optional[Language] = None
    type: Optional[DescriptionType] = None


class SaveIdentifierDescription(CreateIdentifierDescription):
    id: str


class IdentifierFunder(BaseModel):
    id: str
    funder_name: str
    funder_identifier: Optional[str] = None
    funder_identifier_type: Optional[str] = None
    scheme_uri: Optional[str] = None
    award_number: Optional[str] = None
    award_title: Optional[str] = None


class CreateIdentifierFunder(BaseModel):
    funder_name: str
    funder_identifier: Optional[str] = None
    funder_identifier_type: Optional[str] = None
    scheme_uri: Optional[str] = None
    award_number: Optional[str] = None
    award_title: Optional[str] = None


class SaveIdentifierFunder(CreateIdentifierFunder):
    id: str


class License(BaseModel):
    identifier: str
    uri: str
    description: str


class OntologyBrief(BaseModel):
    id: str
    uri: str
    prefix: str
    sparql: bool
    rdf: bool
    uri_pattern: Optional[str] = None


class Tuple(BaseModel):
    data: dict


class TupleUpdate(BaseModel):
    data: dict
    keys: dict


class TupleDelete(BaseModel):
    keys: dict


class Import(BaseModel):
    location: str
    separator: str
    header: bool
    quote: Optional[str] = None
    line_termination: Optional[str] = None


class UpdateColumn(BaseModel):
    concept_uri: Optional[str] = None
    unit_uri: Optional[str] = None


class DatabaseModifyDashboard(BaseModel):
    uid: str


class ModifyVisibility(BaseModel):
    is_public: bool
    is_schema_public: bool
    is_dashboard_enabled: bool


class ModifyOwner(BaseModel):
    username: str


class CreateTable(BaseModel):
    name: str
    is_public: bool
    is_schema_public: bool
    constraints: CreateTableConstraints
    columns: List[CreateTableColumn] = field(default_factory=list)
    description: Optional[str] = None


class CreateTableColumn(BaseModel):
    name: str
    type: ColumnType
    null_allowed: bool
    description: Optional[str] = None
    concept_uri: Optional[str] = None
    unit_uri: Optional[str] = None
    index_length: Optional[int] = None
    size: Optional[int] = None
    d: Optional[int] = None
    enums: Optional[List[str]] = None
    sets: Optional[List[str]] = None


class CreateTableConstraints(BaseModel):
    uniques: List[List[str]] = field(default_factory=list)
    checks: List[str] = field(default_factory=list)
    primary_key: List[str] = field(default_factory=list)
    foreign_keys: List[CreateForeignKey] = field(default_factory=list)


class NameIdentifierSchemeType(str, Enum):
    """
    Enumeration of name identifier scheme types.
    """
    ORCID = "ORCID"
    ROR = "ROR"
    ISNI = "ISNI"
    GRID = "GRID"


class AffiliationIdentifierSchemeType(str, Enum):
    """
    Enumeration of affiliation identifier scheme types.
    """
    ROR = "ROR"
    ISNI = "ISNI"
    GRID = "GRID"


class Creator(BaseModel):
    id: str
    creator_name: str
    firstname: Optional[str] = None
    lastname: Optional[str] = None
    name_type: Optional[IdentifierNameType] = None
    name_identifier: Optional[str] = None
    name_identifier_scheme: Optional[NameIdentifierSchemeType] = None
    name_identifier_scheme_uri: Optional[str] = None
    affiliation: Optional[str] = None
    affiliation_identifier: Optional[str] = None
    affiliation_identifier_scheme: Optional[str] = None
    affiliation_identifier_scheme_uri: Optional[str] = None


class CreatorBrief(BaseModel):
    id: str
    creator_name: str
    affiliation: Optional[str] = None
    name_type: Optional[IdentifierNameType] = None
    name_identifier: Optional[str] = None
    name_identifier_scheme: Optional[NameIdentifierSchemeType] = None
    affiliation_identifier: Optional[str] = None
    affiliation_identifier_scheme: Optional[str] = None


class CreateIdentifierCreator(BaseModel):
    creator_name: str
    firstname: Optional[str] = None
    lastname: Optional[str] = None
    affiliation: Optional[str] = None
    name_type: Optional[IdentifierNameType] = None
    name_identifier: Optional[str] = None
    affiliation_identifier: Optional[str] = None


class SaveIdentifierCreator(CreateIdentifierCreator):
    id: str


class RelatedIdentifier(BaseModel):
    id: str
    value: str
    type: RelatedIdentifierType
    relation: RelatedIdentifierRelation


class CreateRelatedIdentifier(BaseModel):
    value: str
    type: RelatedIdentifierType
    relation: RelatedIdentifierRelation


class SaveRelatedIdentifier(CreateRelatedIdentifier):
    id: str


class CreateIdentifier(BaseModel):
    database_id: str
    type: IdentifierType
    creators: List[CreateIdentifierCreator]
    publication_year: int
    publisher: str
    titles: List[CreateIdentifierTitle]
    descriptions: Optional[List[CreateIdentifierDescription]] = None
    funders: Optional[List[CreateIdentifierFunder]] = None
    doi: Optional[str] = None
    language: Optional[str] = None
    licenses: Optional[List[License]] = None
    query_id: Optional[str] = None
    table_id: Optional[str] = None
    view_id: Optional[str] = None
    related_identifiers: Optional[List[CreateRelatedIdentifier]] = None
    publication_day: Optional[int] = None
    publication_month: Optional[int] = None


class IdentifierSave(CreateIdentifier):
    id: str


class Identifier(BaseModel):
    record_url: Optional[str] = None
    id: str
    database_id: str
    links: Links
    type: IdentifierType
    owner: UserBrief
    status: IdentifierStatusType
    publication_year: int
    publisher: str
    creators: List[Creator]
    titles: List[IdentifierTitle]
    descriptions: List[IdentifierDescription]
    funders: Optional[List[IdentifierFunder]] = field(default_factory=list)
    doi: Optional[str] = None
    language: Optional[str] = None
    licenses: Optional[List[License]] = field(default_factory=list)
    query_id: Optional[str] = None
    table_id: Optional[str] = None
    view_id: Optional[str] = None
    query: Optional[str] = None
    query_normalized: Optional[str] = None
    execution: Optional[str] = None
    related_identifiers: Optional[List[RelatedIdentifier]] = field(default_factory=list)
    result_hash: Optional[str] = None
    result_number: Optional[int] = None
    publication_day: Optional[int] = None
    publication_month: Optional[int] = None


class Message(BaseModel):
    id: str
    type: str
    link: Optional[str] = None
    link_text: Optional[str] = None
    display_start: Optional[Timestamp] = None
    display_end: Optional[Timestamp] = None


class IdentifierBrief(BaseModel):
    record_url: Optional[str] = None
    id: str
    database_id: str
    type: IdentifierType
    owned_by: str
    status: IdentifierStatusType
    publication_year: int
    publisher: str
    titles: List[IdentifierTitle]
    doi: Optional[str] = None
    query_id: Optional[str] = None
    table_id: Optional[str] = None
    view_id: Optional[str] = None


class View(BaseModel):
    archived_at: Optional[str] = None
    id: str
    name: str
    query: str
    database_id: str
    query_hash: str
    owner: UserBrief
    internal_name: str
    is_public: bool
    is_schema_public: bool
    initial_view: bool
    columns: List[ViewColumn]
    identifiers: List[Identifier] = field(default_factory=list)
    creation_location: Optional[str] = None


class CreateView(BaseModel):
    name: str
    query: Subset
    is_public: bool
    is_schema_public: bool


class History(BaseModel):
    event: HistoryEventType
    total: int
    timestamp: Timestamp


class ViewBrief(BaseModel):
    archived_at: Optional[str] = None
    id: str
    database_id: str
    name: str
    internal_name: str
    is_public: bool
    is_schema_public: bool
    initial_view: bool
    query: str
    query_hash: str
    owned_by: str


class ConceptBrief(BaseModel):
    id: str
    uri: str
    name: Optional[str] = None
    description: Optional[str] = None


class SchemaAnalysisColumn(BaseModel):
    name: str
    datatype: ColumnType
    null_allowed: Optional[bool] = None
    primary_key: Optional[bool] = None
    size: Optional[int] = None
    d: Optional[int] = None
    enums: Optional[List[str]] = None
    sets: Optional[List[str]] = None


class SchemaAnalysis(BaseModel):
    delimiter: str
    quote: str
    escape: str
    newline_delimiter: str
    comment: str
    skip_rows: int
    has_header: bool
    columns: List[SchemaAnalysisColumn]
    date_format: Optional[str] = None
    timestamp_format: Optional[str] = None


class DatatypeAnalysis(BaseModel):
    separator: str
    columns: dict[str, ColumnType]
    line_termination: Optional[str] = None


class KeyAnalysis(BaseModel):
    keys: dict[str, int]


class ColumnStatistic(BaseModel):
    name: str
    mean: float
    median: float
    std_dev: float
    val_min: float
    val_max: float


class ApiError(BaseModel):
    status: str
    message: str
    code: str


class TableStatistics(BaseModel):
    total_rows: Optional[int] = None
    total_columns: int
    data_length: Optional[int] = None
    max_data_length: Optional[int] = None
    avg_row_length: Optional[int] = None
    columns: dict[str, ColumnStatistic]


    @field_validator("columns", mode="before")
    @classmethod
    def index_columns(cls, value):
        if isinstance(value, list):
            columns = [ColumnStatistic.model_validate(column) for column in value]
            return {column.name: column for column in columns}
        return value


class UnitBrief(BaseModel):
    id: str
    uri: str
    name: Optional[str] = None
    description: Optional[str] = None


class FilterType(str, Enum):
    """
    Enumeration of filter types.
    """
    WHERE = "where"
    OR = "or"
    AND = "and"


class DatasourceType(str, Enum):
    """
    Enumeration of data source types.
    """
    TABLE = "table"
    VIEW = "view"


class OrderType(str, Enum):
    """
    Enumeration of order types.
    """
    ASC = "asc"
    DESC = "desc"


class Filter(BaseModel):
    type: FilterType
    column_id: Optional[str] = None
    operator_id: Optional[str] = None
    value: Optional[str] = None


class FilterDefinition(BaseModel):
    type: FilterType
    column: Optional[str] = None
    operator: Optional[str] = None
    value: Optional[str] = None


class JoinDefinition(BaseModel):
    type: JoinType
    datasource: str
    conditionals: List[ConditionalDefinition]


class Order(BaseModel):
    column_id: str
    direction: Optional[OrderType] = None


class OrderDefinition(BaseModel):
    column: str
    direction: Optional[OrderType] = None


class ConditionalDefinition(BaseModel):
    column: str
    foreign_column: str


class SubsetColumn(BaseModel):
    id: str
    alias: Optional[str] = None


class Conditional(BaseModel):
    column_id: str
    foreign_column_id: str


class Join(BaseModel):
    type: JoinType
    datasource_id: str
    conditionals: List[Conditional]


class Subset(BaseModel):
    columns: List[SubsetColumn]
    datasource_ids: List[str]
    joins: Optional[List[Join]] = None
    filters: Optional[List[Filter]] = None
    orders: Optional[List[Order]] = None


class QueryDefinition(BaseModel):
    columns: List[str]
    datasources: List[str]
    joins: Optional[List[JoinDefinition]] = None
    filters: Optional[List[FilterDefinition]] = None
    orders: Optional[List[OrderDefinition]] = None


class TitleType(str, Enum):
    """
    Enumeration of identifier title types.
    """
    ALTERNATIVE_TITLE = "AlternativeTitle"
    SUBTITLE = "Subtitle"
    TRANSLATED_TITLE = "TranslatedTitle"
    OTHER = "Other"


class JoinType(str, Enum):
    """
    Enumeration of join types.
    """
    INNER = "inner"
    LEFT = "left"
    RIGHT = "right"
    CROSS = "cross"


class HistoryEventType(str, Enum):
    """
    Enumeration of history event types.
    """
    INSERT = "insert"
    DELETE = "delete"


class RelatedIdentifierType(str, Enum):
    """
    Enumeration of related identifier types.
    """
    DOI = "DOI"
    URL = "URL"
    URN = "URN"
    ARK = "ARK"
    ARXIV = "arXiv"
    BIBCODE = "bibcode"
    EAN13 = "EAN13"
    EISSN = "EISSN"
    HANDLE = "Handle"
    IGSN = "IGSN"
    ISBN = "ISBN"
    ISTC = "ISTC"
    LISSN = "LISSN"
    LSID = "LSID"
    PMID = "PMID"
    PURL = "PURL"
    UPC = "UPC"
    W3ID = "w3id"


class RelatedIdentifierRelation(str, Enum):
    """
    Enumeration of related identifier types.
    """
    IS_CITED_BY = "IsCitedBy"
    CITES = "Cites"
    IS_SUPPLEMENT_TO = "IsSupplementTo"
    IS_SUPPLEMENTED_BY = "IsSupplementedBy"
    IS_CONTINUED_BY = "IsContinuedBy"
    CONTINUES = "Continues"
    IS_DESCRIBED_BY = "IsDescribedBy"
    DESCRIBES = "Describes"
    HAS_METADATA = "HasMetadata"
    IS_METADATA_FOR = "IsMetadataFor"
    HAS_VERSION = "HasVersion"
    IS_VERSION_OF = "IsVersionOf"
    IS_NEW_VERSION_OF = "IsNewVersionOf"
    IS_PREVIOUS_VERSION_OF = "IsPreviousVersionOf"
    IS_PART_OF = "IsPartOf"
    HAS_PART = "HasPart"
    IS_PUBLISHED_IN = "IsPublishedIn"
    IS_REFERENCED_BY = "IsReferencedBy"
    REFERENCES = "References"
    IS_DOCUMENTED_BY = "IsDocumentedBy"
    DOCUMENTS = "Documents"
    IS_COMPILED_BY = "IsCompiledBy"
    COMPILES = "Compiles"
    IS_VARIANT_FORM_OF = "IsVariantFormOf"
    IS_ORIGINAL_FORM_OF = "IsOriginalFormOf"
    IS_IDENTICAL_TO = "IsIdenticalTo"
    IS_REVIEWED_BY = "IsReviewedBy"
    REVIEWS = "Reviews"
    IS_DERIVED_FROM = "IsDerivedFrom"
    IS_SOURCE_OF = "IsSourceOf"
    IS_REQUIRED_BY = "IsRequiredBy"
    REQUIRES = "Requires"
    IS_OBSOLETED_BY = "IsObsoletedBy"
    OBSOLETES = "Obsoletes"


class DescriptionType(str, Enum):
    """
    Enumeration of identifier description types.
    """
    ABSTRACT = "Abstract"
    METHODS = "Methods"
    SERIES_INFORMATION = "SeriesInformation"
    TABLE_OF_CONTENTS = "TableOfContents"
    TECHNICAL_INFO = "TechnicalInfo"
    OTHER = "Other"


class QueryType(str, Enum):
    """
    Enumeration of query types.
    """
    VIEW = "view"
    """The query was executed as part of a view."""

    QUERY = "query"
    """The query was executed as subset."""


class IdentifierType(str, Enum):
    """
    Enumeration of identifier types.
    """
    VIEW = "view"
    """The identifier is identifying a view."""

    SUBSET = "subset"
    """The identifier is identifying a subset."""

    DATABASE = "database"
    """The identifier is identifying a database."""

    TABLE = "table"
    """The identifier is identifying a table."""


class IdentifierStatusType(str, Enum):
    """
    Enumeration of identifier status types.
    """
    PUBLISHED = "published"
    """The identifier is published and immutable."""

    DRAFT = "draft"
    """The identifier is a draft and can still be edited."""


class IdentifierNameType(str, Enum):
    """
    Enumeration of identifier name types.
    """
    PERSONAL = "Personal"
    """The creator identifies a person."""

    ORGANIZATIONAL = "Organizational"
    """The creator identifies an organization"""


class Query(BaseModel):
    id: str
    owner: UserBrief
    execution: Timestamp
    query: str
    type: QueryType
    database_id: str
    query_hash: str
    is_persisted: bool
    result_hash: str
    query_normalized: str
    result_number: Optional[int] = None
    identifiers: List[IdentifierBrief] = field(default_factory=list)
    creation_location: Optional[str] = None
    replication_revision: Optional[int] = None

    @field_validator("identifiers", mode="before")
    @classmethod
    def normalize_identifiers(cls, value):
        return [] if value is None else value


class Links(BaseModel):
    self: str
    self_html: str
    data: Optional[str] = None


class UpdateQuery(BaseModel):
    persist: bool


class ColumnEnum(BaseModel):
    id: str
    value: str


class ColumnSet(BaseModel):
    id: str
    value: str


class UploadResponse(BaseModel):
    s3_key: str


class DataType(BaseModel):
    id: str
    display_name: str
    value: str
    documentation: str
    is_quoted: bool
    is_buildable: bool
    size_min: Optional[int] = None
    size_max: Optional[int] = None
    size_default: Optional[int] = None
    size_required: Optional[bool] = None
    d_min: Optional[int] = None
    d_max: Optional[int] = None
    d_default: Optional[int] = None
    d_required: Optional[bool] = None
    data_hint: Optional[str] = None
    type_hint: Optional[str] = None


class Column(BaseModel):
    id: str
    name: str
    database_id: str
    table_id: str
    ord: int
    internal_name: str
    is_null_allowed: bool
    type: ColumnType
    alias: Optional[str] = None
    description: Optional[str] = None
    size: Optional[int] = None
    d: Optional[int] = None
    mean: Optional[float] = None
    median: Optional[float] = None
    concept: Optional[ConceptBrief] = None
    unit: Optional[UnitBrief] = None
    concept_uri: Optional[str] = None
    unit_uri: Optional[str] = None
    enums: Optional[List[ColumnEnum]] = field(default_factory=list)
    sets: Optional[List[ColumnSet]] = field(default_factory=list)
    index_length: Optional[int] = None
    length: Optional[int] = None
    data_length: Optional[int] = None
    max_data_length: Optional[int] = None
    num_rows: Optional[int] = None
    val_min: Optional[float] = None
    val_max: Optional[float] = None
    std_dev: Optional[float] = None

    @model_validator(mode="before")
    @classmethod
    def normalize_semantic_fields(cls, data):
        if isinstance(data, dict):
            if "conceptUri" in data and "concept_uri" not in data:
                data["concept_uri"] = data["conceptUri"]
            if "unitUri" in data and "unit_uri" not in data:
                data["unit_uri"] = data["unitUri"]
            if isinstance(data.get("unit"), str):
                data.setdefault("unit_uri", data["unit"])
                data.pop("unit")
        return data


class ViewColumn(BaseModel):
    id: str
    name: str
    ord: int
    database_id: str
    internal_name: str
    type: ColumnType
    is_null_allowed: bool
    alias: Optional[str] = None
    size: Optional[int] = None
    d: Optional[int] = None
    mean: Optional[float] = None
    median: Optional[float] = None
    concept: Optional[ConceptBrief] = None
    unit: Optional[UnitBrief] = None
    concept_uri: Optional[str] = None
    unit_uri: Optional[str] = None
    enums: Optional[List[ColumnEnum]] = field(default_factory=list)
    sets: Optional[List[ColumnSet]] = field(default_factory=list)
    index_length: Optional[int] = None
    length: Optional[int] = None

    @model_validator(mode="before")
    @classmethod
    def normalize_semantic_fields(cls, data):
        if isinstance(data, dict):
            if "conceptUri" in data and "concept_uri" not in data:
                data["concept_uri"] = data["conceptUri"]
            if "unitUri" in data and "unit_uri" not in data:
                data["unit_uri"] = data["unitUri"]
            if isinstance(data.get("unit"), str):
                data.setdefault("unit_uri", data["unit"])
                data.pop("unit")
        return data


class Table(BaseModel):
    id: str
    archived_at: Optional[str] = None
    database_id: str
    name: str
    owner: UserBrief
    columns: List[Column]
    constraints: Constraints
    internal_name: str
    is_versioned: bool
    queue_name: str
    routing_key: str
    is_public: bool
    is_schema_public: bool
    identifiers: Optional[List[Identifier]] = field(default_factory=list)
    description: Optional[str] = None
    queue_type: Optional[str] = None
    num_rows: Optional[int] = None
    data_length: Optional[int] = None
    max_data_length: Optional[int] = None
    avg_row_length: Optional[int] = None
    replica_urls: Optional[Dict[str, Optional[str]]] = None
    creation_location: Optional[str] = None


class DatabaseBrief(BaseModel):
    record_url: Optional[str] = None
    publication_state: Optional[str] = None
    first_published_at: Optional[datetime.datetime] = None
    id: str
    name: str
    contact: UserBrief
    owned_by: str
    internal_name: str
    is_public: bool
    is_schema_public: bool
    identifiers: Optional[List[IdentifierBrief]] = field(default_factory=list)
    preview_image: Optional[str] = None
    description: Optional[str] = None
    replica_urls: Optional[Dict[str, Optional[str]]] = None
    creation_location: Optional[str] = None


class Database(BaseModel):
    record_url: Optional[str] = None
    publication_state: Optional[str] = None
    first_published_at: Optional[datetime.datetime] = None
    id: str
    name: str
    exchange_name: str
    internal_name: str
    is_public: bool
    is_schema_public: bool
    is_dashboard_enabled: bool
    container: ContainerBrief
    owner: UserBrief
    contact: UserBrief
    identifiers: Optional[List[Identifier]] = field(default_factory=list)
    subsets: Optional[List[Identifier]] = field(default_factory=list)
    tables: Optional[List[Table]] = field(default_factory=list)
    views: Optional[List[View]] = field(default_factory=list)
    accesses: Optional[List[DatabaseAccess]] = field(default_factory=list)
    preview_image: Optional[str] = None
    description: Optional[str] = None
    dashboard_uid: Optional[str] = None
    exchange_name: Optional[str] = None
    replica_urls: Optional[Dict[str, Optional[str]]] = None
    creation_location: Optional[str] = None
    replica_private: Optional[bool] = None


class Unique(BaseModel):
    id: str
    table: TableBrief
    columns: List[ColumnBrief]


class ForeignKeyReference(BaseModel):
    id: str
    foreign_key: ForeignKeyBrief
    column: ColumnBrief
    referenced_column: ColumnBrief


class ReferenceType(str, Enum):
    """
    Enumeration of reference types.
    """
    RESTRICT = "restrict"
    CASCADE = "cascade"
    SET_NULL = "set_null"
    NO_ACTION = "no_action"
    SET_DEFAULT = "set_default"


class ForeignKeyBrief(BaseModel):
    id: str


class ForeignKey(BaseModel):
    id: str
    name: str
    references: List[ForeignKeyReference]
    table: TableBrief
    referenced_table: TableBrief
    on_update: Optional[ReferenceType] = None
    on_delete: Optional[ReferenceType] = None


class CreateForeignKey(BaseModel):
    columns: List[str]
    referenced_table: str
    referenced_columns: List[str]
    on_update: Optional[ReferenceType] = None
    on_delete: Optional[ReferenceType] = None


class PrimaryKey(BaseModel):
    id: str
    table: TableBrief
    column: ColumnBrief


class Constraints(BaseModel):
    uniques: List[Unique]
    foreign_keys: List[ForeignKey]
    checks: List[str]
    primary_key: List[PrimaryKey]
