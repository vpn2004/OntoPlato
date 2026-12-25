package io.ontomato.dataengine.core.db.onn;

import io.onncore.client.OnnClient;
import io.onncore.client.OnnSqlClient;

import javax.sql.DataSource;
import java.io.PrintWriter;
import java.lang.reflect.Proxy;
import java.sql.Array;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ParameterMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Logger;

/**
 * Lightweight JDBC {@link DataSource} bridge backed by ONN-Core v16.0+ embedded SQLite gRPC service.
 * Enables Spring {@code JdbcTemplate} to operate in zero-PostgreSQL deployments.
 */
public final class OnnCoreSqliteDataSource implements DataSource, AutoCloseable {

    private final OnnClient client;
    private final OnnSqlClient sqlClient;
    private final String dbName;
    private final boolean ownsClient;
    private final AtomicBoolean dbEnsured = new AtomicBoolean(false);
    private PrintWriter logWriter;
    private int loginTimeout = 30;

    public OnnCoreSqliteDataSource(OnnClient client, String dbName, boolean ownsClient) {
        if (client == null) throw new IllegalArgumentException("OnnClient must not be null");
        if (dbName == null || dbName.isBlank()) throw new IllegalArgumentException("dbName must not be blank");
        this.client = client;
        this.dbName = dbName.trim();
        this.sqlClient = client.sql(this.dbName);
        this.ownsClient = ownsClient;
        OnnCoreSqliteJdbcDriver.register(this.dbName, this);
    }

    public void ensureDatabase() {
        if (dbEnsured.compareAndSet(false, true)) {
            try {
                sqlClient.createDatabaseIfNotExists("OntoPlato data-engine relational DB " + dbName);
            } catch (RuntimeException e) {
                dbEnsured.set(false);
                throw e;
            }
        }
    }

    @Override
    public Connection getConnection() {
        return getConnectionForSchema(null);
    }

    public Connection getConnectionForSchema(String currentSchema) {
        ensureDatabase();
        return createConnectionProxy(currentSchema);
    }

    @Override
    public Connection getConnection(String username, String password) {
        return getConnection();
    }

    @Override
    public void close() {
        OnnCoreSqliteJdbcDriver.unregister(this.dbName, this);
        if (ownsClient) {
            client.close();
        }
    }

    @Override
    public PrintWriter getLogWriter() {
        return logWriter;
    }

    @Override
    public void setLogWriter(PrintWriter out) {
        this.logWriter = out;
    }

    @Override
    public void setLoginTimeout(int seconds) {
        this.loginTimeout = seconds;
    }

    @Override
    public int getLoginTimeout() {
        return loginTimeout;
    }

    @Override
    public Logger getParentLogger() throws SQLFeatureNotSupportedException {
        throw new SQLFeatureNotSupportedException("Not supported");
    }

    @Override
    public <T> T unwrap(Class<T> iface) throws SQLException {
        if (iface.isInstance(this)) return iface.cast(this);
        throw new SQLException("Cannot unwrap to " + iface.getName());
    }

    @Override
    public boolean isWrapperFor(Class<?> iface) {
        return iface.isInstance(this);
    }

    private Connection createConnectionProxy(String currentSchema) {
        final boolean[] autoCommit = { true };
        final boolean[] closed = { false };
        return (Connection) Proxy.newProxyInstance(
                Connection.class.getClassLoader(),
                new Class<?>[] { Connection.class },
                (proxy, method, args) -> {
                    String name = method.getName();
                    return switch (name) {
                        case "prepareStatement" -> createPreparedStatementProxy((Connection) proxy, (String) args[0], currentSchema);
                        case "createStatement" -> createStatementProxy((Connection) proxy, currentSchema);
                        case "createArrayOf" -> createArrayProxy((Object[]) args[1]);
                        case "getMetaData" -> createDatabaseMetaDataProxy((Connection) proxy);
                        case "getSchema" -> currentSchema;
                        case "getAutoCommit" -> autoCommit[0];
                        case "setAutoCommit" -> {
                            autoCommit[0] = (Boolean) args[0];
                            yield null;
                        }
                        case "commit", "rollback" -> null;
                        case "close" -> {
                            closed[0] = true;
                            yield null;
                        }
                        case "isClosed" -> closed[0];
                        case "isValid" -> !closed[0];
                        case "getWarnings" -> null;
                        case "clearWarnings" -> null;
                        case "isReadOnly" -> false;
                        case "setReadOnly" -> null;
                        case "getTransactionIsolation" -> Connection.TRANSACTION_SERIALIZABLE;
                        case "setTransactionIsolation" -> null;
                        case "toString" -> "OnnCoreConnection(" + dbName + (currentSchema == null ? "" : ",schema=" + currentSchema) + ")";
                        case "equals" -> proxy == args[0];
                        case "hashCode" -> System.identityHashCode(proxy);
                        default -> defaultReturn(method.getReturnType());
                    };
                });
    }

