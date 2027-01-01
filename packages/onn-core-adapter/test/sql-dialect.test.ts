import { describe, expect, it } from "vitest";
import { resolveOnnRelationalConfig } from "../src/config.js";
import {
  encodeParamForOnn,
  normalizeSqlError,
  translatePgSqlToSqlite,
} from "../src/sql-dialect.js";

describe("resolveOnnRelationalConfig", () => {
  it("defaults to onn-core and validates target fail-closed", () => {
    const cfg = resolveOnnRelationalConfig({ env: {}, defaultDbName: "agent_runtime" });
    expect(cfg.backend).toBe("onn-core");
    expect(cfg.target).toBe("127.0.0.1:19090");
    expect(cfg.dbName).toBe("agent_runtime");

    expect(() =>
      resolveOnnRelationalConfig({
        env: { ONTOMATO_RELATIONAL_BACKEND: "mysql" },
        defaultDbName: "agent_runtime",
      }),
    ).toThrow(/Unsupported relational backend/);

    expect(() =>
      resolveOnnRelationalConfig({
        env: { ONN_CORE_GRPC_TARGET: "user:pass@127.0.0.1:19090" },
        defaultDbName: "agent_runtime",
      }),
    ).toThrow(/Invalid ONN_CORE_GRPC_TARGET/);
  });

  it("supports per-service backend override over global env", () => {
    const cfg = resolveOnnRelationalConfig({
      env: {
        ONTOMATO_RELATIONAL_BACKEND: "onn-core",
        WORKBENCH_STORAGE_BACKEND: "postgres",
      },
      serviceBackendEnvKey: "WORKBENCH_STORAGE_BACKEND",
      defaultDbName: "workbench",
    });
    expect(cfg.backend).toBe("postgres");
  });
});

