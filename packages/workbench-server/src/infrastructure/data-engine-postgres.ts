import pg from "pg";
import { createOnnPgPool, resolveOnnRelationalConfig } from "@ontomato/onn-core-adapter";
import { createLogger } from "../logging/logger";

const logger = createLogger("data-engine-postgres");

let pool: pg.Pool | null = null;

/** A separate pool for the data-engine database, never the workbench database. */
export function getDataEnginePool(): pg.Pool {
  if (!pool) {
    const onnConfig = resolveOnnRelationalConfig({
      serviceBackendEnvKey: "WORKBENCH_STORAGE_BACKEND",
      defaultDbName: (process.env.DATA_ENGINE_ONN_DB_NAME || "datarag").trim() || "datarag",
    });
    if (onnConfig.backend === "onn-core") {
      pool = createOnnPgPool(onnConfig) as unknown as pg.Pool;
      logger.info(
        `Data-engine relational pool initialized via ONN-Core SQLite (db=${onnConfig.dbName}, target=${onnConfig.target})`,
      );
      return pool;
    }
    const connectionString = (process.env.DATA_ENGINE_DATABASE_URL || "").trim();
    if (!connectionString) throw new Error("DATA_ENGINE_DATABASE_URL is not configured");
    pool = new pg.Pool({ connectionString, max: 4, idleTimeoutMillis: 30_000 });
    pool.on("error", (error) => logger.error("Data-engine PostgreSQL pool error", error));
  }
  return pool;
}

export async function closeDataEnginePool(): Promise<void> {
  if (pool) {
    await pool.end();
    pool = null;
  }
}
