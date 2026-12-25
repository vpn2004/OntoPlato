import { EventEmitter } from "node:events";
import { randomUUID } from "node:crypto";
import { OnnClient } from "./onn-client/index.js";
import type { OnnRelationalConfig } from "./config.js";
import {
  normalizeSqlError,
  translatePgSqlToSqlite,
  type SqlParamPrimitive,
} from "./sql-dialect.js";

export interface QueryResultLike<T = Record<string, unknown>> {
  rows: T[];
  rowCount: number;
}

export interface LockLeaseLike {
  namespace: string;
  key: string;
  owner: string;
  fencingToken: string;
  expiresUnixMs: number;
}

export interface OnnTxClientLike {
  readonly txId: string;
  exec(sql: string, params?: SqlParamPrimitive[]): Promise<{ rowsAffected: number; lastInsertRowId: number }>;
  query<T extends Record<string, unknown> = Record<string, unknown>>(
    sql: string,
    params?: SqlParamPrimitive[],
  ): Promise<T[]>;
  acquireXactLock(key: string, opts?: { namespace?: string; waitTimeoutMs?: number }): Promise<LockLeaseLike>;
}

export interface OnnSqlClientLike {
  createDatabaseIfNotExists(description?: string): Promise<unknown>;
  exec(sql: string, params?: SqlParamPrimitive[]): Promise<{ rowsAffected: number; lastInsertRowId: number }>;
  query<T extends Record<string, unknown> = Record<string, unknown>>(
    sql: string,
    params?: SqlParamPrimitive[],
  ): Promise<T[]>;
  withTransaction<T>(
    options: { mode?: "READ_WRITE" | "READ_ONLY"; idleTimeoutMs?: number; maxLifetimeMs?: number; autoCreate?: boolean },
    fn: (tx: OnnTxClientLike) => Promise<T>,
  ): Promise<T>;
  createReadOnlyToken?(opts: {
    allowedViews?: string[];
    allowedTablePrefixes?: string[];
    allowSchemaInspect?: boolean;
    expiresUnixMs?: number;
    description?: string;
  }): Promise<{ token: string; grantId: string }>;
}

export interface OnnLockClientLike {
  tryAcquire(
    key: string,
    owner: string,
    ttlMs?: number,
  ): Promise<{ acquired: boolean; lease?: LockLeaseLike; currentOwner?: string }>;
  acquire(key: string, owner: string, ttlMs?: number, waitTimeoutMs?: number): Promise<LockLeaseLike | null>;
  renew(lease: LockLeaseLike, ttlMs?: number): Promise<boolean>;
  release(lease: LockLeaseLike): Promise<boolean>;
}

export interface OnnClientLike {
  sql(dbName: string, opts?: { autoCreate?: boolean; readOnlyToken?: string }): OnnSqlClientLike;
  locks(namespace?: string): OnnLockClientLike;
  close(): void;
}

export interface OnnPgPoolOptions {
  client: OnnClientLike;
  dbName: string;
  lockNamespace?: string;
  schemaName?: string;
  lockTtlMs?: number;
  lockWaitTimeoutMs?: number;
  ownsClient?: boolean;
}

interface HeldLease {
  lease: LockLeaseLike;
  timer: ReturnType<typeof setInterval>;
}

interface TxTask {
  run: (tx: OnnTxClientLike) => Promise<unknown>;
  resolve: (value: unknown) => void;
  reject: (reason: unknown) => void;
}

class RollbackSignal extends Error {
  constructor() {
    super("ROLLBACK");
  }
}

/**
 * Bridges imperative PG-style BEGIN / query / COMMIT / ROLLBACK calls onto ONN-Core's
 * scoped {@code withTransaction} callback so interactive SQLite transactions and XactLocks
 * work transparently without rewriting caller transaction control flow.
 */