    private DatabaseMetaData createDatabaseMetaDataProxy(Connection ownerConn) {
        return (DatabaseMetaData) Proxy.newProxyInstance(
                DatabaseMetaData.class.getClassLoader(),
                new Class<?>[] { DatabaseMetaData.class },
                (proxy, method, args) -> switch (method.getName()) {
                    case "getDriverName" -> "ONN-Core SQLite JDBC Bridge";
                    case "getDriverVersion" -> "16.0.1";
                    case "getDatabaseProductName" -> "SQLite";
                    case "getDatabaseProductVersion" -> "3.49.0";
                    case "getDatabaseMajorVersion" -> 3;
                    case "getDatabaseMinorVersion" -> 49;
                    case "getJDBCMajorVersion" -> 4;
                    case "getJDBCMinorVersion" -> 3;
                    case "getURL" -> "jdbc:onn-core://" + dbName;
                    case "getUserName" -> "onn-core";
                    case "getConnection" -> ownerConn;
                    case "supportsBatchUpdates" -> true;
                    case "supportsTransactions" -> true;
                    default -> defaultReturn(method.getReturnType());
                });
    }

    private Statement createStatementProxy(Connection ownerConn, String currentSchema) {
        final int[] lastUpdateCount = { 0 };
        final ResultSet[] lastRs = { null };
        final List<String> batchSqls = new ArrayList<>();
        return (Statement) Proxy.newProxyInstance(
                Statement.class.getClassLoader(),
                new Class<?>[] { Statement.class },
                (proxy, method, args) -> {
                    String name = method.getName();
                    return switch (name) {
                        case "getConnection" -> ownerConn;
                        case "execute" -> {
                            String qualified = OnnSqlDialect.qualifyCurrentSchema((String) args[0], currentSchema);
                            List<String> stmts = OnnSqlDialect.splitTopLevelStatements(qualified);
                            if (stmts.size() > 1) {
                                int totalUpdated = 0;
                                for (String s : stmts) {
                                    OnnSqlDialect.TranslatedSql tr = OnnSqlDialect.translate(s, List.of());
                                    if (!tr.noop() && !tr.returnsRows()) {
                                        totalUpdated += execIgnoringDuplicateColumn(tr.sql(), tr.params());
                                    }
                                }
                                lastUpdateCount[0] = totalUpdated;
                                lastRs[0] = null;
                                yield false;
                            }
                            OnnSqlDialect.TranslatedSql tr = OnnSqlDialect.translate(qualified, List.of());
                            if (tr.noop()) {
                                lastUpdateCount[0] = 0;
                                lastRs[0] = null;
                                yield false;
                            }
                            if (tr.returnsRows()) {
                                lastRs[0] = createResultSetProxy(queryRows(tr.sql(), tr.params()));
                                lastUpdateCount[0] = -1;
                                yield true;
                            }
                            lastUpdateCount[0] = execIgnoringDuplicateColumn(tr.sql(), tr.params());
                            lastRs[0] = null;
                            yield false;
                        }
                        case "executeQuery" -> {
                            String qualified = OnnSqlDialect.qualifyCurrentSchema((String) args[0], currentSchema);
                            OnnSqlDialect.TranslatedSql tr = OnnSqlDialect.translate(qualified, List.of());
                            yield createResultSetProxy(tr.noop() ? List.of() : sqlClient.queryForList(tr.sql(), tr.params()));
                        }
                        case "executeUpdate" -> {
                            String qualified = OnnSqlDialect.qualifyCurrentSchema((String) args[0], currentSchema);
                            List<String> stmts = OnnSqlDialect.splitTopLevelStatements(qualified);
                            if (stmts.size() > 1) {
                                int totalUpdated = 0;
                                for (String s : stmts) {
                                    OnnSqlDialect.TranslatedSql tr = OnnSqlDialect.translate(s, List.of());
                                    if (!tr.noop() && !tr.returnsRows()) {
                                        totalUpdated += execIgnoringDuplicateColumn(tr.sql(), tr.params());
                                    }
                                }
                                yield totalUpdated;
                            }
                            OnnSqlDialect.TranslatedSql tr = OnnSqlDialect.translate(qualified, List.of());
                            yield tr.noop() ? 0 : execIgnoringDuplicateColumn(tr.sql(), tr.params());
                        }
                        case "addBatch" -> {
                            if (args != null && args.length > 0 && args[0] instanceof String s) {
                                batchSqls.add(OnnSqlDialect.qualifyCurrentSchema(s, currentSchema));
                            }
                            yield null;
                        }
                        case "clearBatch" -> {
                            batchSqls.clear();
                            yield null;
                        }
                        case "executeBatch" -> {
                            int[] counts = new int[batchSqls.size()];
                            for (int i = 0; i < batchSqls.size(); i++) {
                                OnnSqlDialect.TranslatedSql tr = OnnSqlDialect.translate(batchSqls.get(i), List.of());
                                counts[i] = tr.noop() ? 0 : execIgnoringDuplicateColumn(tr.sql(), tr.params());
                            }
                            batchSqls.clear();
                            yield counts;
                        }
                        case "executeLargeBatch" -> {
                            long[] counts = new long[batchSqls.size()];
                            for (int i = 0; i < batchSqls.size(); i++) {
                                OnnSqlDialect.TranslatedSql tr = OnnSqlDialect.translate(batchSqls.get(i), List.of());
                                counts[i] = tr.noop() ? 0L : execIgnoringDuplicateColumn(tr.sql(), tr.params());
                            }
                            batchSqls.clear();
                            yield counts;
                        }
                        case "getResultSet" -> lastRs[0];
                        case "getUpdateCount" -> lastUpdateCount[0];
                        case "getMoreResults" -> false;
                        case "close", "setFetchSize", "setMaxRows", "setQueryTimeout", "clearWarnings" -> null;
                        case "getWarnings" -> null;
                        case "isClosed" -> false;
                        default -> defaultReturn(method.getReturnType());
                    };
                });
    }

