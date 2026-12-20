# PostgreSQL to ONN-Core (Embedded SQLite) Migration Issues & Upstream Sync Checklist

> **Purpose**: Tracks SQLite/ONN-Core compatibility fixes, static regression guards, and the upstream sync checklist for zero-PostgreSQL OntoPlato deployments. See the full Chinese issue ledger in `docs/zh/reference/pg-to-onn-core-migration-issues.md`.

## Automated Regression Guards

Run after every upstream merge or database query change:

```bash
pnpm --filter @ontomato/onn-core-adapter test
./mvnw -B -ntp -pl packages/data-engine-core -Dtest=OnnSqlDialectTest,OnnCoreSqliteDataSourceTest,ErrorTextTest test
pnpm --filter @ontomato/workbench-server test -- src/services/app-builder/__tests__/publish-form.test.ts
pnpm build:skills && pnpm check:skills
```

## Upstream Sync Checklist

1. Run all static guards (`sqlite-compat-guard.test.ts`) and unit tests above.
2. Audit newly added Java/TS SQL for PostgreSQL-only constructs (`WITH ... AS (DELETE|UPDATE|INSERT)`, `FROM/SELECT/USING unnest(...)`, `LATERAL`, `jsonb_array_elements`, `jsonb_agg`, `string_agg`, `row_to_json`, `@>`, `jsonb_set`, `to_jsonb`, `to_tsvector`, `AT TIME ZONE`, `ROW(...)`, `LEAST(...)`).
3. Verify JDBC `Statement`/`PreparedStatement` proxy coverage in `OnnCoreSqliteDataSource.java` (including `addBatch`/`executeBatch` and typed `rs.getObject(..., Class)`).
4. Verify `OntologyRetrievalService.modelContext()` keeps `dataSourceConstraints` injection and `skills/{zh,en}/ontoplato-query/SKILL.md` stays aligned.
5. Rebuild, deploy to the test environment, and run full E2E verification across login, home, model settings, retriever queries, and App Builder preview/publish.
