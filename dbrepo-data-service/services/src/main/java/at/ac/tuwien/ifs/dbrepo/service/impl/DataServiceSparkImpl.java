package at.ac.tuwien.ifs.dbrepo.service.impl;

import at.ac.tuwien.ifs.dbrepo.config.S3Config;
import at.ac.tuwien.ifs.dbrepo.core.entity.cache.Database;
import at.ac.tuwien.ifs.dbrepo.core.exception.*;
import at.ac.tuwien.ifs.dbrepo.core.i18n.Constants;
import at.ac.tuwien.ifs.dbrepo.service.DataService;
import at.ac.tuwien.ifs.dbrepo.service.QueryResultStream;
import io.micrometer.core.annotation.Timed;
import lombok.extern.slf4j.Slf4j;
import org.apache.spark.SparkException;
import org.apache.spark.sql.*;
import org.apache.spark.sql.catalyst.ExtendedAnalysisException;
import org.apache.spark.sql.classic.Dataset;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.SQLSyntaxErrorException;
import java.sql.Statement;
import at.ac.tuwien.ifs.dbrepo.core.mapper.DatabaseNames;
import java.util.HashSet;
import java.util.List;


@Slf4j
@Service
public class DataServiceSparkImpl extends DataConnector implements DataService {

    private static final int FETCH_SIZE = Integer.MIN_VALUE;

    private final S3Config s3Config;
    private final SparkSession sparkSession;

    @Autowired
    public DataServiceSparkImpl(S3Config s3Config, SparkSession sparkSession) {
        this.s3Config = s3Config;
        this.sparkSession = sparkSession;
    }

    @Override
    @Timed(value = "dbrepo_data_get_subset_data", description = "Time spent getting data from subset", histogram = true)
    public QueryResultStream query(Database database, String query) throws QueryMalformedException,
            TableNotFoundException {
        log.trace("get data via query: {}", query);
        Connection connection = null;
        try {
            final long start = System.currentTimeMillis();
            // Sequential BLOB reads need the protocol ceiling, rather than a heap-derived buffer limit.
            connection = DriverManager.getConnection(getSparkJdbcUrl(database) + "&maxAllowedPacket=1073741824", database.getContainer().getUsername(),
                    database.getContainer().getPassword());
            final Statement statement = connection.createStatement(java.sql.ResultSet.TYPE_FORWARD_ONLY, java.sql.ResultSet.CONCUR_READ_ONLY);
            /* Sequential access also streams individual BLOB columns in Connector/J 4. */
            statement.setFetchSize(FETCH_SIZE);
            final QueryResultStream result = new QueryResultStream(connection, statement.executeQuery(query));
            log.atDebug()
                    .setMessage("executed query in database " + database.getInternalName())
                    .addKeyValue(Constants.DURATION, System.currentTimeMillis() - start)
                    .addKeyValue(Constants.ACTION, "jdbc_get_data")
                    .log();
            return result;
        } catch (SQLException e) {
            if (connection != null) {
                try {
                    connection.close();
                } catch (SQLException ex) {
                    log.warn("Failed to close connection: {}", ex.getMessage());
                }
            }
            if (e instanceof SQLSyntaxErrorException && e.getMessage().contains("doesn't exist")) {
                log.atError()
                        .setMessage("Failed to find named reference")
                        .setCause(e)
                        .log();
                throw new TableNotFoundException("Failed to find named reference: " + e.getMessage()) /* remove throwable on purpose, clutters the output */;
            }
            log.error("Malformed query: {}", e.getMessage());
            throw new QueryMalformedException("Malformed query: " + e.getMessage(), e);
        }
    }

