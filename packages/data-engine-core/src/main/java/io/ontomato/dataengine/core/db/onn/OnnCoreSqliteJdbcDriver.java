package io.ontomato.dataengine.core.db.onn;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.Driver;
import java.sql.DriverManager;
import java.sql.DriverPropertyInfo;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.util.Properties;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Logger;

/**
 * In-JVM JDBC {@link Driver} ({@code jdbc:onn-sqlite:<dbName>?currentSchema=<schema>}) bridging
 * {@link DriverManager#getConnection} consumers (such as {@code EpistemeRoutingAdapter}'s internal
 * {@code PostgreAdapter}) to the registered {@link OnnCoreSqliteDataSource} in Zero-PG deployments.
 */
public final class OnnCoreSqliteJdbcDriver implements Driver {

    public static final String URL_PREFIX = "jdbc:onn-sqlite:";

    private static final OnnCoreSqliteJdbcDriver INSTANCE = new OnnCoreSqliteJdbcDriver();
    private static final ConcurrentHashMap<String, OnnCoreSqliteDataSource> REGISTRY = new ConcurrentHashMap<>();

    static {
        try {
            DriverManager.registerDriver(INSTANCE);
        } catch (SQLException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    public static void ensureRegistered() {
        // Triggers static initializer when referenced.
    }

    public static String jdbcUrl(String dbName) {
        ensureRegistered();
        String effective = (dbName == null || dbName.isBlank()) ? "ontoplato_engine" : dbName.trim();
        return URL_PREFIX + effective;
    }

    static void register(String dbName, OnnCoreSqliteDataSource dataSource) {
        ensureRegistered();
        REGISTRY.put(dbName, dataSource);
    }

    static void unregister(String dbName, OnnCoreSqliteDataSource dataSource) {
        REGISTRY.remove(dbName, dataSource);
    }

    @Override
    public Connection connect(String url, Properties info) throws SQLException {
        if (!acceptsURL(url)) {
            return null;
        }
        String rest = url.substring(URL_PREFIX.length());
        int qIdx = rest.indexOf('?');
        String dbName = (qIdx >= 0 ? rest.substring(0, qIdx) : rest).trim();
        String query = qIdx >= 0 ? rest.substring(qIdx + 1) : "";
        String currentSchema = parseQueryParam(query, "currentSchema");

        OnnCoreSqliteDataSource ds = REGISTRY.get(dbName);
        if (ds == null) {
            throw new SQLException("No OnnCoreSqliteDataSource registered for database '" + dbName + "'");
        }
        return ds.getConnectionForSchema(currentSchema);
    }

    private static String parseQueryParam(String query, String key) {
        if (query == null || query.isEmpty()) {
            return null;
        }
        for (String pair : query.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0 && key.equals(pair.substring(0, eq))) {
                String val = URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8).trim();
                return val.isEmpty() ? null : val;
            }
        }
        return null;
    }

    @Override
    public boolean acceptsURL(String url) {
        return url != null && url.startsWith(URL_PREFIX);
    }

    @Override
    public DriverPropertyInfo[] getPropertyInfo(String url, Properties info) {
        return new DriverPropertyInfo[0];
    }

    @Override
    public int getMajorVersion() {
        return 16;
    }

    @Override
    public int getMinorVersion() {
        return 0;
    }

    @Override
    public boolean jdbcCompliant() {
        return false;
    }

    @Override
    public Logger getParentLogger() throws SQLFeatureNotSupportedException {
        throw new SQLFeatureNotSupportedException("Not supported");
    }
}
