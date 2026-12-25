package io.ontomato.dataengine.core.db.onn;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class OnnSqlDialectTest {

    @Test
    void skipsPgOnlyExtensionTriggerAndSetLocalStatements() {
        assertTrue(OnnSqlDialect.translate("CREATE EXTENSION IF NOT EXISTS vector", List.of()).noop());
        assertTrue(OnnSqlDialect.translate("SET LOCAL hnsw.ef_search = 40", List.of()).noop());
        assertTrue(OnnSqlDialect.translate("DROP TRIGGER IF EXISTS ontomato_json_rule_bump_revision ON json_rule", List.of()).noop());
        assertTrue(OnnSqlDialect.translate(
                "CREATE TRIGGER ontomato_json_rule_bump_revision BEFORE UPDATE ON json_rule FOR EACH ROW EXECUTE FUNCTION ontomato_json_rule_bump_revision()",
                List.of()).noop());
    }

    @Test
    void rewritesAlterTableAddColumnDefaultNowToConstantDefaultForSqlite() {
        String alterSql = OnnSqlDialect.translate(
                "ALTER TABLE json_rule ADD COLUMN IF NOT EXISTS updated_at TIMESTAMPTZ NOT NULL DEFAULT now()",
                List.of()).sql();
        assertFalse(alterSql.contains("strftime("), "SQLite ALTER TABLE ADD COLUMN forbids parenthesized expression defaults: " + alterSql);
        assertTrue(alterSql.contains("DEFAULT '1970-01-01T00:00:00.000Z'"), alterSql);

        String createSql = OnnSqlDialect.translate(
                "CREATE TABLE IF NOT EXISTS json_rule (id VARCHAR(64) PRIMARY KEY, updated_at TIMESTAMPTZ NOT NULL DEFAULT now())",
                List.of()).sql();
        assertTrue(createSql.contains("DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ','now'))"), createSql);
    }

    @Test
    void expandsAnyArrayParametersAndStripsCastsAndForUpdate() {
        OnnSqlDialect.TranslatedSql tr = OnnSqlDialect.translate(
                "SELECT id FROM knowledgeindex WHERE status = ? AND domain_id = ? AND knowledge_id = ANY(?) FOR UPDATE SKIP LOCKED",
                List.of(1, "dom-1", new String[] { "k1", "k2" }));

        assertFalse(tr.noop());
        assertTrue(tr.returnsRows());
        assertTrue(tr.sql().contains("knowledge_id IN (?, ?)"));
        assertFalse(tr.sql().toUpperCase().contains("FOR UPDATE"));
        assertEquals(4, tr.params().length);
        assertEquals(1, tr.params()[0]);
        assertEquals("dom-1", tr.params()[1]);
        assertEquals("k1", tr.params()[2]);
        assertEquals("k2", tr.params()[3]);

        OnnSqlDialect.TranslatedSql empty = OnnSqlDialect.translate(
                "SELECT id FROM knowledgeindex WHERE knowledge_id = ANY(?)",
                List.of(new Object[] { new String[0] }));
        assertTrue(empty.sql().contains("1 = 0"));
    }

    @Test
    void translatesDdlTypesAndReturningClause() {
        OnnSqlDialect.TranslatedSql tr = OnnSqlDialect.translate(
                "UPDATE knowledgeindex SET vector_dims = ? WHERE knowledge_id = ? RETURNING domain_id",
                List.of(4, "k1"));
        assertTrue(tr.returnsRows());
    }

    @Test
    void translatesStartupDdlAndPgCatalogProbes() {
        assertTrue(OnnSqlDialect.translate(
                "ALTER TABLE query_runtime_grants DROP COLUMN IF EXISTS package_input", List.of()).noop());
        assertEquals(2, OnnSqlDialect.splitTopLevelStatements(
                "DROP TABLE IF EXISTS a, b").size());
        assertEquals(2, OnnSqlDialect.splitTopLevelStatements(
                "ALTER TABLE t ADD COLUMN IF NOT EXISTS a text, ADD COLUMN IF NOT EXISTS b text").size());

        String bigserial = OnnSqlDialect.translate(
                "CREATE TABLE t (id BIGSERIAL PRIMARY KEY, p JSONB CHECK(jsonb_typeof(p)='object'))", List.of()).sql();
        assertTrue(bigserial.contains("INTEGER PRIMARY KEY AUTOINCREMENT"));
        assertFalse(bigserial.contains("PRIMARY KEY AUTOINCREMENT PRIMARY KEY"));
        assertTrue(bigserial.contains("json_type(p)='object'"));

        String interval = OnnSqlDialect.translate(
                "UPDATE jobs SET s = 'x' WHERE updated_at < now() - interval '30 minutes'", List.of()).sql();
        assertTrue(interval.contains("strftime('%Y-%m-%dT%H:%M:%fZ','now','-30 minutes')"));

        OnnSqlDialect.TranslatedSql regclass = OnnSqlDialect.translate(
                "SELECT to_regclass(?) IS NOT NULL", List.of("public.action"));
        assertTrue(regclass.sql().contains("sqlite_master"));
        assertEquals("action", regclass.params()[0]);

        String bcSave = OnnSqlDialect.translate(
                "INSERT INTO businessconfig (id, content) VALUES (?, ?) ON CONFLICT (id) DO UPDATE SET content = CASE WHEN jsonb_typeof(businessconfig.content::jsonb) = 'object' THEN (EXCLUDED.content::jsonb || jsonb_strip_nulls(jsonb_build_object('embeddingModelProperties', businessconfig.content::jsonb -> 'embeddingModelProperties')))::text ELSE EXCLUDED.content END",
                List.of("d1", "{}")).sql();
        assertTrue(bcSave.contains("json_patch(EXCLUDED.content, json(json_object("), bcSave);
        assertFalse(bcSave.contains("||"), bcSave);

        String jsonPath = OnnSqlDialect.translate(
                "CREATE UNIQUE INDEX IF NOT EXISTS idx ON trigger_run (id) WHERE definition_snapshot#>>'{definition,targetKind}' IN ('workflow')",
                List.of()).sql();
        assertTrue(jsonPath.contains("json_extract(definition_snapshot, '$.definition.targetKind')"), jsonPath);

        String nullsDistinct = OnnSqlDialect.translate(
                "CREATE TABLE t (id TEXT, UNIQUE NULLS NOT DISTINCT (id))",
                List.of()).sql();
        assertFalse(nullsDistinct.toUpperCase().contains("NULLS"), nullsDistinct);

        String xmin = OnnSqlDialect.translate(
                "SELECT o.id, o.xmin FROM governed_product_object o FOR SHARE",
                List.of()).sql();
        assertFalse(xmin.contains("xmin"), xmin);
        assertFalse(xmin.toUpperCase().contains("FOR SHARE"), xmin);

        OnnSqlDialect.TranslatedSql setConfig = OnnSqlDialect.translate(
                "SELECT set_config('statement_timeout', ?, true)",
                List.of("5000"));
        assertFalse(setConfig.noop());
        assertTrue(setConfig.returnsRows());
        assertEquals("SELECT ''", setConfig.sql());
        assertEquals(0, setConfig.params().length);

        String jsonSet = OnnSqlDialect.translate(
                "UPDATE governed_product_object o SET definition = jsonb_set(definition, '{sortOrder}', to_jsonb(CAST(? AS integer))) WHERE id = ?",
                List.of(1, "p1")).sql();
        assertTrue(jsonSet.contains("json_set(definition, '$.sortOrder', json_quote("), jsonSet);

        String agg = OnnSqlDialect.translate(
                "SELECT coalesce(jsonb_agg(jsonb_build_object('k', r.k) ORDER BY r.k), '[]'::jsonb)::text, btrim(o.name) FROM t o",
                List.of()).sql();
        assertTrue(agg.contains("json_group_array(json_object('k', r.k))"), agg);
        assertTrue(agg.contains("trim(o.name)"), agg);

        String rowTuple = OnnSqlDialect.translate(
                "SELECT ROW(w.name, w.definition) IS DISTINCT FROM ROW(v.name, v.definition) FROM workflow w",
                List.of()).sql();
        assertFalse(rowTuple.toUpperCase().contains("ROW("), rowTuple);
        assertTrue(rowTuple.contains("(w.name, w.definition) IS NOT (v.name, v.definition)"), rowTuple);
    }
}