class DeferredTxSession {
  private queue: TxTask[] = [];
  private wakeWaiter: (() => void) | null = null;
  private finishMode: "COMMIT" | "ROLLBACK" | null = null;
  private readonly donePromise: Promise<void>;
  private readonly startedPromise: Promise<void>;
  private resolveStarted!: () => void;
  private rejectStarted!: (err: unknown) => void;

  constructor(sqlClient: OnnSqlClientLike) {
    this.startedPromise = new Promise<void>((res, rej) => {
      this.resolveStarted = res;
      this.rejectStarted = rej;
    });

    this.donePromise = sqlClient
      .withTransaction({ mode: "READ_WRITE", autoCreate: true }, async (tx) => {
        this.resolveStarted();
        while (true) {
          while (this.queue.length > 0) {
            const task = this.queue.shift()!;
            try {
              const out = await task.run(tx);
              task.resolve(out);
            } catch (err) {
              task.reject(err);
            }
          }
          if (this.finishMode === "COMMIT") {
            return;
          }
          if (this.finishMode === "ROLLBACK") {
            throw new RollbackSignal();
          }
          await new Promise<void>((resolve) => {
            this.wakeWaiter = resolve;
          });
          this.wakeWaiter = null;
        }
      })
      .catch((err) => {
        this.rejectStarted(err);
        if (err instanceof RollbackSignal) {
          return;
        }
        throw err;
      });
  }

  async waitReady(): Promise<void> {
    await this.startedPromise;
  }

  async execute<T>(fn: (tx: OnnTxClientLike) => Promise<T>): Promise<T> {
    if (this.finishMode !== null) {
      throw new Error("Transaction is already finished");
    }
    return new Promise<T>((resolve, reject) => {
      this.queue.push({
        run: fn,
        resolve: resolve as (v: unknown) => void,
        reject,
      });
      this.wake();
    });
  }

  async commit(): Promise<void> {
    if (this.finishMode !== null) return;
    this.finishMode = "COMMIT";
    this.wake();
    await this.donePromise;
  }

  async rollback(): Promise<void> {
    if (this.finishMode !== null) return;
    this.finishMode = "ROLLBACK";
    this.wake();
    await this.donePromise;
  }

  private wake(): void {
    if (this.wakeWaiter) {
      const fn = this.wakeWaiter;
      this.wakeWaiter = null;
      fn();
    }
  }
}

/**
 * PG PoolClient-compatible handle backed by ONN-Core embedded SQLite & LockService.
 */
export class OnnPgClient extends EventEmitter {
  private activeTx: DeferredTxSession | null = null;
  private readonly heldLocks = new Map<string, HeldLease>();
  private readonly ownerId = `onn-client-${randomUUID()}`;
  private released = false;

  constructor(private readonly pool: OnnPgPool) {
    super();
  }

