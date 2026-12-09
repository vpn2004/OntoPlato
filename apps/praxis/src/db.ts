import pg from "pg";
import {
  createOnnPgPool,
  resolveOnnRelationalConfig,
} from "@ontomato/onn-core-adapter";

const { Pool } = pg;

export type Db = pg.Pool;

export function createPool(connectionString: string): Db {
  const onnConfig = resolveOnnRelationalConfig({
    serviceBackendEnvKey: "PRAXIS_STORAGE_BACKEND",
    defaultDbName: "praxis_control",
    defaultLockNamespace: "praxis",
    schemaName: "control",
  });
  if (onnConfig.backend === "onn-core") {
    return createOnnPgPool(onnConfig) as unknown as Db;
  }
  return new Pool({ connectionString, max: 10 });
}
