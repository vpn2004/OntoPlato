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
            "::(?:jsonb|json|uuid|text|varchar|boolean|bool|timestamptz|timestamp|bigint|integer|int|numeric|double\\s+precision|bytea|vector|tsvector)(?:\\[\\])?",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern FOR_UPDATE = Pattern.compile(
            "\\bFOR\\s+(?:UPDATE|SHARE)(?:\\s+OF\\s+[a-zA-Z0-9_,\\s]+?)?(?:\\s+NOWAIT|\\s+SKIP\\s+LOCKED)?(?=\\s*(?:;|$|\\)))",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern ANY_PARAM = Pattern.compile(
            "([a-zA-Z0-9_.\"]+)\\s*=\\s*ANY\\s*\\(\\s*\\?\\s*\\)",
            Pattern.CASE_INSENSITIVE);

    private static final Pattern PG_ONLY_ALTER = Pattern.compile(
            "^ALTER\\s+TABLE\\s+.+\\b(?:DROP\\s+COLUMN|DROP\\s+CONSTRAINT|ADD\\s+CONSTRAINT|ADD\\s+PRIMARY\\s+KEY|ALTER\\s+COLUMN)\\b",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern INDEX_USING = Pattern.compile(
            "\\bUSING\\s+(?:gin|btree|gist|hash|brin|spgist)\\b",
            Pattern.CASE_INSENSITIVE);

    private OnnSqlDialect() {
    }

    private static final Pattern CTE_ALIAS = Pattern.compile(
            "\\b(?:WITH(?:\\s+RECURSIVE)?|,)\\s*\"([A-Za-z0-9_]+)\"\\s+AS\\s*\\(",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern UNQUALIFIED_QUOTED_TABLE = Pattern.compile(
            "(\\b(?:FROM|JOIN|INTO|UPDATE|TABLE(?:\\s+IF\\s+(?:NOT\\s+)?EXISTS)?)\\s+)\"([A-Za-z0-9_]+)\"(?!\\s*\\.)",
            Pattern.CASE_INSENSITIVE);

    public record TranslatedSql(boolean noop, String sql, Object[] params, boolean returnsRows) {
    }

    /**
     * Qualifies unqualified quoted table names against a connection-scoped {@code currentSchema}
     * (for example {@code episteme_<24hex>}) by mapping {@code "<table>"} to {@code "<schema>__<table>"},
     * preserving CTE aliases and system catalogs.
     */
    public static String qualifyCurrentSchema(String sql, String currentSchema) {
        if (sql == null || currentSchema == null || currentSchema.isBlank()) {
            return sql;
        }
        String schema = currentSchema.trim();
        java.util.Set<String> cteAliases = new java.util.HashSet<>();
        Matcher cteMatcher = CTE_ALIAS.matcher(sql);
        while (cteMatcher.find()) {
            cteAliases.add(cteMatcher.group(1));
        }
        Matcher m = UNQUALIFIED_QUOTED_TABLE.matcher(sql);
        StringBuilder sb = new StringBuilder(sql.length() + 64);
        while (m.find()) {
            String prefix = m.group(1);
            String table = m.group(2);
            if (cteAliases.contains(table)
                    || table.startsWith(schema + "__")
                    || table.regionMatches(true, 0, "pg_", 0, 3)
                    || table.regionMatches(true, 0, "sqlite_", 0, 7)
                    || table.equalsIgnoreCase("information_schema")) {
                m.appendReplacement(sb, Matcher.quoteReplacement(m.group(0)));
            } else {
                m.appendReplacement(sb, Matcher.quoteReplacement(prefix + "\"" + schema + "__" + table + "\""));
            }
        }
        m.appendTail(sb);
        return sb.toString();
    }

    /**
     * Splits a multi-statement SQL script (typically startup DDL with no bind parameters)
     * into individual top-level statements separated by semicolons outside string literals
     * and PostgreSQL dollar-quoted blocks.
     */
    public static List<String> splitTopLevelStatements(String rawSql) {
        List<String> out = new ArrayList<>();
        if (rawSql == null || rawSql.isBlank()) {
            return out;
        }
        StringBuilder cur = new StringBuilder();
        boolean inSingle = false;
        boolean inDollar = false;
        int len = rawSql.length();
        for (int i = 0; i < len; i++) {
            char c = rawSql.charAt(i);
            if (!inSingle && c == '$' && i + 1 < len && rawSql.charAt(i + 1) == '$') {
                inDollar = !inDollar;
                cur.append("$$");
                i++;
                continue;
            }
            if (!inDollar && c == '\'') {
                inSingle = !inSingle;
                cur.append(c);
                continue;
            }
            if (!inSingle && !inDollar && c == ';') {
                String stmt = cur.toString().trim();
                if (!stmt.isEmpty()) {
                    expandMultiClauseDdl(stmt, out);
                }
                cur.setLength(0);
                continue;
            }
            cur.append(c);
        }
        String tail = cur.toString().trim();
        if (!tail.isEmpty()) {
            expandMultiClauseDdl(tail, out);
        }
        return out;
    }

    private static void expandMultiClauseDdl(String stmt, List<String> out) {
        // Expand `DROP TABLE IF EXISTS a, b` into separate SQLite DROP TABLE statements
        Matcher dropMatch = Pattern.compile("^DROP\\s+TABLE\\s+(IF\\s+EXISTS\\s+)?(.+)$", Pattern.CASE_INSENSITIVE).matcher(stmt);
        if (dropMatch.matches() && dropMatch.group(2).contains(",")) {
            String ifExists = dropMatch.group(1) != null ? dropMatch.group(1) : "";
            for (String tbl : dropMatch.group(2).split(",")) {
                String t = tbl.trim();
                if (!t.isEmpty()) {
                    out.add("DROP TABLE " + ifExists + t);
                }
            }
            return;
        }
        // Expand multi-clause `ALTER TABLE tbl ADD COLUMN ..., ADD COLUMN ...`
        Matcher alterMatch = Pattern.compile("^ALTER\\s+TABLE\\s+([a-zA-Z0-9_.\"]+)\\s+(.+)$", Pattern.CASE_INSENSITIVE | Pattern.DOTALL).matcher(stmt);
        if (alterMatch.matches() && alterMatch.group(2).contains(",")) {
            String tbl = alterMatch.group(1);
            String body = alterMatch.group(2);
            List<String> clauses = splitTopLevelCommas(body);
            if (clauses.size() > 1) {
                for (String clause : clauses) {
                    out.add("ALTER TABLE " + tbl + " " + clause);
                }
                return;
            }
        }
        out.add(stmt);
    }

    private static List<String> splitTopLevelCommas(String body) {
        List<String> parts = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        int depth = 0;
        boolean inSingle = false;
        for (int i = 0; i < body.length(); i++) {
            char c = body.charAt(i);
            if (c == '\'') inSingle = !inSingle;
            else if (!inSingle && c == '(') depth++;
            else if (!inSingle && c == ')') depth--;
            else if (!inSingle && depth == 0 && c == ',') {
                String s = cur.toString().trim();
                if (!s.isEmpty()) parts.add(s);
                cur.setLength(0);
                continue;
            }
            cur.append(c);
        }
        String tail = cur.toString().trim();
        if (!tail.isEmpty()) parts.add(tail);
        return parts;
    }

    public static TranslatedSql translate(String rawSql, List<Object> rawParams) {
        String trimmed = rawSql == null ? "" : rawSql.trim();
        if (trimmed.isEmpty()
                || trimmed.regionMatches(true, 0, "CREATE EXTENSION", 0, "CREATE EXTENSION".length())
                || trimmed.regionMatches(true, 0, "CREATE SCHEMA", 0, "CREATE SCHEMA".length())
                || trimmed.regionMatches(true, 0, "DROP SCHEMA", 0, "DROP SCHEMA".length())
                || trimmed.regionMatches(true, 0, "SET LOCAL ", 0, "SET LOCAL ".length())
                || trimmed.regionMatches(true, 0, "DO $$", 0, "DO $$".length())
                || trimmed.regionMatches(true, 0, "CREATE OR REPLACE FUNCTION", 0, "CREATE OR REPLACE FUNCTION".length())
                || trimmed.regionMatches(true, 0, "CREATE OR REPLACE TRIGGER", 0, "CREATE OR REPLACE TRIGGER".length())
                || trimmed.regionMatches(true, 0, "CREATE TRIGGER", 0, "CREATE TRIGGER".length())
                || trimmed.regionMatches(true, 0, "DROP TRIGGER", 0, "DROP TRIGGER".length())
                || trimmed.regionMatches(true, 0, "CREATE SEQUENCE", 0, "CREATE SEQUENCE".length())
                || PG_ONLY_ALTER.matcher(trimmed).find()) {
            return new TranslatedSql(true, "", new Object[0], false);
        }

        String lower = trimmed.toLowerCase();
        if (lower.startsWith("select pg_advisory_")) {
            return new TranslatedSql(false, "SELECT 1", new Object[0], true);
        }
        if (lower.startsWith("select set_config(") || lower.startsWith("select pg_catalog.set_config(")) {
            return new TranslatedSql(false, "SELECT ''", new Object[0], true);
        }
        if (lower.startsWith("update ")
                && (lower.contains("jsonb_array_elements")
                        || lower.contains("jsonb_agg(")
                        || lower.contains("|| jsonb_build_object(")
                        || lower.contains(" @? "))) {
            return new TranslatedSql(true, "", new Object[0], false);
        }
        if (lower.contains("information_schema.columns") || lower.contains("pg_attribute")) {
            return new TranslatedSql(false, "SELECT 0", new Object[0], true);
        }
        if (lower.contains("information_schema.tables")) {
            if (lower.contains("count(")) {
                Object[] p = rawParams.isEmpty() ? new Object[0] : new Object[] { encodeParam(rawParams.get(0)) };
                String q = p.length == 1
                        ? "SELECT count(*) FROM sqlite_master WHERE type='table' AND name = ?"
                        : "SELECT count(*) FROM sqlite_master WHERE type='table'";
                return new TranslatedSql(false, q, p, true);
            }
            if (lower.contains("like 'vector-%'")) {
                return new TranslatedSql(
                        false,
                        "SELECT name AS table_name FROM sqlite_master WHERE type='table' AND name LIKE 'vector-%'",
                        new Object[0],
                        true);
            }
            if (lower.contains("like ?") && !rawParams.isEmpty()) {
                return new TranslatedSql(
                        false,
                        "SELECT name AS table_name FROM sqlite_master WHERE type='table' AND name LIKE ?",
                        new Object[] { encodeParam(rawParams.get(0)) },
                        true);
            }
            return new TranslatedSql(
                    false,
                    "SELECT name AS table_name FROM sqlite_master WHERE type='table'",
                    new Object[0],
                    true);
        }
        if (lower.contains("pg_indexes")) {
            if (lower.contains("count(")) {
                return new TranslatedSql(false, "SELECT 0", new Object[0], true);
            }
            return new TranslatedSql(
                    false,
                    "SELECT name AS indexname FROM sqlite_master WHERE type='index' AND 1=0",
                    new Object[0],
                    true);
        }
        if (lower.contains("to_regclass(")) {
            if (rawParams.size() == 1 && rawParams.get(0) != null) {
                String tbl = String.valueOf(rawParams.get(0)).replace("\"", "");
                if (tbl.contains(".")) tbl = tbl.substring(tbl.lastIndexOf('.') + 1);
                return new TranslatedSql(
                        false,
                        "SELECT EXISTS(SELECT 1 FROM sqlite_master WHERE type IN ('table','view') AND name = ?)",
                        new Object[] { tbl },
                        true);
            }
            return new TranslatedSql(false, "SELECT 0", new Object[0], true);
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
        // Flatten per-domain Episteme schemas `"episteme_<hex>"."<table>"` (or `.identifier`) into isolated SQLite tables/indexes
        sql = sql.replaceAll("\"episteme_([0-9a-fA-F]{24})\"\\.\"?([a-zA-Z0-9_]+)\"?", "\"episteme_$1__$2\"");
        sql = sql.replaceAll(
                "(?i)\\bCREATE\\s+(UNIQUE\\s+)?INDEX\\s+(IF\\s+NOT\\s+EXISTS\\s+)?\"?(?!episteme_[0-9a-fA-F]{24}__)([a-zA-Z0-9_]+)\"?\\s+ON\\s+\"episteme_([0-9a-fA-F]{24})__([a-zA-Z0-9_]+)\"",
                "CREATE $1INDEX $2\"episteme_$4__$3\" ON \"episteme_$4__$5\"");
        // SQLite has no btree key-size cap and lacks built-in md5(); unwrap md5(expr) -> (expr)
        sql = sql.replaceAll("(?i)\\bmd5\\s*\\(", "(");
        // Strip `"public".` schema prefix if present
        sql = sql.replace("\"public\".", "");
        // Rewrite PostgreSQL C/POSIX collation to SQLite BINARY collation
        sql = sql.replaceAll("(?i)\\bCOLLATE\\s+(?:\"C\"|'C'|\"POSIX\"|'POSIX'|C|POSIX)(?=\\s|$|,|\\))", "COLLATE BINARY");
        // Rewrite PostgreSQL JSON path extraction `col#>>'{a,b}'` into SQLite `json_extract(col, '$.a.b')`
        sql = rewriteJsonPathExtract(sql);
        // Rewrite PostgreSQL JSONB object merge (`col || '{...}'::jsonb` or `col || ?::jsonb`) into SQLite json_patch()
        sql = sql.replaceAll(
                "([a-zA-Z0-9_.\"]+)\\s*\\|\\|\\s*('\\{[^']*\\}'::jsonb|\\?::jsonb)",
                "json_patch($1, $2)");
        sql = PG_CAST.matcher(sql).replaceAll("");
        sql = FOR_UPDATE.matcher(sql).replaceAll("");
        sql = sql.replaceAll("(?i)\\bILIKE\\b", "LIKE");
        // SQLite supports row-value tuples `(a, b)` natively without PostgreSQL's `ROW(...)` keyword
        sql = sql.replaceAll("(?i)\\bROW\\s*(?=\\()", "");
        sql = sql.replaceAll("(?i)\\b(?:[a-zA-Z0-9_]+\\.)?xmin\\b", "1");
        sql = sql.replaceAll("(?i)\\b(?:[a-zA-Z0-9_]+\\.)?xmax\\b", "0");
        sql = sql.replaceAll("(?i)\\bchar_length\\s*\\(", "length(");
        sql = sql.replaceAll("(?i)\\bbtrim\\s*\\(", "trim(");
        // Translate PostgreSQL substring(expr FROM start FOR len) / substring(expr FROM start) to SQLite substr(...)
        sql = sql.replaceAll("(?i)\\bsubstring\\s*\\(\\s*([^,()]+?)\\s+FROM\\s+([^,()]+?)\\s+FOR\\s+([^()]+?)\\s*\\)", "substr($1, $2, $3)");
        sql = sql.replaceAll("(?i)\\bsubstring\\s*\\(\\s*([^,()]+?)\\s+FROM\\s+([^()]+?)\\s*\\)", "substr($1, $2)");
        sql = sql.replaceAll("(?i)\\bjsonb_typeof\\s*\\(", "json_type(");
        sql = sql.replaceAll("(?i)\\bjsonb_array_length\\s*\\(", "json_array_length(");
        sql = sql.replaceAll("(?i)\\bjsonb_build_object\\s*\\(", "json_object(");
        sql = sql.replaceAll("(?i)\\bjsonb_build_array\\s*\\(", "json_array(");
        sql = sql.replaceAll("(?i)\\bjsonb_strip_nulls\\s*\\(", "json(");
        sql = rewriteJsonbAgg(sql);
        sql = sql.replaceAll("(?i)\\bjsonb_set\\s*\\(", "json_set(");
        sql = sql.replaceAll("(?i)\\bto_jsonb\\s*\\(", "json_quote(");
        sql = rewriteJsonSetPaths(sql);
        sql = sql.replaceAll("(?i)\\(\\s*EXCLUDED\\.content\\s*\\|\\|\\s*(json\\([^;]*?\\)\\))\\s*\\)", "json_patch(EXCLUDED.content, $1)");
        sql = sql.replaceAll("(?i)\\bSELECT\\s+jsonb_array_elements_text\\s*\\(([^)]+)\\)", "SELECT value FROM json_each($1)");
        sql = sql.replaceAll("(?i)\\bFROM\\s+jsonb_array_elements\\s*\\(([^)]+)\\)(?:\\s+AS\\s+[a-zA-Z0-9_]+\\s*\\([a-zA-Z0-9_]+\\))?", "FROM json_each($1)");
        sql = sql.replaceAll("(?i)\\bIS\\s+DISTINCT\\s+FROM\\b", "IS NOT");
        sql = sql.replaceAll("(?i)\\bGREATEST\\s*\\(", "MAX(");
        sql = sql.replaceAll("(?i)\\bLEAST\\s*\\(", "MIN(");
        if (trimmed.regionMatches(true, 0, "ALTER TABLE", 0, "ALTER TABLE".length())) {
            // SQLite ALTER TABLE ADD COLUMN forbids parenthesized expression defaults such as strftime(...)
            sql = sql.replaceAll("(?i)\\bDEFAULT\\s+now\\(\\)", "DEFAULT '1970-01-01T00:00:00.000Z'");
        }
        sql = sql.replaceAll("(?i)\\bDEFAULT\\s+now\\(\\)", "DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ','now'))");
        sql = sql.replaceAll("(?i)\\bnow\\(\\)\\s*([+-])\\s*interval\\s*'([^']+)'", "strftime('%Y-%m-%dT%H:%M:%fZ','now','$1$2')");
        sql = sql.replaceAll("(?i)\\bnow\\(\\)", "strftime('%Y-%m-%dT%H:%M:%fZ','now')");
        sql = sql.replaceAll("(?i)\\b(?:BIG)?SERIAL\\s+PRIMARY\\s+KEY\\b", "INTEGER PRIMARY KEY AUTOINCREMENT");
        sql = sql.replaceAll("(?i)\\bBIGSERIAL\\b", "INTEGER");
        sql = sql.replaceAll(
                "(?i)\\b(?:BIGINT|INTEGER|INT)\\s+GENERATED\\s+(?:ALWAYS|BY\\s+DEFAULT)\\s+AS\\s+IDENTITY(?:\\s+PRIMARY\\s+KEY)?\\b",
                "INTEGER PRIMARY KEY AUTOINCREMENT");
        sql = sql.replaceAll("(?i)\\bGENERATED\\s+(?:ALWAYS|BY\\s+DEFAULT)\\s+AS\\s+IDENTITY\\b", "");
        sql = sql.replaceAll("(?i)\\bTIMESTAMPTZ\\b", "TEXT");
        sql = sql.replaceAll("(?i)\\bJSONB\\b", "TEXT");
        sql = sql.replaceAll("(?i)\\bUUID\\b", "TEXT");
        sql = sql.replaceAll("(?i)\\bBYTEA\\b", "BLOB");

        // SQLite does not support `ALTER TABLE ... ADD COLUMN IF NOT EXISTS` in older syntax;
        // SQLite 3.49 handles standard ADD COLUMN (duplicate column errors are swallowed on startup DDL).
        sql = sql.replaceAll("(?i)\\bADD\\s+COLUMN\\s+IF\\s+NOT\\s+EXISTS\\b", "ADD COLUMN");
        sql = sql.replaceAll("(?i)\\bNULLS\\s+(?:NOT\\s+)?DISTINCT\\b", "");
        sql = INDEX_USING.matcher(sql).replaceAll("");
        sql = sql.replaceAll("(?i)\\bCHECK\\s*\\(\\s*[a-zA-Z0-9_]+\\s*~\\s*'[^']+'\\s*\\)", "");
        // SQLite UPDATE ... FROM requires AS before the target table alias (bare `UPDATE tbl alias SET` fails).
        sql = sql.replaceAll("(?i)^UPDATE\\s+([a-zA-Z0-9_\"]+)\\s+(?!SET\\b|AS\\b)([a-zA-Z_][a-zA-Z0-9_]*)\\s+SET\\b", "UPDATE $1 AS $2 SET");

        String upper = sql.trim().toUpperCase();
        boolean returnsRows = upper.startsWith("SELECT")
                || upper.startsWith("WITH")
                || upper.startsWith("PRAGMA")
                || upper.contains(" RETURNING ");

        return new TranslatedSql(false, sql, expandedParams.toArray(), returnsRows);
    }

    private static final Pattern PG_JSON_PATH_EXTRACT = Pattern.compile(
            "([a-zA-Z0-9_.\"]+)\\s*#>>\\s*'\\{([^}]+)\\}'");

    private static String rewriteJsonPathExtract(String sql) {
        if (!sql.contains("#>>")) {
            return sql;
        }
        Matcher m = PG_JSON_PATH_EXTRACT.matcher(sql);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            String col = m.group(1);
            String path = m.group(2).replaceAll("\\s*,\\s*", ".").trim();
            m.appendReplacement(sb, Matcher.quoteReplacement("json_extract(" + col + ", '$." + path + "')"));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    private static final Pattern PG_JSON_SET_PATH = Pattern.compile(
            ",\\s*'\\{([^}]+)\\}'\\s*,");

    private static String rewriteJsonSetPaths(String sql) {
        if (!sql.contains("json_set(")) {
            return sql;
        }
        Matcher m = PG_JSON_SET_PATH.matcher(sql);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            String path = m.group(1).replaceAll("\\s*,\\s*", ".").trim();
            m.appendReplacement(sb, Matcher.quoteReplacement(", '$." + path + "',"));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    private static String rewriteJsonbAgg(String sql) {
        if (!sql.toLowerCase().contains("jsonb_agg(")) {
            return sql;
        }
        // Rewrite `jsonb_agg(expr ORDER BY ...)` -> `json_group_array(expr)` (SQLite json_group_array does not accept ORDER BY inside)
        StringBuilder out = new StringBuilder();
        int idx = 0;
        String lower = sql.toLowerCase();
        while (idx < sql.length()) {
            int hit = lower.indexOf("jsonb_agg(", idx);
            if (hit < 0) {
                out.append(sql, idx, sql.length());
                break;
            }
            out.append(sql, idx, hit).append("json_group_array(");
            int start = hit + "jsonb_agg(".length();
            int depth = 1;
            int orderPos = -1;
            boolean inSingle = false;
            int i = start;
            for (; i < sql.length() && depth > 0; i++) {
                char c = sql.charAt(i);
                if (c == '\'') inSingle = !inSingle;
                else if (!inSingle) {
                    if (c == '(') depth++;
                    else if (c == ')') depth--;
                    else if (depth == 1 && orderPos < 0 && lower.startsWith("order by ", i)) {
                        orderPos = i;
                    }
                }
            }
            int end = i - 1;
            String inner = orderPos > 0 ? sql.substring(start, orderPos).trim() : sql.substring(start, end);
            out.append(inner).append(')');
            idx = i;
        }
        return out.toString();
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