  async query<T extends Record<string, unknown> = Record<string, unknown>>(
    sqlOrConfig: string | { text: string; values?: unknown[] },
    rawParams?: unknown[],
  ): Promise<QueryResultLike<T>> {
    const rawSql = typeof sqlOrConfig === "string" ? sqlOrConfig : sqlOrConfig.text;
    const params = typeof sqlOrConfig === "string" ? (rawParams ?? []) : (sqlOrConfig.values ?? []);

    // Split multi-statement parameterless DDL blocks BEFORE dialect translation so individual
    // PG-only statements (e.g. ALTER TABLE DROP CONSTRAINT) can be cleanly skipped as no-ops.
    if (params.length === 0) {
      const rawStatements = splitTopLevelSqlStatements(rawSql).flatMap(expandMultiClauseAlterTable);
      if (rawStatements.length > 1 || (rawStatements.length === 1 && rawStatements[0] !== rawSql.trim())) {
        await this.pool.ensureDatabase();
        let total = 0;
        for (const rawStmt of rawStatements) {
          const sub = translatePgSqlToSqlite(rawStmt, [], { schemaName: this.pool.schemaName });
          if (sub.kind === "noop") continue;
          if (sub.kind === "sql" && !sub.returnsRows) {
            const res = await this.runSingleSql<T>(sub.sql, sub.params, false);
            total += res.rowCount;
          }
        }
        return { rows: [], rowCount: total };
      }
    }

    const translated = translatePgSqlToSqlite(rawSql, params, { schemaName: this.pool.schemaName });

    if (translated.kind === "noop") {
      return { rows: [], rowCount: 0 };
    }

    if (translated.kind === "tx") {
      if (translated.op === "BEGIN") {
        if (!this.activeTx) {
          await this.pool.ensureDatabase();
          const tx = new DeferredTxSession(this.pool.sqlClient);
          await tx.waitReady();
          this.activeTx = tx;
        }
        return { rows: [], rowCount: 0 };
      }
      if (translated.op === "COMMIT") {
        if (this.activeTx) {
          const tx = this.activeTx;
          this.activeTx = null;
          await tx.commit();
        }
        return { rows: [], rowCount: 0 };
      }
      if (translated.op === "ROLLBACK") {
        if (this.activeTx) {
          const tx = this.activeTx;
          this.activeTx = null;
          await tx.rollback();
        }
        return { rows: [], rowCount: 0 };
      }
      return { rows: [], rowCount: 0 };
    }

    if (translated.kind === "lock") {
      return this.handleLock(translated) as Promise<QueryResultLike<T>>;
    }

    await this.pool.ensureDatabase();

    // Multi-statement DDL without parameters (e.g. schema migration blocks)
    if (translated.params.length === 0 && !translated.returnsRows) {
      const statements = splitTopLevelSqlStatements(translated.sql);
      if (statements.length > 1) {
        let total = 0;
        for (const stmt of statements) {
          const res = await this.runSingleSql<T>(stmt, [], false);
          total += res.rowCount;
        }
        return { rows: [], rowCount: total };
      }
    }

    return this.runSingleSql<T>(translated.sql, translated.params, translated.returnsRows);
  }

  private async runSingleSql<T extends Record<string, unknown>>(
    sql: string,
    params: SqlParamPrimitive[],
    returnsRows: boolean,
  ): Promise<QueryResultLike<T>> {
    try {
      if (this.activeTx) {
        if (returnsRows) {
          const rows = hydrateJsonRows(await this.activeTx.execute((tx) => tx.query<T>(sql, params)));
          return { rows, rowCount: rows.length };
        }
        const res = await this.activeTx.execute((tx) => tx.exec(sql, params));
        return { rows: [], rowCount: res.rowsAffected };
      }

      if (returnsRows) {
        const rows = hydrateJsonRows(await this.pool.sqlClient.query<T>(sql, params));
        return { rows, rowCount: rows.length };
      }
      const res = await this.pool.sqlClient.exec(sql, params);
      return { rows: [], rowCount: res.rowsAffected };
    } catch (err) {
      const msg = err instanceof Error ? err.message : String(err);
      if (/\bALTER\s+TABLE\b/i.test(sql) && /duplicate column name/i.test(msg)) {
        return { rows: [], rowCount: 0 };
      }
      if (/syntax error|no such (?:column|function|table)/i.test(msg)) {
        console.error(`[onn-core-adapter] SQLite error: ${msg} | SQL: ${sql.slice(0, 300)}`);
      }
      throw normalizeSqlError(err);
    }
  }