    private PreparedStatement createPreparedStatementProxy(Connection ownerConn, String rawSqlInput, String currentSchema) {
        final String rawSql = OnnSqlDialect.qualifyCurrentSchema(rawSqlInput, currentSchema);
        final List<Object> params = new ArrayList<>();
        final List<List<Object>> batchParams = new ArrayList<>();
        final int[] lastUpdateCount = { 0 };
        final ResultSet[] lastRs = { null };
        return (PreparedStatement) Proxy.newProxyInstance(
                PreparedStatement.class.getClassLoader(),
                new Class<?>[] { PreparedStatement.class },
                (proxy, method, args) -> {
                    String name = method.getName();
                    if ("getConnection".equals(name)) {
                        return ownerConn;
                    }
                    if ("getParameterMetaData".equals(name)) {
                        return createParameterMetaDataProxy();
                    }
                    if (name.startsWith("set") && args != null && args.length >= 2 && args[0] instanceof Integer idx) {
                        if ("setNull".equals(name)) {
                            setParam(params, idx, null);
                        } else {
                            setParam(params, idx, args[1]);
                        }
                        return null;
                    }
                    return switch (name) {
                        case "executeQuery" -> {
                            OnnSqlDialect.TranslatedSql tr = OnnSqlDialect.translate(rawSql, params);
                            yield createResultSetProxy(tr.noop() ? List.of() : queryRows(tr.sql(), tr.params()));
                        }
                        case "executeUpdate" -> {
                            if (params.isEmpty()) {
                                List<String> stmts = OnnSqlDialect.splitTopLevelStatements(rawSql);
                                if (stmts.size() > 1) {
                                    int totalUpdated = 0;
                                    for (String s : stmts) {
                                        OnnSqlDialect.TranslatedSql tr = OnnSqlDialect.translate(s, List.of());
                                        if (!tr.noop() && !tr.returnsRows()) {
                                            totalUpdated += execIgnoringDuplicateColumn(tr.sql(), tr.params());
                                        }
                                    }
                                    yield totalUpdated;
                                }
                            }
                            OnnSqlDialect.TranslatedSql tr = OnnSqlDialect.translate(rawSql, params);
                            yield tr.noop() ? 0 : execIgnoringDuplicateColumn(tr.sql(), tr.params());
                        }
                        case "execute" -> {
                            OnnSqlDialect.TranslatedSql tr = OnnSqlDialect.translate(rawSql, params);
                            if (tr.noop()) {
                                lastUpdateCount[0] = 0;
                                lastRs[0] = null;
                                yield false;
                            }
                            if (tr.returnsRows()) {
                                lastRs[0] = createResultSetProxy(queryRows(tr.sql(), tr.params()));
                                lastUpdateCount[0] = -1;
                                yield true;
                            }
                            lastUpdateCount[0] = execIgnoringDuplicateColumn(tr.sql(), tr.params());
                            lastRs[0] = null;
                            yield false;
                        }
                        case "getResultSet" -> lastRs[0];
                        case "getUpdateCount" -> lastUpdateCount[0];
                        case "getMoreResults" -> false;
                        case "addBatch" -> {
                            batchParams.add(new ArrayList<>(params));
                            yield null;
                        }
                        case "clearBatch" -> {
                            batchParams.clear();
                            yield null;
                        }
                        case "executeBatch" -> {
                            int[] counts = new int[batchParams.size()];
                            for (int i = 0; i < batchParams.size(); i++) {
                                OnnSqlDialect.TranslatedSql tr = OnnSqlDialect.translate(rawSql, batchParams.get(i));
                                counts[i] = tr.noop() ? 0 : execIgnoringDuplicateColumn(tr.sql(), tr.params());
                            }
                            batchParams.clear();
                            yield counts;
                        }
                        case "executeLargeBatch" -> {
                            long[] counts = new long[batchParams.size()];
                            for (int i = 0; i < batchParams.size(); i++) {
                                OnnSqlDialect.TranslatedSql tr = OnnSqlDialect.translate(rawSql, batchParams.get(i));
                                counts[i] = tr.noop() ? 0L : execIgnoringDuplicateColumn(tr.sql(), tr.params());
                            }
                            batchParams.clear();
                            yield counts;
                        }
                        case "clearParameters" -> {
                            params.clear();
                            yield null;
                        }
                        case "close", "setFetchSize", "setMaxRows", "setQueryTimeout", "clearWarnings" -> null;
                        case "getWarnings" -> null;
                        case "isClosed" -> false;
                        default -> defaultReturn(method.getReturnType());
                    };
                });
    }

