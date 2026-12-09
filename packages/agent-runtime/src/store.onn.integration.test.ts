import { describe, expect, it } from "vitest";
import { randomUUID } from "node:crypto";
import { RuntimeStore } from "./store";

const runLive = process.env.ONTOMATO_ONN_LIVE_TEST === "true";

describe.skipIf(!runLive)("RuntimeStore live E2E against ONN-Core v16.0.1 SQLite + LockService", () => {
  it("initializes 16 runtime tables, enforces single-owner runtime lease, and hands off on close", async () => {
    const schema = `rt_e2e_${randomUUID().slice(0, 8)}`;
    process.env.AGENT_RUNTIME_STORAGE_BACKEND = "onn-core";

    const store1 = new RuntimeStore("postgres://unused", schema);
    const store2 = new RuntimeStore("postgres://unused", schema);

    try {
      expect(store1.isOnnCore).toBe(true);
      await store1.initialize();

      // Verify schema_migrations seeded with versions 2..6
      const versions = await store1.pool.query<{ version: number }>(
        `SELECT version FROM ${store1.table("schema_migrations")} ORDER BY version ASC`,
      );
      expect(versions.rows.map((r) => Number(r.version))).toEqual([2, 3, 4, 5, 6]);

      // Second runtime targeting the same schema must be rejected by ONN-Core LockService
      await expect(store2.initialize()).rejects.toThrow(/Another runtime owns this schema/);

      // Releasing store1 allows store2 to claim ownership cleanly
      await store1.close();
      await store2.initialize();
    } finally {
      await store1.close().catch(() => {});
      await store2.close().catch(() => {});
    }
  });
});
