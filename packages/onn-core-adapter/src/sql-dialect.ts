import { createHash } from "node:crypto";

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

  // 2. Schema creation and PG-only ALTER / DO / EXTENSION DDL are no-ops on ONN-Core SQLite
  if (
    /^CREATE\s+SCHEMA\s+/i.test(trimmed) ||
    /^CREATE\s+EXTENSION\s+/i.test(trimmed) ||
    /^DO\s+\$\$/i.test(trimmed) ||
    /^ALTER\s+TABLE\s+[\s\S]+\b(?:DROP\s+COLUMN|DROP\s+CONSTRAINT|ADD\s+CONSTRAINT|ALTER\s+COLUMN)\b/i.test(trimmed) ||
    (rawParams.length === 0 && /\b(?:jsonb_strip_nulls|jsonb_array_elements)\s*\(/i.test(trimmed))
  ) {
    return { kind: "noop" };
  }

  // 3. Intercept PG advisory lock statements and route to ONN-Core LockService / XactLock
  const lockIntercept = detectAdvisoryLock(trimmed, rawParams);
  if (lockIntercept) {
    return lockIntercept;
  }

  // 3b. Intercept PG session/transaction config statements (e.g. SELECT set_config('statement_timeout', ...))
  if (/^SELECT\s+(?:pg_catalog\.)?set_config\s*\(/i.test(trimmed)) {
    return {
      kind: "sql",
      sql: "SELECT '' AS set_config",
      params: [],
      returnsRows: true,
    };
  }

  // 4. Intercept PG pg_attribute legacy column probes (always false on fresh SQLite DBs)
  if (/\bpg_attribute\b/i.test(trimmed)) {
    const aliasMatch = trimmed.match(/\bAS\s+([a-zA-Z_][a-zA-Z0-9_]*)\s*;?$/i);
    const alias = aliasMatch?.[1] ?? "present";
    return {
      kind: "sql",
      sql: `SELECT 0 AS ${alias}`,
      params: [],
      returnsRows: true,
    };
  }

  // 4a. Intercept PG information_schema.columns introspection -> SQLite pragma_table_info
  const infoColsMatch = trimmed.match(
    /^SELECT\s+column_name\s+FROM\s+information_schema\.columns\s+WHERE\s+table_schema\s*=\s*\$\d+\s+AND\s+table_name\s*=\s*\$(\d+)\s*;?$/i,
  );
  if (infoColsMatch) {
    const tableIdx = Number(infoColsMatch[1]) - 1;
    const bareTable = stripTableQuotesAndSchema(String(rawParams[tableIdx] ?? ""));
    return {
      kind: "sql",
      sql: "SELECT name AS column_name FROM pragma_table_info(?1)",
      params: [bareTable],
      returnsRows: true,
    };
  }

  // 4a-2. Intercept PG information_schema.tables introspection -> SQLite sqlite_master
  if (/\binformation_schema\.tables\b/i.test(trimmed)) {
    const literalName = trimmed.match(/\btable_name\s*=\s*'([^']+)'/i);
    if (literalName) {
      return {
        kind: "sql",
        sql: "SELECT name AS table_name FROM sqlite_master WHERE type='table' AND name = ?1",
        params: [literalName[1]!],
        returnsRows: true,
      };
    }
    const paramName = trimmed.match(/\btable_name\s*=\s*\$(\d+)/i);
    if (paramName) {
      const idx = Number(paramName[1]) - 1;
      return {
        kind: "sql",
        sql: "SELECT name AS table_name FROM sqlite_master WHERE type='table' AND name = ?1",
        params: [stripTableQuotesAndSchema(String(rawParams[idx] ?? ""))],
        returnsRows: true,
      };
    }
    const anyParam = trimmed.match(/\btable_name\s*=\s*ANY\s*\(\s*\$(\d+)(?:::[a-zA-Z0-9_\[\]]+)?\s*\)/i);
    if (anyParam) {
      const idx = Number(anyParam[1]) - 1;
      const arr = Array.isArray(rawParams[idx]) ? (rawParams[idx] as unknown[]) : [];
      if (arr.length === 0) {
        return { kind: "sql", sql: "SELECT name AS table_name FROM sqlite_master WHERE 1=0", params: [], returnsRows: true };
      }
      const placeholders = arr.map((_, i) => `?${i + 1}`).join(", ");
      return {
        kind: "sql",
        sql: `SELECT name AS table_name FROM sqlite_master WHERE type='table' AND name IN (${placeholders})`,
        params: arr.map((v) => stripTableQuotesAndSchema(String(v ?? ""))),
        returnsRows: true,
      };
    }
    return {
      kind: "sql",
      sql: "SELECT name AS table_name FROM sqlite_master WHERE type='table'",
      params: [],
      returnsRows: true,
    };
  }

  // 4b. Intercept PG to_regclass($1 | 'schema.table') table existence checks (both bare and `IS NOT NULL`)
  const regclassMatch = trimmed.match(
    /^SELECT\s+to_regclass\(\s*(?:\$(\d+)|'([^']+)')\s*\)(\s+IS\s+NOT\s+NULL)?(?:\s+AS\s+([a-zA-Z_][a-zA-Z0-9_]*))?\s*;?$/i,
  );
  if (regclassMatch) {
    const rawTable =
      regclassMatch[1] !== undefined
        ? String(rawParams[Number(regclassMatch[1]) - 1] ?? "")
        : String(regclassMatch[2] ?? "");
    const isNotNull = Boolean(regclassMatch[3]);
    const alias = regclassMatch[4] ?? (isNotNull ? "present" : "to_regclass");
    const bareTable = stripTableQuotesAndSchema(rawTable);
    return {
      kind: "sql",
      sql: isNotNull
        ? `SELECT EXISTS(SELECT 1 FROM sqlite_master WHERE type IN ('table','view') AND name = ?1) AS "${alias}"`
        : `SELECT (SELECT name FROM sqlite_master WHERE type IN ('table','view') AND name = ?1 LIMIT 1) AS "${alias}"`,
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
  // 5b. Rewrite PostgreSQL C/POSIX collation and starts_with() to SQLite equivalents
  sql = sql.replace(/\bCOLLATE\s+(?:"C"|'C'|C|"POSIX"|'POSIX'|POSIX)(?=\s|$|,|\))/gi, "COLLATE BINARY");
  sql = sql.replace(
    /\bstarts_with\s*\(\s*([^,()]+?)\s*,\s*([^,()]+?)\s*\)/gi,
    "(substr($1, 1, length($2)) = $2)",
  );

  // 6. Expand `= ANY($n[::type[]])` into SQLite `IN (?a, ?b, ...)` (or `1 = 0` when empty).
  // Supports both plain identifiers (`s.id`) and JSON path chains (`a.intent->'channel'->'session'`).
  sql = sql.replace(
    /([a-zA-Z0-9_."]+(?:\s*->>?\s*'[^']+')*)\s*=\s*ANY\s*\(\s*\$(\d+)(?:::[a-zA-Z0-9_\[\]]+)?\s*\)/gi,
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

  // 6b. Expand PG JSONB `col ?| $n` (any key in text[] exists) into SQLite `json_type` OR clauses
  sql = sql.replace(
    /([a-zA-Z0-9_."]+)\s*\?\|\s*\$(\d+)(?:::[a-zA-Z0-9_\[\]]+)?/gi,
    (_full, lhs: string, idxStr: string) => {
      const idx = Number(idxStr) - 1;
      const rawVal = rawParams[idx];
      if (!Array.isArray(rawVal) || rawVal.length === 0) {
        return "1 = 0";
      }
      const checks = rawVal.map((key) => `json_type(${lhs}, '$.${String(key).replace(/'/g, "''")}') IS NOT NULL`);
      return `(${checks.join(" OR ")})`;
    },
  );

  // 6c. Expand PG `SELECT <cols> FROM unnest($1, $2, ...) AS alias(<cols>)` into SQLite `VALUES (...), (...)`
  const unnestMatch = sql.match(
    /\bSELECT\s+[^;]+?\s+FROM\s+unnest\s*\(([^)]+)\)\s+AS\s+[a-zA-Z_][a-zA-Z0-9_]*\s*\([^)]+\)/i,
  );
  if (unnestMatch) {
    const argRefs = [...unnestMatch[1]!.matchAll(/\$(\d+)/g)].map((m) => Number(m[1]) - 1);
    const arrays = argRefs.map((idx) => (Array.isArray(rawParams[idx]) ? (rawParams[idx] as unknown[]) : []));
    const rowCount = arrays[0]?.length ?? 0;
    if (rowCount === 0) {
      return { kind: "noop" };
    }
    const tupleExprs: string[] = [];
    for (let r = 0; r < rowCount; r++) {
      const colPlaceholders: string[] = [];
      for (let c = 0; c < arrays.length; c++) {
        params.push(encodeParamForOnn(arrays[c]![r]));
        colPlaceholders.push(`?${params.length}`);
      }
      tupleExprs.push(`(${colPlaceholders.join(", ")})`);
    }
    sql = sql.replace(unnestMatch[0], `VALUES ${tupleExprs.join(", ")}`);
  }

  // 7a0. Rewrite PG JSONB merge `col || $n::jsonb` -> SQLite `json_patch(col, $n)` before stripping `::jsonb`
  sql = sql.replace(
    /([a-zA-Z0-9_."]+)\s*\|\|\s*(\$\d+)::jsonb\b/gi,
    "json_patch($1, $2)",
  );

  // 7a. Preserve explicit column-to-text casts in SELECT projections (e.g. `SELECT last_sequence::text AS sequence`)
  // so SQLite integer columns return string values matching PostgreSQL wire semantics.
  sql = sql.replace(
    /\b([a-zA-Z_][a-zA-Z0-9_.]*)::text(?=\s+(?:AS|FROM)\b|\s*,)/gi,
    "CAST($1 AS TEXT)",
  );

  // 7. Strip PostgreSQL type casts (::jsonb, ::uuid, ::text, ::timestamptz, ::boolean, ::varchar, ::bigint, ::int, ::bytea)
  sql = sql.replace(
    /::(?:jsonb|json|uuid|text|varchar|boolean|bool|timestamptz|timestamp|bigint|integer|int|numeric|double\s+precision|bytea)(?:\[\])?/gi,
    "",
  );

  // 8. Convert remaining positional parameters $1 -> ?1
  sql = sql.replace(/\$(\d+)\b/g, "?$1");

  // 9. Strip row-level locking clauses (SQLite BEGIN IMMEDIATE serializes writes per DB)
  sql = sql.replace(/\bFOR\s+(?:UPDATE|SHARE)(?:\s+OF\s+[a-zA-Z0-9_,\s]+?)?(?:\s+NOWAIT|\s+SKIP\s+LOCKED)?(?=\s*(?:;|$|\)))/gi, "");

  // 10. Translate common PG expressions & DDL types to SQLite 3.49+ equivalents
  // Rewrite PG `to_char(expr AT TIME ZONE 'UTC', 'YYYY-MM-DD')` -> SQLite `strftime('%Y-%m-%d', expr)`
  sql = sql.replace(
    /\bto_char\s*\(\s*([^,()]+?)\s+AT\s+TIME\s+ZONE\s+'[^']+'\s*,\s*'YYYY-MM-DD'\s*\)/gi,
    "strftime('%Y-%m-%d', $1)",
  );
  // Rewrite PG `to_char(expr AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.US"Z"')` -> expr (SQLite already stores ISO-8601 UTC)
  sql = sql.replace(
    /\bto_char\s*\(\s*([^,()]+?)\s+AT\s+TIME\s+ZONE\s+'[^']+'\s*,\s*'[^']+'\s*\)/gi,
    "$1",
  );
  sql = sql.replace(/\bILIKE\b/gi, "LIKE");
  sql = sql.replace(/\bxmin\b/gi, "1");
  sql = sql.replace(
    /\bARRAY\s*\(\s*SELECT\s+(DISTINCT\s+)?([a-zA-Z0-9_."]+)\s+FROM\b/gi,
    "(SELECT COALESCE(json_group_array($1$2), '[]') FROM",
  );
  sql = sql.replace(/\bchar_length\s*\(/gi, "length(");
  sql = sql.replace(/\bjsonb_typeof\s*\(/gi, "json_type(");
  sql = sql.replace(/\bjsonb_each\s*\(/gi, "json_each(");
  sql = sql.replace(/\bjsonb_array_length\s*\(/gi, "json_array_length(");
  sql = sql.replace(/\bjsonb_build_object\s*\(/gi, "json_object(");
  sql = sql.replace(/\bjsonb_build_array\s*\(/gi, "json_array(");
  // Rewrite PG `col || json_object(...)` into SQLite `json_patch(col, json_object(...))` with balanced parens
  sql = rewriteJsonObjectPatch(sql);
  // Rewrite PG `COALESCE(array_agg(expr [ORDER BY ...]) FILTER (WHERE ...), '{}')` -> SQLite `COALESCE(json_group_array(expr) FILTER (WHERE ...), '[]')`
  sql = sql.replace(
    /\bCOALESCE\s*\(\s*array_agg\s*\(\s*([^)]+?)(?:\s+ORDER\s+BY\s+[^)]+)?\s*\)\s*(FILTER\s*\([^)]+\))?\s*,\s*'\{\}'\s*\)/gi,
    (_m, expr: string, filterClause: string | undefined) =>
      `COALESCE(json_group_array(${expr.trim()})${filterClause ? " " + filterClause : ""}, '[]')`,
  );
  // Rewrite PG `jsonb_set(target, '{a,b}', val)` (including nested calls) -> SQLite `json_set(target, '$.a.b', json(val))`
  sql = sql.replace(/\bjsonb_set\s*\(/gi, "json_set(");
  sql = sql.replace(
    /,\s*'\{([^}]+)\}'\s*,\s*(\?\d+)\s*\)/g,
    (_m, path: string, param: string) =>
      `, '$.${path.replace(/\s*,\s*/g, ".").trim()}', json(${param}))`,
  );
  sql = sql.replace(
    /,\s*'\{([^}]+)\}'\s*,\s*'([^']*)'\s*\)/g,
    (_m, path: string, lit: string) =>
      `, '$.${path.replace(/\s*,\s*/g, ".").trim()}', json('${lit}'))`,
  );
  sql = sql.replace(
    /,\s*'\{([^}]+)\}'\s*,/g,
    (_m, path: string) => `, '$.${path.replace(/\s*,\s*/g, ".").trim()}',`,
  );
  // In SQLite, `->>` on a JSON boolean returns 0/1 rather than 'false'/'true'
  sql = sql.replace(/(->>\s*'[^']+')\s*=\s*'false'/gi, "$1 IN (0, 'false')");
  sql = sql.replace(/(->>\s*'[^']+')\s*=\s*'true'/gi, "$1 IN (1, 'true')");
  sql = sql.replace(
    /\bstarts_with\s*\(\s*([^,()]+)\s*,\s*([^()]+)\s*\)/gi,
    "(substr($1, 1, length($2)) = $2)",
  );
  sql = sql.replace(/\bIS\s+DISTINCT\s+FROM\b/gi, "IS NOT");
  sql = sql.replace(/\bIS\s+NOT\s+DISTINCT\s+FROM\b/gi, "IS");
  sql = sql.replace(/\bGREATEST\s*\(/gi, "MAX(");
  sql = sql.replace(/\bLEAST\s*\(/gi, "MIN(");
  sql = sql.replace(/\bstrpos\s*\(/gi, "instr(");
  sql = sql.replace(/\bDEFAULT\s+now\(\)/gi, "DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ','now'))");
  sql = sql.replace(/\bEXTRACT\s*\(\s*EPOCH\s+FROM\s+NOW\s*\(\s*\)\s*\)/gi, "unixepoch('now')");
  sql = sql.replace(
    /\bnow\s*\(\s*\)\s*([+-])\s*make_interval\s*\(\s*(secs?|seconds?|mins?|minutes?|hours?|days?)\s*=>\s*(\?\d+|\d+)\s*\)/gi,
    (_m, sign: string, unitRaw: string, amount: string) => {
      const u = unitRaw.toLowerCase();
      const unit = u.startsWith("sec")
        ? "seconds"
        : u.startsWith("min")
          ? "minutes"
          : u.startsWith("hour")
            ? "hours"
            : "days";
      return `strftime('%Y-%m-%dT%H:%M:%fZ','now','${sign}' || ${amount} || ' ${unit}')`;
    },
  );
  sql = sql.replace(
    /\bnow\s*\(\s*\)\s*([+-])\s*\(\s*(\?\d+|\d+)\s*\*\s*interval\s*'1\s+(second|minute|hour|day)s?'\s*\)/gi,
    (_m, sign: string, amount: string, unit: string) =>
      `strftime('%Y-%m-%dT%H:%M:%fZ','now','${sign}' || ${amount} || ' ${unit.toLowerCase()}s')`,
  );
  sql = sql.replace(/\bnow\(\)/gi, "strftime('%Y-%m-%dT%H:%M:%fZ','now')");
  sql = sql.replace(/([a-zA-Z0-9_.]+)\s+\?\s+'([^']+)'/g, "json_type($1, '$.$2') IS NOT NULL");
  sql = sql.replace(/~\s*'\^\[0-9\]\+\$'/g, "GLOB '[0-9]*'");
  sql = sql.replace(/\s+~\s+'[^']+'/g, " IS NOT NULL");
  sql = sql.replace(/\bFROM\s+([a-zA-Z0-9_"]+)\s+ON\s+CONFLICT\b/gi, "FROM $1 WHERE 1=1 ON CONFLICT");
  sql = sql.replace(/\bE'\\n'/g, "char(10)");
  sql = sql.replace(/\b(?:BIG)?SERIAL\s+PRIMARY\s+KEY\b/gi, "INTEGER PRIMARY KEY AUTOINCREMENT");
  sql = sql.replace(/\bBIGSERIAL\b/gi, "INTEGER");
  sql = sql.replace(/\bGENERATED\s+ALWAYS\s+AS\s+IDENTITY\b/gi, "AUTOINCREMENT");
  sql = sql.replace(/\bBIGINT\s+AUTOINCREMENT\b/gi, "INTEGER PRIMARY KEY AUTOINCREMENT");
  sql = sql.replace(/\bADD\s+COLUMN\s+IF\s+NOT\s+EXISTS\b/gi, "ADD COLUMN");
  sql = sql.replace(/\bUSING\s+(?:gin|btree|gist|hash|brin|spgist)\b/gi, "");
  sql = sql.replace(/\bjsonb_path_ops\b/gi, "");
  sql = sql.replace(
    /^UPDATE\s+([a-zA-Z0-9_"]+)\s+(?!SET\b|AS\b)([a-zA-Z_][a-zA-Z0-9_]*)\s+SET\b/i,
    "UPDATE $1 AS $2 SET",
  );
  // Rewrite PG `DELETE FROM tbl a USING src b WHERE a.id = b.id AND ...` into SQLite `DELETE FROM tbl WHERE id IN (SELECT id FROM src AS b WHERE ...)`
  sql = sql.replace(
    /\bDELETE\s+FROM\s+([a-zA-Z0-9_"]+)\s+([a-zA-Z_][a-zA-Z0-9_]*)\s+USING\s+([a-zA-Z0-9_"]+)\s+([a-zA-Z_][a-zA-Z0-9_]*)\s+WHERE\s+\2\.([a-zA-Z0-9_]+)\s*=\s*\4\.([a-zA-Z0-9_]+)\s+AND\s+([\s\S]+?)(?=;?$)/i,
    "DELETE FROM $1 WHERE $5 IN (SELECT $6 FROM $3 AS $4 WHERE $7)",
  );
  sql = sql.replace(/\btimestamptz\b/gi, "TEXT");
  sql = sql.replace(/\bjsonb\b/gi, "TEXT");
  sql = sql.replace(/\buuid\b/gi, "TEXT");
  sql = sql.replace(/\bbytea\b/gi, "BLOB");

  const returnsRows =
    /^(?:SELECT|WITH|PRAGMA|EXPLAIN)\b/i.test(sql) || /\bRETURNING\b/i.test(sql);

  return { kind: "sql", sql, params, returnsRows };
}

function rewriteJsonObjectPatch(sql: string): string {
  const marker = /([a-zA-Z0-9_."]+)\s*\|\|\s*json_object\s*\(/gi;
  let out = "";
  let last = 0;
  let m: RegExpExecArray | null;
  while ((m = marker.exec(sql)) !== null) {
    const col = m[1]!;
    const openIdx = marker.lastIndex - 1;
    let depth = 1;
    let inSingle = false;
    let i = openIdx + 1;
    for (; i < sql.length && depth > 0; i++) {
      const ch = sql[i]!;
      if (ch === "'") inSingle = !inSingle;
      else if (!inSingle) {
        if (ch === "(") depth++;
        else if (ch === ")") depth--;
      }
    }
    if (depth !== 0) break;
    const jsonObjExpr = sql.slice(m.index + m[0].length - "json_object(".length, i);
    out += sql.slice(last, m.index) + `json_patch(${col}, ${jsonObjExpr})`;
    last = i;
    marker.lastIndex = i;
  }
  return out + sql.slice(last);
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
    /^SELECT\s+pg_try_advisory_(?:xact_)?lock\s*\((.+)\)(?:\s+AS\s+([a-zA-Z_][a-zA-Z0-9_]*))?\s*;?$/i,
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

function sanitizeLockKey(raw: string): string {
  const trimmed = raw.trim();
  if (/^[A-Za-z0-9._:/-]+$/.test(trimmed) && trimmed.length <= 128) {
    return trimmed;
  }
  return `k_${createHash("sha256").update(trimmed).digest("hex").slice(0, 32)}`;
}

function extractLockKey(innerExpr: string, rawParams: readonly unknown[]): string {
  const paramRef = innerExpr.match(/\$(\d+)/);
  if (paramRef) {
    const idx = Number(paramRef[1]) - 1;
    const val = rawParams[idx];
    return sanitizeLockKey(typeof val === "string" ? val : JSON.stringify(val));
  }
  const literal = innerExpr.match(/'([^']+)'/);
  if (literal && literal[1] !== undefined) {
    return sanitizeLockKey(literal[1]);
  }
  return sanitizeLockKey(innerExpr.trim());
}

function stripTableQuotesAndSchema(raw: string): string {
  const parts = raw.split(".");
  const last = parts[parts.length - 1] ?? raw;
  return last.replace(/^"+|"+$/g, "").replace(/""/g, '"');
}

function escapeRegex(value: string): string {
  return value.replace(/[.*+?^${}()|[\]\\]/g, "\\$&");
}