    private static ParameterMetaData createParameterMetaDataProxy() {
        return (ParameterMetaData) Proxy.newProxyInstance(
                ParameterMetaData.class.getClassLoader(),
                new Class<?>[] { ParameterMetaData.class },
                (proxy, method, args) -> switch (method.getName()) {
                    case "getParameterType" -> Types.VARCHAR;
                    case "getParameterTypeName" -> "TEXT";
                    case "getParameterClassName" -> String.class.getName();
                    case "isNullable" -> ParameterMetaData.parameterNullable;
                    default -> defaultReturn(method.getReturnType());
                });
    }

    private static final java.util.regex.Pattern ROW_TO_JSON_WRAPPER = java.util.regex.Pattern.compile(
            "^SELECT\\s+row_to_json\\s*\\(\\s*([a-zA-Z0-9_]+)\\s*\\)\\s+FROM\\s*\\((.+)\\)\\s*\\1\\s*;?$",
            java.util.regex.Pattern.CASE_INSENSITIVE | java.util.regex.Pattern.DOTALL);
    private static final java.util.regex.Pattern ROW_TO_JSON_TABLE = java.util.regex.Pattern.compile(
            "^SELECT\\s+row_to_json\\s*\\(\\s*([a-zA-Z0-9_]+)\\s*\\)\\s+(FROM\\s+.+)$",
            java.util.regex.Pattern.CASE_INSENSITIVE | java.util.regex.Pattern.DOTALL);

