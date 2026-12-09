package io.ontomato.dataengine.core.db.onn;

import java.sql.Array;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Translates PostgreSQL-flavored JDBC SQL and parameters emitted by data-engine DAOs
 * into SQLite 3.49+ compatible SQL for ONN-Core's embedded SQLite engine.
 */
public final class OnnSqlDialect {

    private static final Pattern PG_CAST = Pattern.compile(
            "::(?:jsonb|json|uuid|text|varchar|boolean|bool|timestamptz|timestamp|bigint|integer|int|numeric|double\\s+precision|bytea)(?:\\[\\])?",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern FOR_UPDATE = Pattern.compile(
            "\\bFOR\\s+UPDATE(?:\\s+OF\\s+[a-zA-Z0-9_,\\s]+?)?(?:\\s+NOWAIT|\\s+SKIP\\s+LOCKED)?(?=\\s*(?:;|$|\\)))",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern ANY_PARAM = Pattern.compile(
            "([a-zA-Z0-9_.\"]+)\\s*=\\s*ANY\\s*\\(\\s*\\?\\s*\\)",
            Pattern.CASE_INSENSITIVE);

    private OnnSqlDialect() {
    }

    public record TranslatedSql(boolean noop, String sql, Object[] params, boolean returnsRows) {
    }

    public static TranslatedSql translate(String rawSql, List<Object> rawParams) {
        String trimmed = rawSql == null ? "" : rawSql.trim();
        if (trimmed.isEmpty()
                || trimmed.regionMatches(true, 0, "CREATE EXTENSION", 0, "CREATE EXTENSION".length())
                || trimmed.regionMatches(true, 0, "SET LOCAL ", 0, "SET LOCAL ".length())) {
            return new TranslatedSql(true, "", new Object[0], false);
        }

        // Expand `col = ANY(?)` when the corresponding JDBC parameter is a java.sql.Array or Object[]
        StringBuilder expandedSql = new StringBuilder();
        List<Object> expandedParams = new ArrayList<>();
        int paramCursor = 0;

        Matcher anyMatcher = ANY_PARAM.matcher(trimmed);
        int lastEnd = 0;
        while (anyMatcher.find()) {
            String before = trimmed.substring(lastEnd, anyMatcher.start());
            int qBefore = countQuestionMarks(before);
            for (int i = 0; i < qBefore && paramCursor < rawParams.size(); i++) {
                expandedParams.add(encodeParam(rawParams.get(paramCursor++)));
            }
            expandedSql.append(before);

            Object arrParam = paramCursor < rawParams.size() ? rawParams.get(paramCursor++) : null;
            Object[] elements = extractArrayElements(arrParam);
            if (elements == null || elements.length == 0) {
                expandedSql.append("1 = 0");
            } else {
                expandedSql.append(anyMatcher.group(1)).append(" IN (");
                for (int i = 0; i < elements.length; i++) {
                    if (i > 0) expandedSql.append(", ");
                    expandedSql.append('?');
                    expandedParams.add(encodeParam(elements[i]));
                }
                expandedSql.append(')');
            }
            lastEnd = anyMatcher.end();
        }
        String tail = trimmed.substring(lastEnd);
        expandedSql.append(tail);
        while (paramCursor < rawParams.size()) {
            expandedParams.add(encodeParam(rawParams.get(paramCursor++)));
        }

        String sql = expandedSql.toString();
        sql = PG_CAST.matcher(sql).replaceAll("");
        sql = FOR_UPDATE.matcher(sql).replaceAll("");
        sql = sql.replaceAll("(?i)\\bILIKE\\b", "LIKE");
        sql = sql.replaceAll("(?i)\\bIS\\s+DISTINCT\\s+FROM\\b", "IS NOT");
        sql = sql.replaceAll("(?i)\\bDEFAULT\\s+now\\(\\)", "DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ','now'))");
        sql = sql.replaceAll("(?i)\\bnow\\(\\)", "strftime('%Y-%m-%dT%H:%M:%fZ','now')");
        sql = sql.replaceAll("(?i)\\bBIGSERIAL\\b", "INTEGER PRIMARY KEY AUTOINCREMENT");
        sql = sql.replaceAll("(?i)\\bGENERATED\\s+ALWAYS\\s+AS\\s+IDENTITY\\b", "AUTOINCREMENT");
        sql = sql.replaceAll("(?i)\\bTIMESTAMPTZ\\b", "TEXT");
        sql = sql.replaceAll("(?i)\\bJSONB\\b", "TEXT");
        sql = sql.replaceAll("(?i)\\bUUID\\b", "TEXT");
        sql = sql.replaceAll("(?i)\\bBYTEA\\b", "BLOB");

        // SQLite does not support `ALTER TABLE ... ADD COLUMN IF NOT EXISTS` in older syntax;
        // SQLite 3.49 handles standard ADD COLUMN (duplicate column errors are swallowed on startup DDL).
        sql = sql.replaceAll("(?i)\\bADD\\s+COLUMN\\s+IF\\s+NOT\\s+EXISTS\\b", "ADD COLUMN");

        String upper = sql.trim().toUpperCase();
        boolean returnsRows = upper.startsWith("SELECT")
                || upper.startsWith("WITH")
                || upper.startsWith("PRAGMA")
                || upper.contains(" RETURNING ");

        return new TranslatedSql(false, sql, expandedParams.toArray(), returnsRows);
    }

    public static Object encodeParam(Object val) {
        if (val == null) return null;
        if (val instanceof Timestamp ts) return ts.toInstant().toString();
        if (val instanceof Date d) return d.toInstant().toString();
        if (val instanceof Boolean b) return b ? 1 : 0;
        return val;
    }

    private static int countQuestionMarks(String s) {
        int count = 0;
        boolean inSingle = false;
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch == '\'') inSingle = !inSingle;
            else if (ch == '?' && !inSingle) count++;
        }
        return count;
    }

    private static Object[] extractArrayElements(Object param) {
        if (param == null) return null;
        if (param instanceof Object[] arr) return arr;
        if (param instanceof Array sqlArr) {
            try {
                Object raw = sqlArr.getArray();
                return raw instanceof Object[] arr ? arr : null;
            } catch (SQLException e) {
                return null;
            }
        }
        return null;
    }
}
