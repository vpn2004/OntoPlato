export type SqlParamPrimitive = null | boolean | number | bigint | string | Buffer | Uint8Array;

export type TranslatedQuery =
  | { kind: "noop" }
  | { kind: "tx"; op: "BEGIN" | "COMMIT" | "ROLLBACK" }
  | {
      kind: "lock";
      op: "xact_lock" | "try_lock" | "lock" | "unlock";
      key: string;
      resultColumn: string;
    }
  | { kind: "sql"; sql: string; params: SqlParamPrimitive[]; returnsRows: boolean };

export interface DialectOptions {
  schemaName?: string;
}

/**
 * Encodes a JS query parameter for ONN-Core's SQLite gRPC bridge.
 * Plain objects and arrays are JSON-serialized; Dates become ISO-8601 strings.
 */
export function encodeParamForOnn(value: unknown): SqlParamPrimitive {
  if (value === null || value === undefined) return null;
  if (typeof value === "boolean") return value ? 1 : 0;
  if (typeof value === "number" || typeof value === "bigint" || typeof value === "string") {
    return value;
  }
  if (Buffer.isBuffer(value) || value instanceof Uint8Array) {
    return value;
  }
  if (value instanceof Date) {
    return value.toISOString();
  }
  return JSON.stringify(value);
}

/**
 * Normalizes SQLite constraint errors to carry PostgreSQL-compatible SQLSTATE codes
 * (e.g. UNIQUE constraint failed -> error.code = "23505").
 */
export function normalizeSqlError(err: unknown): Error {
  const error = (err instanceof Error ? err : new Error(String(err))) as Error & {
    code?: string | number;
    grpcCode?: string | number;
  };
  const msg = error.message ?? "";
  let pgCode: string | undefined;
  if (/UNIQUE constraint failed/i.test(msg)) {
    pgCode = "23505";
  } else if (/FOREIGN KEY constraint failed/i.test(msg)) {
    pgCode = "23503";
  } else if (/NOT NULL constraint failed/i.test(msg)) {
    pgCode = "23502";
  } else if (/CHECK constraint failed/i.test(msg)) {
    pgCode = "23514";
  }
  if (pgCode) {
    if (error.code !== undefined && error.code !== pgCode) {
      error.grpcCode = error.code;
    }
    error.code = pgCode;
  }
  return error;
}

/**
 * Translates a PostgreSQL statement + positional params into either an ONN-Core control operation
 * (tx / lock / noop) or an equivalent SQLite 3.49+ statement + encoded params.
 */