describe("translatePgSqlToSqlite", () => {
  it("intercepts transaction control and CREATE SCHEMA", () => {
    expect(translatePgSqlToSqlite("BEGIN")).toEqual({ kind: "tx", op: "BEGIN" });
    expect(translatePgSqlToSqlite("COMMIT;")).toEqual({ kind: "tx", op: "COMMIT" });
    expect(translatePgSqlToSqlite("ROLLBACK")).toEqual({ kind: "tx", op: "ROLLBACK" });
    expect(translatePgSqlToSqlite('CREATE SCHEMA IF NOT EXISTS "agent_runtime"')).toEqual({
      kind: "noop",
    });
  });

  it("intercepts PG advisory lock queries for ONN-Core LockService routing", () => {
    expect(
      translatePgSqlToSqlite("SELECT pg_advisory_xact_lock(hashtext($1))", [
        "agent_runtime:migrations",
      ]),
    ).toEqual({
      kind: "lock",
      op: "xact_lock",
      key: "agent_runtime:migrations",
      resultColumn: "pg_advisory_xact_lock",
    });

    expect(
      translatePgSqlToSqlite("SELECT pg_try_advisory_lock(hashtext($1)) AS acquired", [
        "agent_runtime:runtime-owner",
      ]),
    ).toEqual({
      kind: "lock",
      op: "try_lock",
      key: "agent_runtime:runtime-owner",
      resultColumn: "acquired",
    });

    expect(
      translatePgSqlToSqlite("SELECT pg_advisory_xact_lock(hashtext('workbench-builtin-products'))"),
    ).toEqual({
      kind: "lock",
      op: "xact_lock",
      key: "workbench-builtin-products",
      resultColumn: "pg_advisory_xact_lock",
    });
  });

  it("rewrites schema prefix, casts, positional params, ANY(array), FOR UPDATE, and to_regclass", () => {
    const anyTranslated = translatePgSqlToSqlite(
      'SELECT id FROM "agent_runtime"."sessions" WHERE host_id = $1 AND id = ANY($2::uuid[]) FOR UPDATE',
      ["workbench", ["u1", "u2"]],
      { schemaName: "agent_runtime" },
    );
    expect(anyTranslated.kind).toBe("sql");
    if (anyTranslated.kind === "sql") {
      expect(anyTranslated.sql).not.toContain('"agent_runtime".');
      expect(anyTranslated.sql).not.toContain("FOR UPDATE");
      expect(anyTranslated.sql).toContain("host_id = ?1");
      expect(anyTranslated.sql).toContain("id IN (?3, ?4)");
      expect(anyTranslated.params[0]).toBe("workbench");
      expect(anyTranslated.params[2]).toBe("u1");
      expect(anyTranslated.params[3]).toBe("u2");
      expect(anyTranslated.returnsRows).toBe(true);
    }

    const emptyAny = translatePgSqlToSqlite(
      "SELECT id FROM sessions WHERE id = ANY($1::uuid[])",
      [[]],
    );
    expect(emptyAny.kind).toBe("sql");
    if (emptyAny.kind === "sql") {
      expect(emptyAny.sql).toContain("1 = 0");
    }

    const jsonPathAny = translatePgSqlToSqlite(
      "SELECT a.host_id FROM admissions a WHERE a.domain_id=$1 AND a.intent->'channel'->'requestedBy'->'session'=ANY($2::jsonb[])",
      ["681613288650000", ['{"providerId":"workbench","sessionId":"s1"}']],
    );
    expect(jsonPathAny.kind).toBe("sql");
    if (jsonPathAny.kind === "sql") {
      expect(jsonPathAny.sql).not.toContain("ANY(");
      expect(jsonPathAny.sql).toContain("a.intent->'channel'->'requestedBy'->'session' IN (?3)");
      expect(jsonPathAny.params[2]).toBe('{"providerId":"workbench","sessionId":"s1"}');
    }

    const nestedJsonbSet = translatePgSqlToSqlite(
      `UPDATE admissions SET fingerprint=$1,intent=jsonb_set(jsonb_set(intent,'{status}','"running"'),'{channel}',$2::jsonb) WHERE key=$3`,
      ["fp", '{"a":1}', "k1"],
    );
    expect(nestedJsonbSet.kind).toBe("sql");
    if (nestedJsonbSet.kind === "sql") {
      expect(nestedJsonbSet.sql).not.toContain("{status}");
      expect(nestedJsonbSet.sql).not.toContain("{channel}");
      expect(nestedJsonbSet.sql).toContain("json_set(json_set(intent, '$.status', json('\"running\"')), '$.channel', json(?2))");
    }

    const jsonbEach = translatePgSqlToSqlite(
      `SELECT DISTINCT o.value->>'sha256' AS sha256 FROM code_executions c, jsonb_each(c.outputs) o WHERE c.domain_id=$1`,
      ["681613288650000"],
    );
    expect(jsonbEach.kind).toBe("sql");
    if (jsonbEach.kind === "sql") {
      expect(jsonbEach.sql).not.toContain("jsonb_each");
      expect(jsonbEach.sql).toContain("json_each(c.outputs)");
    }

    const regclass = translatePgSqlToSqlite("SELECT to_regclass($1) IS NOT NULL AS present", [
      '"public"."scheduled_tasks"',
    ]);
    expect(regclass.kind).toBe("sql");
    if (regclass.kind === "sql") {
      expect(regclass.sql).toContain("sqlite_master");
      expect(regclass.params).toEqual(["scheduled_tasks"]);
    }

    const bareRegclass = translatePgSqlToSqlite("SELECT to_regclass($1) AS exists", [
      '"public"."owner_apps"',
    ]);
    expect(bareRegclass.kind).toBe("sql");
    if (bareRegclass.kind === "sql") {
      expect(bareRegclass.sql).toContain('AS "exists"');
      expect(bareRegclass.sql).toContain("SELECT name FROM sqlite_master");
      expect(bareRegclass.params).toEqual(["owner_apps"]);
    }

    const literalRegclass = translatePgSqlToSqlite(
      "SELECT to_regclass('agent_runtime.model_settings') IS NOT NULL AS present",
    );
    expect(literalRegclass.kind).toBe("sql");
    if (literalRegclass.kind === "sql") {
      expect(literalRegclass.sql).toContain('AS "present"');
      expect(literalRegclass.params).toEqual(["model_settings"]);
    }

    const infoTables = translatePgSqlToSqlite(
      "SELECT table_name FROM information_schema.tables WHERE table_schema = $1 AND table_name = ANY($2::text[])",
      ["public", ["assistant_agents", "product_panels"]],
    );
    expect(infoTables.kind).toBe("sql");
    if (infoTables.kind === "sql") {
      expect(infoTables.sql).toContain("sqlite_master");
      expect(infoTables.params).toEqual(["assistant_agents", "product_panels"]);
    }

    const forShare = translatePgSqlToSqlite(
      "SELECT id FROM workspaces WHERE id = $1 FOR SHARE",
      ["ws-1"],
    );
    expect(forShare.kind).toBe("sql");
    if (forShare.kind === "sql") {
      expect(forShare.sql).not.toContain("FOR SHARE");
    }

    expect(
      translatePgSqlToSqlite("SELECT set_config('statement_timeout', $1, true)", ["5000"]),
    ).toEqual({
      kind: "sql",
      sql: "SELECT '' AS set_config",
      params: [],
      returnsRows: true,
    });

    const intentClaim = translatePgSqlToSqlite(
      `UPDATE panel_operation_intents SET intent=jsonb_set(intent,'{outcome}',$4::jsonb) WHERE id=$1 AND intent->>'dispatched'='false'`,
      ["id-1", "a", "b", '{"kind":"success"}'],
    );
    expect(intentClaim.kind).toBe("sql");
    if (intentClaim.kind === "sql") {
      expect(intentClaim.sql).toContain("json_set(intent, '$.outcome', json(?4))");
      expect(intentClaim.sql).toContain("intent->>'dispatched' IN (0, 'false')");
    }

    const codeStop = translatePgSqlToSqlite(
      `UPDATE code_executions SET execution = execution || jsonb_build_object('status','stopped','finishedAt',now()::text,'errorMessage','cancelled') WHERE execution->>'status'='running'`,
      [],
    );
    expect(codeStop.kind).toBe("sql");
    if (codeStop.kind === "sql") {
      expect(codeStop.sql).toContain("json_patch(execution, json_object('status','stopped','finishedAt',strftime('%Y-%m-%dT%H:%M:%fZ','now'),'errorMessage','cancelled'))");
    }

    const arrayAgg = translatePgSqlToSqlite(
      `SELECT COALESCE(array_agg(m.id ORDER BY m.seq) FILTER (WHERE m.id IS NOT NULL), '{}') AS input_ids FROM messages m`,
      [],
    );
    expect(arrayAgg.kind).toBe("sql");
    if (arrayAgg.kind === "sql") {
      expect(arrayAgg.sql).toContain("COALESCE(json_group_array(m.id) FILTER (WHERE m.id IS NOT NULL), '[]')");
    }

    const tz = translatePgSqlToSqlite(
      `SELECT to_char(s.updated_at AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.US"Z"') AS "cursorUpdatedAt" FROM assistant_sessions s`,
      [],
    );
    expect(tz.kind).toBe("sql");
    if (tz.kind === "sql") {
      expect(tz.sql).toContain('s.updated_at AS "cursorUpdatedAt"');
      expect(tz.sql).not.toContain("AT TIME ZONE");
    }
  });

  it("encodes objects/Dates and maps SQLite UNIQUE constraint error to PG code 23505", () => {
    expect(encodeParamForOnn({ a: 1 })).toBe('{"a":1}');
    expect(encodeParamForOnn(new Date("2026-01-01T00:00:00.000Z"))).toBe("2026-01-01T00:00:00.000Z");
    expect(encodeParamForOnn(true)).toBe(1);

    const err = normalizeSqlError(new Error("UNIQUE constraint failed: mcp_services.name")) as Error & {
      code?: string;
    };
    expect(err.code).toBe("23505");
  });

  it("translates unnest, jsonb ?|, information_schema.columns, xmin, and DELETE USING", () => {
    const unnest = translatePgSqlToSqlite(
      'INSERT INTO "builtin_product_panels" AS current (id,definition) SELECT id,definition::jsonb FROM unnest($1::text[],$2::text[]) AS release(id,definition) ON CONFLICT (id) DO NOTHING',
      [["p1", "p2"], ['{"a":1}', '{"b":2}']],
    );
    expect(unnest.kind).toBe("sql");
    if (unnest.kind === "sql") {
      expect(unnest.sql).toContain("VALUES (?3, ?4), (?5, ?6)");
      expect(unnest.params[2]).toBe("p1");
      expect(unnest.params[5]).toBe('{"b":2}');
    }

    const existsAny = translatePgSqlToSqlite(
      "SELECT id FROM chat_render_snapshots s WHERE s.snapshot ?| $1",
      [["k1", "k2"]],
    );
    expect(existsAny.kind).toBe("sql");
    if (existsAny.kind === "sql") {
      expect(existsAny.sql).toContain("json_type(s.snapshot, '$.k1') IS NOT NULL OR json_type(s.snapshot, '$.k2') IS NOT NULL");
    }

    const cols = translatePgSqlToSqlite(
      "SELECT column_name FROM information_schema.columns WHERE table_schema = $1 AND table_name = $2",
      ["public", "analysis_tasks"],
    );
    expect(cols).toEqual({
      kind: "sql",
      sql: "SELECT name AS column_name FROM pragma_table_info(?1)",
      params: ["analysis_tasks"],
      returnsRows: true,
    });

    const xmin = translatePgSqlToSqlite('SELECT id, xmin AS "storageVersion" FROM builtin_product_panels');
    expect(xmin.kind).toBe("sql");
    if (xmin.kind === "sql") {
      expect(xmin.sql).toContain('1 AS "storageVersion"');
    }

    const colTextCast = translatePgSqlToSqlite(
      'SELECT last_sequence::text AS sequence FROM "public"."platform_event_cursor" WHERE consumer_key=$1',
      ["platform-events/workbench"],
      { schemaName: "public" },
    );
    expect(colTextCast.kind).toBe("sql");
    if (colTextCast.kind === "sql") {
      expect(colTextCast.sql).toContain("CAST(last_sequence AS TEXT) AS sequence");
    }

    const uploadExpiry = translatePgSqlToSqlite(
      `INSERT INTO panel_operation_uploads (domain_id,id,owner_id,operation,name,mime,size,bytes,expires_at)
       VALUES($1,$2,$3,$4,$5,$6,$7,NULL,now() + make_interval(mins => $8))`,
      ["d1", "u1", "o1", { op: "upload" }, "a.csv", "text/csv", 12, 30],
    );
    expect(uploadExpiry.kind).toBe("sql");
    if (uploadExpiry.kind === "sql") {
      expect(uploadExpiry.sql).toContain("strftime('%Y-%m-%dT%H:%M:%fZ','now','+' || ?8 || ' minutes')");
      expect(uploadExpiry.sql).not.toContain("=>");
    }

    const tokenExpiry = translatePgSqlToSqlite(
      "INSERT INTO app_file_tokens (id, expires_at) VALUES($1, now()+make_interval(secs=>$2))",
      ["t1", 60],
    );
    expect(tokenExpiry.kind).toBe("sql");
    if (tokenExpiry.kind === "sql") {
      expect(tokenExpiry.sql).toContain("strftime('%Y-%m-%dT%H:%M:%fZ','now','+' || ?2 || ' seconds')");
    }

    const jsonbMerge = translatePgSqlToSqlite(
      "UPDATE model_calls SET record = record || $2::jsonb WHERE id = $1",
      ["c1", { status: "completed" }],
    );
    expect(jsonbMerge.kind).toBe("sql");
    if (jsonbMerge.kind === "sql") {
      expect(jsonbMerge.sql).toContain("SET record = json_patch(record, ?2)");
    }

    const dailyBucket = translatePgSqlToSqlite(
      "SELECT to_char(started_at AT TIME ZONE 'UTC','YYYY-MM-DD') AS date, count(*)::int AS calls FROM model_calls GROUP BY 1",
    );
    expect(dailyBucket.kind).toBe("sql");
    if (dailyBucket.kind === "sql") {
      expect(dailyBucket.sql).toContain("strftime('%Y-%m-%d', started_at) AS date");
    }

    const egressRetention = translatePgSqlToSqlite(
      "DELETE FROM egress_records WHERE created_at < now() - ($1::int * interval '1 day')",
      [30],
    );
    expect(egressRetention.kind).toBe("sql");
    if (egressRetention.kind === "sql") {
      expect(egressRetention.sql).toContain("strftime('%Y-%m-%dT%H:%M:%fZ','now','-' || ?1 || ' days')");
    }

    const tryXactLock = translatePgSqlToSqlite(
      "SELECT pg_try_advisory_xact_lock(hashtext($1)) AS owned",
      ["egress:retention"],
    );
    expect(tryXactLock).toEqual({
      kind: "lock",
      op: "try_lock",
      key: "egress:retention",
      resultColumn: "owned",
    });
  });
});