  private async handleLock(
    op: Extract<ReturnType<typeof translatePgSqlToSqlite>, { kind: "lock" }>,
  ): Promise<QueryResultLike<Record<string, unknown>>> {
    if (op.op === "xact_lock") {
      if (this.activeTx) {
        await this.activeTx.execute((tx) =>
          tx.acquireXactLock(op.key, {
            namespace: this.pool.lockNamespace,
            waitTimeoutMs: this.pool.lockWaitTimeoutMs,
          }),
        );
        return { rows: [{ [op.resultColumn]: "" }], rowCount: 1 };
      }
      // Fallback when called outside explicit BEGIN: acquire session lock
      const lease = await this.pool.lockClient.acquire(
        op.key,
        this.ownerId,
        this.pool.lockTtlMs,
        this.pool.lockWaitTimeoutMs,
      );
      if (!lease) {
        throw new Error(`Timed out acquiring lock '${op.key}'`);
      }
      this.trackHeldLease(op.key, lease);
      return { rows: [{ [op.resultColumn]: "" }], rowCount: 1 };
    }

    if (op.op === "try_lock") {
      const res = await this.pool.lockClient.tryAcquire(op.key, this.ownerId, this.pool.lockTtlMs);
      if (res.acquired && res.lease) {
        this.trackHeldLease(op.key, res.lease);
      }
      return { rows: [{ [op.resultColumn]: res.acquired }], rowCount: 1 };
    }

    if (op.op === "lock") {
      const lease = await this.pool.lockClient.acquire(
        op.key,
        this.ownerId,
        this.pool.lockTtlMs,
        this.pool.lockWaitTimeoutMs,
      );
      if (!lease) {
        throw new Error(`Timed out acquiring lock '${op.key}'`);
      }
      this.trackHeldLease(op.key, lease);
      return { rows: [{ [op.resultColumn]: "" }], rowCount: 1 };
    }

    // unlock
    const held = this.heldLocks.get(op.key);
    if (!held) {
      return { rows: [{ [op.resultColumn]: false }], rowCount: 1 };
    }
    clearInterval(held.timer);
    this.heldLocks.delete(op.key);
    const ok = await this.pool.lockClient.release(held.lease);
    return { rows: [{ [op.resultColumn]: ok }], rowCount: 1 };
  }

  private trackHeldLease(key: string, lease: LockLeaseLike): void {
    const existing = this.heldLocks.get(key);
    if (existing) {
      clearInterval(existing.timer);
    }
    const renewIntervalMs = Math.max(200, Math.floor(this.pool.lockTtlMs / 3));
    const timer = setInterval(() => {
      void this.pool.lockClient.renew(lease, this.pool.lockTtlMs).catch(() => {});
    }, renewIntervalMs);
    if (typeof timer.unref === "function") {
      timer.unref();
    }
    this.heldLocks.set(key, { lease, timer });
  }

  release(): void {
    if (this.released) return;
    this.released = true;
    if (this.activeTx) {
      const tx = this.activeTx;
      this.activeTx = null;
      void tx.rollback().catch(() => {});
    }
    for (const [, held] of this.heldLocks) {
      clearInterval(held.timer);
      void this.pool.lockClient.release(held.lease).catch(() => {});
    }
    this.heldLocks.clear();
    this.pool.emit("release", undefined, this);
  }
}

/**
 * PG Pool-compatible façade backed by ONN-Core v16.0+ embedded SQLite & LockService.
 */
export class OnnPgPool extends EventEmitter {
  readonly sqlClient: OnnSqlClientLike;
  readonly lockClient: OnnLockClientLike;
  readonly dbName: string;
  readonly lockNamespace: string;
  readonly schemaName?: string;
  readonly lockTtlMs: number;
  readonly lockWaitTimeoutMs: number;

  private readonly client: OnnClientLike;
  private readonly ownsClient: boolean;
  private ensureDbPromise: Promise<void> | null = null;
  private readonly checkedOut = new Set<OnnPgClient>();

  constructor(options: OnnPgPoolOptions) {
    super();
    this.client = options.client;
    this.dbName = options.dbName;
    this.lockNamespace = options.lockNamespace ?? options.dbName;
    this.schemaName = options.schemaName;
    this.lockTtlMs = options.lockTtlMs ?? 30_000;
    this.lockWaitTimeoutMs = options.lockWaitTimeoutMs ?? 10_000;
    this.ownsClient = options.ownsClient ?? true;
    this.sqlClient = options.client.sql(this.dbName, { autoCreate: true });
    this.lockClient = options.client.locks(this.lockNamespace);
  }

