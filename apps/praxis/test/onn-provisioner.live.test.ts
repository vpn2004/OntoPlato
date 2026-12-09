import { describe, expect, it } from "vitest";
import { randomUUID } from "node:crypto";
import { OnnPgPool } from "@ontomato/onn-core-adapter";
import { createPool } from "../src/db.js";
import { DomainProvisioner } from "../src/domain-provisioner.js";
import type { DomainConfig } from "../src/config.js";
import type { PraxisDomainStore, StoredPraxisDomain } from "../src/domain-store.js";

const runLive = process.env.ONTOMATO_ONN_LIVE_TEST === "true";

describe.skipIf(!runLive)("Praxis DomainProvisioner live E2E against ONN-Core v16.0.1 Authorizer", () => {
  it("provisions isolated per-domain SQLite ledger and enforces kernel read-only view ACL", async () => {
    process.env.PRAXIS_STORAGE_BACKEND = "onn-core";
    const pool = createPool("postgres://unused");
    expect(pool).toBeInstanceOf(OnnPgPool);
    const onnPool = pool as unknown as OnnPgPool;

    try {
      await onnPool.query(`
        CREATE TABLE IF NOT EXISTS ledger_domain (
          domain_id TEXT PRIMARY KEY,
          schema_name TEXT NOT NULL
        )
      `);

      let stored: StoredPraxisDomain | null = null;
      const fakeStore = {
        get: async () => stored,
        saveProvisioning: async (cfg: DomainConfig) => {
          stored = {
            domainId: cfg.domainId,
            status: "provisioning",
            readerRole: cfg.readerRole ?? "reader",
            config: cfg,
          } as unknown as StoredPraxisDomain;
        },
        markActive: async () => {
          stored = { ...stored!, status: "active" } as unknown as StoredPraxisDomain;
          return stored;
        },
        markFailed: async () => {},
      } as unknown as PraxisDomainStore;

      const domainId = `dom_${randomUUID().slice(0, 8)}`;
      const provisioner = new DomainProvisioner(pool, fakeStore);
      const result = await provisioner.provision(domainId, {
        loginCode: "svc-praxis",
        password: "test-password",
      });

      const readOnlyToken = result.domain.config.readerPassword;
      expect(readOnlyToken).toBeTruthy();

      const regRow = await onnPool.query<{ schema_name: string }>(
        "SELECT schema_name FROM ledger_domain WHERE domain_id = $1",
        [domainId],
      );
      const tenantDbName = regRow.rows[0]!.schema_name;

      // Write a workflow run into the private backing table using privileged ledger pool
      const ledgerPool = onnPool.forDatabase(tenantDbName);
      await ledgerPool.query(
        "INSERT INTO _workflow_run (id, workflow_id, workflow_version, status) VALUES ($1, $2, $3, $4)",
        ["run-1", "wf-approval", "v1", "running"],
      );

      // Open zero-trust read-only client with the provisioned token
      const roClient = onnPool.openReadOnlySql(tenantDbName, readOnlyToken!);

      // 1. Authorized projection VIEW must succeed
      const viewRows = await roClient.query<{ id: string; status: string }>(
        "SELECT id, status FROM workflow_run WHERE id = ?1",
        ["run-1"],
      );
      expect(viewRows).toHaveLength(1);
      expect(viewRows[0]?.status).toBe("running");

      // 2. Direct read of private backing table _workflow_run must be denied by SQLite Authorizer
      await expect(roClient.query("SELECT * FROM _workflow_run")).rejects.toThrow();

      // 3. Any write attempt on read-only client must be rejected
      await expect(roClient.exec("DELETE FROM _workflow_run")).rejects.toThrow();
    } finally {
      await onnPool.end();
    }
  });
});