    private List<Map<String, Object>> queryRows(String sql, Object[] params) {
        String trimmed = sql.trim();
        java.util.regex.Matcher m = ROW_TO_JSON_WRAPPER.matcher(trimmed);
        String innerSql = null;
        if (m.matches()) {
            innerSql = m.group(2).trim();
        } else {
            java.util.regex.Matcher tm = ROW_TO_JSON_TABLE.matcher(trimmed);
            if (tm.matches()) {
                innerSql = "SELECT " + tm.group(1) + ".* " + tm.group(2).trim();
            }
        }
        if (innerSql != null) {
            List<Map<String, Object>> innerRows = sqlClient.queryForList(innerSql, params);
            List<Map<String, Object>> wrapped = new ArrayList<>(innerRows.size());
            for (Map<String, Object> row : innerRows) {
                Map<String, Object> hydrated = new java.util.LinkedHashMap<>();
                for (Map.Entry<String, Object> entry : row.entrySet()) {
                    Object val = entry.getValue();
                    if (val instanceof String s && s.length() >= 2
                            && ((s.startsWith("{") && s.endsWith("}")) || (s.startsWith("[") && s.endsWith("]")))) {
                        try {
                            hydrated.put(entry.getKey(), com.alibaba.fastjson2.JSON.parse(s));
                            continue;
                        } catch (RuntimeException ignored) {
                            // keep raw string
                        }
                    }
                    hydrated.put(entry.getKey(), val);
                }
                wrapped.add(Map.of("row_to_json", com.alibaba.fastjson2.JSON.toJSONString(hydrated)));
            }
            return wrapped;
        }
        return sqlClient.queryForList(sql, params);
    }

    private int execIgnoringDuplicateColumn(String sql, Object[] params) {
        try {
            return (int) sqlClient.exec(sql, params).rowsAffected();
        } catch (RuntimeException e) {
            if (sql.toUpperCase().contains("ALTER TABLE")
                    && e.getMessage() != null
                    && e.getMessage().toLowerCase().contains("duplicate column name")) {
                return 0;
            }
            throw e;
        }
    }

    private static void setParam(List<Object> params, int oneBasedIdx, Object val) {
        while (params.size() < oneBasedIdx) {
            params.add(null);
        }
        params.set(oneBasedIdx - 1, val);
    }

    private static Array createArrayProxy(Object[] elements) {
        return (Array) Proxy.newProxyInstance(
                Array.class.getClassLoader(),
                new Class<?>[] { Array.class },
                (proxy, method, args) -> "getArray".equals(method.getName()) ? elements : defaultReturn(method.getReturnType()));
    }

    private static ResultSet createResultSetProxy(List<Map<String, Object>> rows) {
        final int[] cursor = { -1 };
        final boolean[] lastWasNull = { false };
        final List<String> columns = rows.isEmpty() ? List.of() : new ArrayList<>(rows.get(0).keySet());

        ResultSetMetaData metaData = (ResultSetMetaData) Proxy.newProxyInstance(
                ResultSetMetaData.class.getClassLoader(),
                new Class<?>[] { ResultSetMetaData.class },
                (proxy, method, args) -> switch (method.getName()) {
                    case "getColumnCount" -> columns.size();
                    case "getColumnName", "getColumnLabel" -> columns.get(((Integer) args[0]) - 1);
                    default -> defaultReturn(method.getReturnType());
                });

        return (ResultSet) Proxy.newProxyInstance(
                ResultSet.class.getClassLoader(),
                new Class<?>[] { ResultSet.class },
                (proxy, method, args) -> {
                    String name = method.getName();
                    if ("next".equals(name)) {
                        cursor[0]++;
                        return cursor[0] < rows.size();
                    }
                    if ("wasNull".equals(name)) return lastWasNull[0];
                    if ("getMetaData".equals(name)) return metaData;
                    if ("close".equals(name)) return null;
                    if ("isClosed".equals(name)) return false;

                    if (name.startsWith("get") && args != null && args.length >= 1) {
                        Map<String, Object> row = rows.get(cursor[0]);
                        Object raw;
                        if (args[0] instanceof Integer idx) {
                            String col = columns.get(idx - 1);
                            raw = row.get(col);
                        } else {
                            raw = getCaseInsensitive(row, (String) args[0]);
                        }
                        lastWasNull[0] = (raw == null);
                        if ("getObject".equals(name) && args.length >= 2 && args[1] instanceof Class<?> targetType) {
                            return coerceTypedObject(raw, targetType);
                        }
                        return coerceValue(name, raw);
                    }
                    return defaultReturn(method.getReturnType());
                });
    }