  async ensureDatabase(): Promise<void> {
    if (!this.ensureDbPromise) {
      this.ensureDbPromise = this.sqlClient
        .createDatabaseIfNotExists(`OntoPlato managed database ${this.dbName}`)
        .then(() => undefined)
        .catch((err) => {
          this.ensureDbPromise = null;
          throw err;
        });
    }
    await this.ensureDbPromise;
  }

  /**
   * Provisions a per-tenant isolated SQLite database and issues a kernel-enforced
   * SQLite Authorizer read-only token restricted to the specified views.
   */
  async createTenantReadOnlyToken(
    tenantDbName: string,
    opts: { allowedViews: string[]; allowedTablePrefixes?: string[]; description?: string },
  ): Promise<{ token: string; grantId: string }> {
    const tenantSql = this.client.sql(tenantDbName, { autoCreate: true });
    await tenantSql.createDatabaseIfNotExists(opts.description ?? `Tenant DB ${tenantDbName}`);
    if (!tenantSql.createReadOnlyToken) {
      throw new Error("Underlying ONN-Core SQL client does not support createReadOnlyToken");
    }
    return tenantSql.createReadOnlyToken({
      allowedViews: opts.allowedViews,
      allowedTablePrefixes: opts.allowedTablePrefixes ?? [],
      allowSchemaInspect: false,
      description: opts.description,
    });
  }

  /**
   * Opens a dedicated {@link OnnPgPool} bound to a specific managed tenant database
   * sharing the same underlying gRPC channel.
   */
  forDatabase(tenantDbName: string, schemaName?: string): OnnPgPool {
    return new OnnPgPool({
      client: this.client,
      dbName: tenantDbName,
      lockNamespace: this.lockNamespace,
      schemaName: schemaName ?? tenantDbName,
      lockTtlMs: this.lockTtlMs,
      lockWaitTimeoutMs: this.lockWaitTimeoutMs,
      ownsClient: false,
    });
  }

  /**
   * Opens a zero-trust read-only SQL client bound to a tenant database using a provisioned token.
   */
  openReadOnlySql(tenantDbName: string, readOnlyToken: string): OnnSqlClientLike {
    return this.client.sql(tenantDbName, { autoCreate: false, readOnlyToken });
  }

  async query<T extends Record<string, unknown> = Record<string, unknown>>(
    sqlOrConfig: string | { text: string; values?: unknown[] },
    params?: unknown[],
  ): Promise<QueryResultLike<T>> {
    const client = new OnnPgClient(this);
    try {
      return await client.query<T>(sqlOrConfig, params);
    } finally {
      client.release();
    }
  }

  async connect(): Promise<OnnPgClient> {
    await this.ensureDatabase();
    const client = new OnnPgClient(this);
    this.checkedOut.add(client);
    this.emit("acquire", client);
    return client;
  }

  async end(): Promise<void> {
    for (const client of this.checkedOut) {
      client.release();
    }
    this.checkedOut.clear();
    if (this.ownsClient) {
      this.client.close();
    }
  }
}

/**
 * Creates a PG-compatible {@link OnnPgPool} connected to a live ONN-Core v16.0+ gRPC server.
 */
export function createOnnPgPool(config: OnnRelationalConfig): OnnPgPool {
  const client = new OnnClient({
    target: config.target,
    gatewayToken: config.gatewayToken,
    defaultTimeoutMs: config.requestTimeoutMs,
  });
  return new OnnPgPool({
    client: client as unknown as OnnClientLike,
    dbName: config.dbName,
    lockNamespace: config.lockNamespace,
    schemaName: config.schemaName,
    ownsClient: true,
  });
}

const ISO_TIMESTAMP_RE = /^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:\.\d+)?(?:Z|[+-]\d{2}:\d{2})$/;
const TIMESTAMP_COL_RE = /(?:_at|At)$/;

