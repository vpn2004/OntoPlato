import { afterAll, beforeAll, describe, expect, it } from "vitest";
import { randomUUID } from "node:crypto";
import { createOnnPgPool, resolveOnnRelationalConfig, type OnnPgPool } from "../src/index.js";

const runLive = process.env.ONTOMATO_ONN_LIVE_TEST === "true";

describe.skipIf(!runLive)("OnnPgPool live E2E against ONN-Core v16.0.1 gRPC", () => {
  let pool: OnnPgPool;
  const dbName = `m2_e2e_${randomUUID().slice(0, 8)}`;

  beforeAll(async () => {
    const cfg = resolveOnnRelationalConfig({
      env: { ...process.env, ONTOMATO_RELATIONAL_BACKEND: "onn-core" },
      defaultDbName: dbName,
      schemaName: "agent_runtime",
    });
    pool = createOnnPgPool(cfg);
    await pool.ensureDatabase();
  });

  afterAll(async () => {
    if (pool) {
      await pool.end();
    }
  });

  it("supports DDL, CRUD, BLOBs, UNIQUE 23505 mapping, and interactive transaction rollback", async () => {
    await pool.query(`
      CREATE TABLE IF NOT EXISTS "agent_runtime"."assets" (
        id uuid PRIMARY KEY,
        name text UNIQUE NOT NULL,
        meta jsonb NOT NULL,
        payload bytea NOT NULL,
        created_at timestamptz NOT NULL DEFAULT now()
      )
    `);

    const bin = Buffer.from([0xde, 0xad, 0xbe, 0xef]);
    await pool.query(
      'INSERT INTO "agent_runtime"."assets" (id, name, meta, payload) VALUES ($1::uuid, $2, $3::jsonb, $4::bytea)',
      ["a-1", "logo.png", { width: 128 }, bin],
    );

    const found = await pool.query<{ id: string; meta: string; payload: Buffer }>(
      'SELECT id, meta, payload FROM "agent_runtime"."assets" WHERE id = ANY($1::uuid[])',
      [["a-1"]],
    );
    expect(found.rows).toHaveLength(1);
    expect(JSON.parse(found.rows[0]!.meta)).toEqual({ width: 128 });
    expect(Buffer.compare(Buffer.from(found.rows[0]!.payload), bin)).toBe(0);

    // Duplicate unique name must surface PG SQLSTATE 23505
    await expect(
      pool.query(
        'INSERT INTO "agent_runtime"."assets" (id, name, meta, payload) VALUES ($1, $2, $3, $4)',
        ["a-2", "logo.png", {}, bin],
      ),
    ).rejects.toMatchObject({ code: "23505" });

    // Interactive transaction + XactLock + ROLLBACK must leave zero rows
    const client = await pool.connect();
    try {
      await client.query("BEGIN");
      await client.query("SELECT pg_advisory_xact_lock(hashtext($1))", [`${dbName}:tx-test`]);
      await client.query(
        'INSERT INTO "agent_runtime"."assets" (id, name, meta, payload) VALUES ($1, $2, $3, $4)',
        ["a-rollback", "temp.png", {}, bin],
      );
      await client.query("ROLLBACK");
    } finally {
      client.release();
    }

    const afterRollback = await pool.query('SELECT id FROM "agent_runtime"."assets" WHERE id = $1', [
      "a-rollback",
    ]);
    expect(afterRollback.rows).toHaveLength(0);
  });

  it("enforces live session-level lease mutual exclusion via ONN-Core LockService", async () => {
    const c1 = await pool.connect();
    const c2 = await pool.connect();
    const lockKey = `${dbName}:runtime-owner`;
    try {
      const first = await c1.query<{ acquired: boolean }>(
        "SELECT pg_try_advisory_lock(hashtext($1)) AS acquired",
        [lockKey],
      );
      expect(first.rows[0]?.acquired).toBe(true);

      const second = await c2.query<{ acquired: boolean }>(
        "SELECT pg_try_advisory_lock(hashtext($1)) AS acquired",
        [lockKey],
      );
      expect(second.rows[0]?.acquired).toBe(false);

      await c1.query("SELECT pg_advisory_unlock(hashtext($1))", [lockKey]);

      const third = await c2.query<{ acquired: boolean }>(
        "SELECT pg_try_advisory_lock(hashtext($1)) AS acquired",
        [lockKey],
      );
      expect(third.rows[0]?.acquired).toBe(true);
    } finally {
      c1.release();
      c2.release();
    }
  });
});
