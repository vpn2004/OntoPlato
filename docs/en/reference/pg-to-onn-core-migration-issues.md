# PostgreSQL to ONN-Core (Embedded SQLite) Migration Issues & Upstream Sync Checklist

> **Purpose**: Tracks SQLite/ONN-Core compatibility fixes, static regression guards, and the upstream sync checklist for zero-PostgreSQL OntoPlato deployments. See the full Chinese issue ledger in `docs/zh/reference/pg-to-onn-core-migration-issues.md`.

## Automated Regression Guards

Run after every upstream merge or database query change:

```bash
pnpm --filter @ontomato/onn-core-adapter test
./mvnw -B -ntp -pl packages/data-engine-core -Dtest=OnnSqlDialectTest,OnnCoreSqliteDataSourceTest,ErrorTextTest,EpistemeRoutingAdapterTest,OntologyModelServiceImplTest test
./mvnw -B -ntp -pl packages/data-adapters/onn-core -am -DfailIfNoTests=false -Dtest='OnnCore*Test,!OnnCore*LiveTest' test
pnpm --filter @ontomato/workbench-server test -- src/services/app-builder/__tests__/publish-form.test.ts src/services/admin/__tests__/platform-event-consumer.test.ts
node --test scripts/legacy-deploy-names.node-test.mjs scripts/repo-layout.node-test.mjs apps/agent-runtime/build.node-test.mjs
pnpm build:skills && pnpm check:skills
```

## Upstream Sync Checklist

1. Run all static guards (`sqlite-compat-guard.test.ts`, including unguarded `knowledge_vector`/`brief_vector` DAO checks) and unit tests above.
2. Audit newly added Java/TS SQL for PostgreSQL-only constructs (`WITH ... AS (DELETE|UPDATE|INSERT)`, `FROM/SELECT/USING unnest(...)`, `LATERAL`, `jsonb_array_elements`, `jsonb_agg`, `string_agg`, `row_to_json`, `@>`, `jsonb_set`, `to_jsonb`, `to_tsvector`, `AT TIME ZONE`, `ROW(...)`, `LEAST(...)`, `ALTER TABLE ... DEFAULT now()`, and per-domain schema DDL such as `EpistemeSchema`).
3. Verify JDBC `Statement`/`PreparedStatement` proxy coverage in `OnnCoreSqliteDataSource.java` and `OnnCoreSqliteJdbcDriver.java` (`jdbc:onn-sqlite:<db>?currentSchema=<schema>` routing for `EpistemeRoutingAdapter`, `addBatch`/`executeBatch`, and typed `rs.getObject(..., Class)`).
4. Verify `AdminServiceImpl` preserves ONN-Core `sourceName` and relationship `enable` across `getPrettyJSONRule`/`setPrettyJSONRule`, `OntologyRetrievalService.modelContext()` keeps `dataSourceConstraints` injection, and `skills/{zh,en}/ontoplato-query/SKILL.md` stays aligned.
5. Rebuild all four artifacts (`data-engine` runtime jars, `pnpm --filter @ontomato/workbench build:web`, `build-sdk-entry.mjs` + `build:sdk`, and `node scripts/dev-panels.mjs .`), sync `/usr/local/lib/ontomato-{pi,codex,sandbox}` and `/app/skills` in container deployments, verify `WORKBENCH_INTERNAL_URL` points directly to `workbench`, and run full browser E2E verification across login, home, object browser, published applications, live retriever cross-object queries, and App Builder preview/publish.