export function translatePgSqlToSqlite(
  rawSql: string,
  rawParams: readonly unknown[] = [],
  options: DialectOptions = {},
): TranslatedQuery {
  const trimmed = rawSql.trim();
  const normalizedUpper = trimmed.replace(/;+$/, "").trim().toUpperCase();

  // 1. Transaction control statements
  if (normalizedUpper === "BEGIN" || normalizedUpper.startsWith("BEGIN ")) {
    return { kind: "tx", op: "BEGIN" };
  }
  if (normalizedUpper === "COMMIT" || normalizedUpper === "END") {
    return { kind: "tx", op: "COMMIT" };
  }
  if (normalizedUpper === "ROLLBACK") {
    return { kind: "tx", op: "ROLLBACK" };
  }

  // 2. Schema creation is a no-op because ONN-Core isolates each schema as a dedicated SQLite DB
  if (/^CREATE\s+SCHEMA\s+/i.test(trimmed)) {
    return { kind: "noop" };
  }

  // 3. Intercept PG advisory lock statements and route to ONN-Core LockService / XactLock
  const lockIntercept = detectAdvisoryLock(trimmed, rawParams);
  if (lockIntercept) {
    return lockIntercept;
  }

  // 4. Intercept PG to_regclass($1) table existence checks
  const regclassMatch = trimmed.match(
    /^SELECT\s+to_regclass\(\s*\$(\d+)\s*\)\s+IS\s+NOT\s+NULL(?:\s+AS\s+([a-zA-Z_][a-zA-Z0-9_]*))?\s*;?$/i,
  );
  if (regclassMatch) {
    const paramIndex = Number(regclassMatch[1]) - 1;
    const alias = regclassMatch[2] ?? "present";
    const rawTable = String(rawParams[paramIndex] ?? "");
    const bareTable = stripTableQuotesAndSchema(rawTable);
    return {
      kind: "sql",
      sql: `SELECT EXISTS(SELECT 1 FROM sqlite_master WHERE type IN ('table','view') AND name = ?1) AS ${alias}`,
      params: [bareTable],
      returnsRows: true,
    };
  }

  let sql = trimmed;
  const params: SqlParamPrimitive[] = rawParams.map(encodeParamForOnn);

  // 5. Strip schema qualifiers ("agent_runtime"."table" -> "table")
  if (options.schemaName) {
    const escaped = escapeRegex(options.schemaName);
    sql = sql.replace(new RegExp(`"${escaped}"\\.`, "g"), "");
    sql = sql.replace(new RegExp(`\\b${escaped}\\.`, "g"), "");
  }
  sql = sql.replace(/"public"\./g, "");

  // 6. Expand `= ANY($n[::type[]])` into SQLite `IN (?a, ?b, ...)` (or `1 = 0` when empty)
  sql = sql.replace(
    /([a-zA-Z0-9_."]+)\s*=\s*ANY\s*\(\s*\$(\d+)(?:::[a-zA-Z0-9_\[\]]+)?\s*\)/gi,
    (_full, lhs: string, idxStr: string) => {
      const idx = Number(idxStr) - 1;
      const rawVal = rawParams[idx];
      if (!Array.isArray(rawVal) || rawVal.length === 0) {
        return "1 = 0";
      }
      const placeholders: string[] = [];
      for (const item of rawVal) {
        params.push(encodeParamForOnn(item));
        placeholders.push(`?${params.length}`);
      }
      return `${lhs} IN (${placeholders.join(", ")})`;
    },
  );

  // 7. Strip PostgreSQL type casts (::jsonb, ::uuid, ::text, ::timestamptz, ::boolean, ::varchar, ::bigint, ::int, ::bytea)
  sql = sql.replace(
    /::(?:jsonb|json|uuid|text|varchar|boolean|bool|timestamptz|timestamp|bigint|integer|int|numeric|double\s+precision|bytea)(?:\[\])?/gi,
    "",
  );

  // 8. Convert remaining positional parameters $1 -> ?1
  sql = sql.replace(/\$(\d+)\b/g, "?$1");

  // 9. Strip row-level locking clauses (SQLite BEGIN IMMEDIATE serializes writes per DB)
  sql = sql.replace(/\bFOR\s+UPDATE(?:\s+OF\s+[a-zA-Z0-9_,\s]+?)?(?:\s+NOWAIT|\s+SKIP\s+LOCKED)?(?=\s*(?:;|$|\)))/gi, "");

  // 10. Translate common PG expressions & DDL types to SQLite 3.49+ equivalents
  sql = sql.replace(/\bILIKE\b/gi, "LIKE");
  sql = sql.replace(/\bIS\s+DISTINCT\s+FROM\b/gi, "IS NOT");
  sql = sql.replace(/\bIS\s+NOT\s+DISTINCT\s+FROM\b/gi, "IS");
  sql = sql.replace(/\bGREATEST\s*\(/gi, "MAX(");
  sql = sql.replace(/\bstrpos\s*\(/gi, "instr(");
  sql = sql.replace(/\bDEFAULT\s+now\(\)/gi, "DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ','now'))");
  sql = sql.replace(/\bnow\(\)/gi, "strftime('%Y-%m-%dT%H:%M:%fZ','now')");
  sql = sql.replace(/\bE'\\n'/g, "char(10)");
  sql = sql.replace(/\bGENERATED\s+ALWAYS\s+AS\s+IDENTITY\b/gi, "AUTOINCREMENT");
  sql = sql.replace(/\bBIGINT\s+AUTOINCREMENT\b/gi, "INTEGER PRIMARY KEY AUTOINCREMENT");
  sql = sql.replace(/\btimestamptz\b/gi, "TEXT");
  sql = sql.replace(/\bjsonb\b/gi, "TEXT");
  sql = sql.replace(/\buuid\b/gi, "TEXT");
  sql = sql.replace(/\bbytea\b/gi, "BLOB");

  const returnsRows =
    /^(?:SELECT|WITH|PRAGMA|EXPLAIN)\b/i.test(sql) || /\bRETURNING\b/i.test(sql);

  return { kind: "sql", sql, params, returnsRows };
}

function detectAdvisoryLock(
  trimmed: string,
  rawParams: readonly unknown[],
): TranslatedQuery | null {
  const xactMatch = trimmed.match(
    /^SELECT\s+pg_advisory_xact_lock\s*\((.+)\)\s*;?$/i,
  );
  if (xactMatch) {
    return {
      kind: "lock",
      op: "xact_lock",
      key: extractLockKey(xactMatch[1] ?? "", rawParams),
      resultColumn: "pg_advisory_xact_lock",
    };
  }

  const tryMatch = trimmed.match(
    /^SELECT\s+pg_try_advisory_lock\s*\((.+)\)(?:\s+AS\s+([a-zA-Z_][a-zA-Z0-9_]*))?\s*;?$/i,
  );
  if (tryMatch) {
    return {
      kind: "lock",
      op: "try_lock",
      key: extractLockKey(tryMatch[1] ?? "", rawParams),
      resultColumn: tryMatch[2] ?? "pg_try_advisory_lock",
    };
  }

  const acquireMatch = trimmed.match(
    /^SELECT\s+pg_advisory_lock\s*\((.+)\)\s*;?$/i,
  );
  if (acquireMatch) {
    return {
      kind: "lock",
      op: "lock",
      key: extractLockKey(acquireMatch[1] ?? "", rawParams),
      resultColumn: "pg_advisory_lock",
    };
  }

  const unlockMatch = trimmed.match(
    /^SELECT\s+pg_advisory_unlock\s*\((.+)\)(?:\s+AS\s+([a-zA-Z_][a-zA-Z0-9_]*))?\s*;?$/i,
  );
  if (unlockMatch) {
    return {
      kind: "lock",
      op: "unlock",
      key: extractLockKey(unlockMatch[1] ?? "", rawParams),
      resultColumn: unlockMatch[2] ?? "pg_advisory_unlock",
    };
  }

  return null;
}

function extractLockKey(innerExpr: string, rawParams: readonly unknown[]): string {
  const paramRef = innerExpr.match(/\$(\d+)/);
  if (paramRef) {
    const idx = Number(paramRef[1]) - 1;
    const val = rawParams[idx];
    return typeof val === "string" ? val : JSON.stringify(val);
  }
  const literal = innerExpr.match(/'([^']+)'/);
  if (literal && literal[1] !== undefined) {
    return literal[1];
  }
  return innerExpr.trim();
}

function stripTableQuotesAndSchema(raw: string): string {
  const parts = raw.split(".");
  const last = parts[parts.length - 1] ?? raw;
  return last.replace(/^"+|"+$/g, "").replace(/""/g, '"');
}

function escapeRegex(value: string): string {
  return value.replace(/[.*+?^${}()|[\]\\]/g, "\\$&");
}
