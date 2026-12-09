export type RelationalBackend = "onn-core" | "postgres";

export interface OnnRelationalConfig {
  backend: RelationalBackend;
  target: string;
  gatewayToken?: string;
  requestTimeoutMs: number;
  dbName: string;
  lockNamespace: string;
  schemaName?: string;
}

export interface ResolveConfigOptions {
  env?: NodeJS.ProcessEnv;
  serviceBackendEnvKey?: string;
  defaultDbName: string;
  defaultLockNamespace?: string;
  schemaName?: string;
}

/**
 * Resolves and validates the relational storage backend configuration with fail-closed checks.
 * Precedence: service-specific backend env -> ONTOMATO_RELATIONAL_BACKEND -> "onn-core" default.
 */
export function resolveOnnRelationalConfig(options: ResolveConfigOptions): OnnRelationalConfig {
  const env = options.env ?? process.env;
  const serviceOverride = options.serviceBackendEnvKey ? env[options.serviceBackendEnvKey] : undefined;
  const rawBackend = (serviceOverride ?? env.ONTOMATO_RELATIONAL_BACKEND ?? "onn-core").trim().toLowerCase();

  if (rawBackend !== "onn-core" && rawBackend !== "postgres") {
    throw new Error(
      `Unsupported relational backend '${rawBackend}' (expected 'onn-core' or 'postgres')`,
    );
  }

  const target = (env.ONN_CORE_GRPC_TARGET ?? "127.0.0.1:19090").trim();
  const gatewayToken = env.ONN_CORE_GATEWAY_TOKEN?.trim() || undefined;
  const rawTimeout = env.ONN_CORE_REQUEST_TIMEOUT_MS?.trim();
  const requestTimeoutMs = rawTimeout ? Number(rawTimeout) : 30_000;

  if (rawBackend === "onn-core") {
    if (!target || /\s|@/.test(target)) {
      throw new Error(
        `Invalid ONN_CORE_GRPC_TARGET '${target}': must be non-empty host:port without credentials or whitespace`,
      );
    }
    if (!Number.isFinite(requestTimeoutMs) || requestTimeoutMs <= 0) {
      throw new Error(`Invalid ONN_CORE_REQUEST_TIMEOUT_MS '${rawTimeout}': must be a positive number`);
    }
  }

  const dbName = options.defaultDbName.trim();
  if (!dbName || !/^[a-zA-Z0-9._-]+$/.test(dbName)) {
    throw new Error(`Invalid ONN-Core SQLite database name '${dbName}'`);
  }

  return {
    backend: rawBackend,
    target,
    gatewayToken,
    requestTimeoutMs,
    dbName,
    lockNamespace: (options.defaultLockNamespace ?? dbName).trim(),
    schemaName: options.schemaName,
  };
}