    private static Object getCaseInsensitive(Map<String, Object> row, String key) {
        if (row.containsKey(key)) return row.get(key);
        for (Map.Entry<String, Object> entry : row.entrySet()) {
            if (entry.getKey().equalsIgnoreCase(key)) return entry.getValue();
        }
        return null;
    }

    private static Object coerceTypedObject(Object raw, Class<?> targetType) {
        if (raw == null) return null;
        if (targetType.isInstance(raw)) return raw;
        String str = String.valueOf(raw);
        if (targetType == java.time.OffsetDateTime.class) {
            return java.time.OffsetDateTime.parse(str);
        }
        if (targetType == Instant.class) {
            return Instant.parse(str);
        }
        if (targetType == java.time.LocalDateTime.class) {
            return java.time.LocalDateTime.parse(str);
        }
        if (targetType == Timestamp.class) {
            return Timestamp.from(Instant.parse(str));
        }
        if (targetType == java.util.UUID.class) {
            return java.util.UUID.fromString(str);
        }
        if (targetType == Boolean.class) {
            return raw instanceof Number n ? n.intValue() != 0 : Boolean.parseBoolean(str);
        }
        if (targetType == Integer.class) {
            return raw instanceof Number n ? n.intValue() : Integer.parseInt(str);
        }
        if (targetType == Long.class) {
            return raw instanceof Number n ? n.longValue() : Long.parseLong(str);
        }
        if (targetType == Double.class) {
            return raw instanceof Number n ? n.doubleValue() : Double.parseDouble(str);
        }
        if (targetType == String.class) {
            return str;
        }
        return raw;
    }

    private static Object coerceValue(String getter, Object raw) {
        if (raw == null) {
            return switch (getter) {
                case "getInt" -> 0;
                case "getLong" -> 0L;
                case "getDouble" -> 0.0;
                case "getFloat" -> 0.0f;
                case "getBoolean" -> false;
                default -> null;
            };
        }
        return switch (getter) {
            case "getString" -> String.valueOf(raw);
            case "getInt" -> raw instanceof Number n ? n.intValue() : Integer.parseInt(String.valueOf(raw));
            case "getLong" -> raw instanceof Number n ? n.longValue() : Long.parseLong(String.valueOf(raw));
            case "getDouble" -> raw instanceof Number n ? n.doubleValue() : Double.parseDouble(String.valueOf(raw));
            case "getFloat" -> raw instanceof Number n ? n.floatValue() : Float.parseFloat(String.valueOf(raw));
            case "getBoolean" -> raw instanceof Boolean b ? b
                    : raw instanceof Number n ? n.intValue() != 0
                    : Boolean.parseBoolean(String.valueOf(raw));
            case "getTimestamp" -> raw instanceof Timestamp ts ? ts : Timestamp.from(Instant.parse(String.valueOf(raw)));
            case "getBytes" -> raw instanceof byte[] b ? b : String.valueOf(raw).getBytes();
            default -> raw;
        };
    }

    private static Object defaultReturn(Class<?> type) {
        if (!type.isPrimitive()) return null;
        if (type == boolean.class) return false;
        if (type == int.class) return 0;
        if (type == long.class) return 0L;
        if (type == double.class) return 0.0;
        if (type == float.class) return 0.0f;
        return null;
    }
}