    @Override
    public Dataset<Row> getCsv(List<String> columns, String key, String delimiter, Boolean withHeader)
            throws StorageNotFoundException, StorageUnavailableException, MalformedException, TableMalformedException {
        final String path = "s3a://" + s3Config.getS3Bucket() + "/" + key + "/";
        Dataset<Row> dataset;
        try {
            dataset = (Dataset<Row>) sparkSession.read()
                    .option("delimiter", delimiter)
                    .option("header", withHeader)
                    .csv(path);
            log.atDebug()
                    .setMessage("read dataset from path: " + path)
                    .addKeyValue(Constants.FORMAT, "csv")
                    .addKeyValue(Constants.S3_KEY, key)
                    .addKeyValue(Constants.S3_BUCKET, s3Config.getS3Bucket())
                    .addKeyValue("header", withHeader)
                    .log();
        } catch (Exception e) {
            if (e instanceof AnalysisException) {
                final AnalysisException exception = (AnalysisException) e;
                if (exception.getSimpleMessage().contains("PATH_NOT_FOUND")) {
                    log.atError()
                            .setMessage("Failed to find dataset " + key + " in storage service")
                            .addKeyValue(Constants.S3_KEY, key)
                            .setCause(e)
                            .log();
                    throw new StorageNotFoundException("Failed to find dataset in storage service: " + e.getMessage());
                }
                if (exception.getSimpleMessage().contains("UNRESOLVED_COLUMN")) {
                    log.atError()
                            .setMessage("Failed to resolve column from dataset in database")
                            .addKeyValue(Constants.S3_KEY, key)
                            .setCause(e)
                            .log();
                    throw new TableMalformedException("Failed to resolve column from dataset in database: " + e.getMessage());
                }
            } else if (e instanceof SparkException) {
                final SparkException exception = (SparkException) e;
                if (exception.getMessage().contains("FAILED_READ_FILE")) {
                    log.atError()
                            .setMessage("Failed to read dataset " + key + ": " + e.getMessage())
                            .addKeyValue(Constants.S3_KEY, key)
                            .setCause(e)
                            .log();
                    throw new StorageUnavailableException("Failed to read dataset " + key + ": " + e.getMessage());
                }
            } else if (e instanceof IllegalArgumentException) {
                log.atError()
                        .setMessage("Failed to map columns: " + e.getMessage())
                        .addKeyValue(Constants.S3_KEY, key)
                        .setCause(e)
                        .log();
                throw new MalformedException("location", "the uploaded CSV must have one field per table column");
            }
            log.atError()
                    .setMessage("Failed to connect to storage service: " + e.getMessage())
                    .addKeyValue(Constants.S3_KEY, key)
                    .setCause(e)
                    .log();
            throw new StorageUnavailableException("Failed to connect to storage service: " + e.getMessage());
        }
        dataset = dataset.toDF(csvColumns(columns, dataset.columns(), withHeader));
        /* reorder */
        final List<Column> columnOrder = columns.stream()
                .map(Column::new)
                .toList();
        try {
            return dataset.select(columnOrder.toArray(new Column[0]));
        } catch (Exception e) {
            if (e instanceof ExtendedAnalysisException exception) {
                log.atError()
                        .setMessage("Failed to resolve column from dataset in database")
                        .addKeyValue(Constants.S3_KEY, key)
                        .setCause(e)
                        .log();
                throw new TableMalformedException("Failed to resolve column from dataset in database: " + exception.getSimpleMessage());
            }
            log.atError()
                    .setMessage("Failed to select columns from dataset")
                    .addKeyValue(Constants.S3_KEY, key)
                    .setCause(e)
                    .log();
            throw new MalformedException("location", "the CSV header must name the target columns");
        }
    }

    static String[] csvColumns(List<String> columns, String[] names, boolean header) throws MalformedException {
        if (columns.size() != names.length)
            throw new MalformedException("location", "the uploaded CSV must have one field per table column");
        if (!header) return columns.toArray(String[]::new);
        var seen = new HashSet<String>();
        var mapped = new String[names.length];
        for (int i = 0; i < names.length; i++) {
            // Accept the display names produced by the Python client as well as internal names.
            String name = columns.contains(names[i]) ? names[i] : DatabaseNames.internalName(names[i]);
            if (!columns.contains(name))
                throw new MalformedException("file.header[" + i + "]", "does not name a column in this table");
            if (!seen.add(name))
                throw new MalformedException("file.header[" + i + "]", "names a column more than once");
            mapped[i] = name;
        }
        return mapped;
    }

}
