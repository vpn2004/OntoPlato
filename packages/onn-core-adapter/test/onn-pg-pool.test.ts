import { describe, expect, it, vi } from "vitest";
import { loadOnnProto } from "../src/onn-client/proto-loader.js";
import {
  OnnPgPool,
  type LockLeaseLike,
  type OnnClientLike,
  type OnnLockClientLike,
  type OnnSqlClientLike,
  type OnnTxClientLike,
} from "../src/onn-pg-pool.js";

function createMockOnnClient() {
  const execCalls: Array<{ sql: string; params?: unknown[] }> = [];
  const xactLocks: string[] = [];
  let txCommitted = 0;
  let txRolledBack = 0;
  const activeLocks = new Map<string, LockLeaseLike>();

  const sqlClient: OnnSqlClientLike = {
    createDatabaseIfNotExists: vi.fn(async () => ({})),
    exec: vi.fn(async (sql, params) => {
      execCalls.push({ sql, params });
      return { rowsAffected: 1, lastInsertRowId: 1 };
    }),
    query: vi.fn(async () => []),
    withTransaction: vi.fn(async (_opts, fn) => {
      const tx: OnnTxClientLike = {
        txId: "tx-1",
        exec: async (sql, params) => {
          execCalls.push({ sql, params });
          return { rowsAffected: 1, lastInsertRowId: 1 };
        },
        query: async () => [{ ok: 1 }] as never[],
        acquireXactLock: async (key) => {
          xactLocks.push(key);
          return {
            namespace: "agent_runtime",
            key,
            owner: "tx-1",
            fencingToken: "1",
            expiresUnixMs: Date.now() + 30_000,
          };
        },
      };
      try {
        const res = await fn(tx);
        txCommitted++;
        return res;
      } catch (err) {
        txRolledBack++;
        throw err;
      }
    }),
  };

  const lockClient: OnnLockClientLike = {
    tryAcquire: vi.fn(async (key, owner, ttlMs = 30_000) => {
      if (activeLocks.has(key)) {
        return { acquired: false, currentOwner: activeLocks.get(key)!.owner };
      }
      const lease: LockLeaseLike = {
        namespace: "agent_runtime",
        key,
        owner,
        fencingToken: "1",
        expiresUnixMs: Date.now() + ttlMs,
      };
      activeLocks.set(key, lease);
      return { acquired: true, lease };
    }),
    acquire: vi.fn(async (key, owner, ttlMs = 30_000) => {
      const lease: LockLeaseLike = {
        namespace: "agent_runtime",
        key,
        owner,
        fencingToken: "1",
        expiresUnixMs: Date.now() + ttlMs,
      };
      activeLocks.set(key, lease);
      return lease;
    }),
    renew: vi.fn(async () => true),
    release: vi.fn(async (lease) => activeLocks.delete(lease.key)),
  };

  const client: OnnClientLike = {
    sql: () => sqlClient,
    locks: () => lockClient,
    close: vi.fn(),
  };

  return {
    client,
    sqlClient,
    lockClient,
    execCalls,
    xactLocks,
    activeLocks,
    counts: () => ({ txCommitted, txRolledBack }),
  };
}

describe("OnnPgPool", () => {
  it("bridges BEGIN / XactLock / SQL / COMMIT and ROLLBACK onto ONN-Core transactions", async () => {
    const mock = createMockOnnClient();
    const pool = new OnnPgPool({
      client: mock.client,
      dbName: "agent_runtime",
      schemaName: "agent_runtime",
    });

    const c1 = await pool.connect();
    await c1.query("BEGIN");
    await c1.query("SELECT pg_advisory_xact_lock(hashtext($1))", ["agent_runtime:migrations"]);
    await c1.query('INSERT INTO "agent_runtime"."schema_migrations" (version) VALUES ($1)', [2]);
    await c1.query("COMMIT");
    c1.release();

    expect(mock.xactLocks).toEqual(["agent_runtime:migrations"]);
    expect(mock.counts()).toEqual({ txCommitted: 1, txRolledBack: 0 });
    expect(mock.execCalls[0]?.sql).toContain('INSERT INTO "schema_migrations"');

    const c2 = await pool.connect();
    await c2.query("BEGIN");
    await c2.query("ROLLBACK");
    c2.release();
    expect(mock.counts()).toEqual({ txCommitted: 1, txRolledBack: 1 });

    await pool.end();
  });

  it("enforces mutual exclusion for session-level pg_try_advisory_lock and releases on unlock/release", async () => {
    const mock = createMockOnnClient();
    const pool = new OnnPgPool({
      client: mock.client,
      dbName: "agent_runtime",
    });

    const owner1 = await pool.connect();
    const owner2 = await pool.connect();

    const r1 = await owner1.query<{ acquired: boolean }>(
      "SELECT pg_try_advisory_lock(hashtext($1)) AS acquired",
      ["agent_runtime:runtime-owner"],
    );
    expect(r1.rows[0]?.acquired).toBe(true);

    const r2 = await owner2.query<{ acquired: boolean }>(
      "SELECT pg_try_advisory_lock(hashtext($1)) AS acquired",
      ["agent_runtime:runtime-owner"],
    );
    expect(r2.rows[0]?.acquired).toBe(false);

    await owner1.query("SELECT pg_advisory_unlock(hashtext($1))", ["agent_runtime:runtime-owner"]);
    const r3 = await owner2.query<{ acquired: boolean }>(
      "SELECT pg_try_advisory_lock(hashtext($1)) AS acquired",
      ["agent_runtime:runtime-owner"],
    );
    expect(r3.rows[0]?.acquired).toBe(true);

    owner1.release();
    owner2.release();
    await pool.end();
  });

  it("loads bundled ONN-Core v17.1.1 proto including SandboxService and BlobService", () => {
    const proto = loadOnnProto();
    expect(proto.SystemService).toBeDefined();
    expect(proto.NamespaceService).toBeDefined();
    expect(proto.VectorService).toBeDefined();
    expect(proto.OntologyService).toBeDefined();
    expect(proto.RelationalService).toBeDefined();
    expect(proto.LockService).toBeDefined();
    expect(proto.SandboxService).toBeDefined();
    expect(proto.BlobService).toBeDefined();
  });
});