function hydrateJsonRows<T extends Record<string, unknown>>(rows: T[]): T[] {
  return rows.map((row) => {
    const out: Record<string, unknown> = {};
    for (const [k, v] of Object.entries(row)) {
      if (typeof v === "string") {
        if (v.length >= 2) {
          const first = v[0];
          const last = v[v.length - 1];
          if ((first === "{" && last === "}") || (first === "[" && last === "]")) {
            try {
              out[k] = JSON.parse(v);
              continue;
            } catch {
              // Keep original string if not valid JSON
            }
          }
        }
        // Match node-postgres TIMESTAMPTZ hydration to Date for *_at / *At columns
        if (TIMESTAMP_COL_RE.test(k) && ISO_TIMESTAMP_RE.test(v)) {
          const parsed = new Date(v);
          if (!Number.isNaN(parsed.getTime())) {
            out[k] = parsed;
            continue;
          }
        }
      }
      out[k] = v;
    }
    return out as T;
  });
}

function expandMultiClauseAlterTable(stmt: string): string[] {
  const trimmed = stmt.trim();
  const dropMatch = trimmed.match(/^DROP\s+TABLE\s+(IF\s+EXISTS\s+)?(.+?)(?:\s+CASCADE|\s+RESTRICT)?$/i);
  if (dropMatch && dropMatch[2]!.includes(",")) {
    const ifExists = dropMatch[1] ?? "";
    return dropMatch[2]!
      .split(",")
      .map((t) => t.trim())
      .filter(Boolean)
      .map((t) => `DROP TABLE ${ifExists}${t}`);
  }
  const match = trimmed.match(/^ALTER\s+TABLE\s+((?:"[^"]+"|[a-zA-Z0-9_.]+))\s+([\s\S]+)$/i);
  if (!match) return [trimmed];
  const tableExpr = match[1]!;
  const body = match[2]!;
  // Split top-level commas inside ALTER TABLE body (outside parens and quotes)
  const clauses: string[] = [];
  let cur = "";
  let depth = 0;
  let inSingle = false;
  for (let i = 0; i < body.length; i++) {
    const ch = body[i]!;
    if (ch === "'") inSingle = !inSingle;
    else if (!inSingle && ch === "(") depth++;
    else if (!inSingle && ch === ")") depth--;
    else if (!inSingle && depth === 0 && ch === ",") {
      if (cur.trim()) clauses.push(cur.trim());
      cur = "";
      continue;
    }
    cur += ch;
  }
  if (cur.trim()) clauses.push(cur.trim());
  if (clauses.length <= 1) return [trimmed];

  const expanded: string[] = [];
  for (const clause of clauses) {
    if (/^ADD\s+COLUMN\b/i.test(clause)) {
      // SQLite cannot ADD COLUMN with PRIMARY KEY AUTOINCREMENT / IDENTITY
      const cleaned = clause.replace(/\bGENERATED\s+ALWAYS\s+AS\s+IDENTITY\b/gi, "");
      expanded.push(`ALTER TABLE ${tableExpr} ${cleaned}`);
    }
  }
  return expanded;
}

function splitTopLevelSqlStatements(sql: string): string[] {
  const statements: string[] = [];
  let current = "";
  let inSingle = false;
  let inDouble = false;
  for (let i = 0; i < sql.length; i++) {
    const ch = sql[i]!;
    if (ch === "'" && !inDouble) {
      inSingle = !inSingle;
      current += ch;
    } else if (ch === '"' && !inSingle) {
      inDouble = !inDouble;
      current += ch;
    } else if (ch === ";" && !inSingle && !inDouble) {
      const trimmed = current.trim();
      if (trimmed) statements.push(trimmed);
      current = "";
    } else {
      current += ch;
    }
  }
  const tail = current.trim();
  if (tail) statements.push(tail);
  return statements;
}
