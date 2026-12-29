import crypto from "node:crypto";
import grpc, { type ServiceError } from "@grpc/grpc-js";
import { loadOnnProto } from "./proto-loader.js";
import {
  OnnError,
  type DistanceMetric,
  type FillVectorItemInput,
  type LockLease,
  type MultiVectorSearchOptions,
  type OnnClientOptions,
  type SandboxCommitResult,
  type SandboxInfo,
  type SqlExecResult,
  type SqlParamValue,
  type SqlStatementInput,
  type TxOptions,
  type VectorHit,
  type VectorSearchOptions,
  type WithLockOptions,
} from "./types.js";

const MAX_MESSAGE_BYTES = 64 * 1024 * 1024;

function encodeSqlValue(v: SqlParamValue): Record<string, unknown> {
  if (v === null || v === undefined) {
    return { null_value: true };
  }
  if (typeof v === "boolean") {
    return { bool_value: v };
  }
  if (typeof v === "bigint") {
    return { int_value: v.toString() };
  }
  if (typeof v === "number") {
    if (Number.isInteger(v) && Number.isSafeInteger(v)) {
      return { int_value: String(v) };
    }
    return { float_value: v };
  }
  if (typeof v === "string") {
    return { text_value: v };
  }
  if (Buffer.isBuffer(v)) {
    return { blob_value: v };
  }
  if (v instanceof Uint8Array) {
    return { blob_value: Buffer.from(v.buffer, v.byteOffset, v.byteLength) };
  }
  return { text_value: String(v) };
}

function encodeParams(params?: SqlParamValue[]): Array<{ name: string; value: Record<string, unknown> }> {
  if (!params || params.length === 0) {
    return [];
  }
  return params.map((p) => ({ name: "", value: encodeSqlValue(p) }));
}

function decodeSqlValue(pb: any): unknown {
  if (!pb || !pb.kind) {
    return null;
  }
  switch (pb.kind) {
    case "null_value":
      return null;
    case "int_value": {
      const n = Number(pb.int_value);
      return Number.isSafeInteger(n) ? n : BigInt(pb.int_value);
    }
    case "float_value":
      return Number(pb.float_value);
    case "text_value":
      return String(pb.text_value ?? "");
    case "blob_value":
      return Buffer.isBuffer(pb.blob_value) ? pb.blob_value : Buffer.from(pb.blob_value ?? []);
    case "bool_value":
      return Boolean(pb.bool_value);
    default:
      return null;
  }
}

function decodeRows<T extends Record<string, unknown>>(resp: any): T[] {
  const cols: string[] = resp?.columns ?? [];
  const rows: any[] = resp?.rows ?? [];
  return rows.map((r) => {
    const obj: Record<string, unknown> = {};
    const vals: any[] = r?.values ?? [];
    for (let i = 0; i < cols.length; i++) {
      obj[cols[i]] = decodeSqlValue(vals[i]);
    }
    return obj as T;
  });
}

function unaryCall<TResp>(
  client: any,
  method: string,
  req: Record<string, unknown>,
  metadata: grpc.Metadata,
  timeoutMs: number,
): Promise<TResp> {
  return new Promise<TResp>((resolve, reject) => {
    const deadline = new Date(Date.now() + timeoutMs);
    client[method](req, metadata, { deadline }, (err: ServiceError | null, resp: TResp) => {
      if (err) {
        reject(OnnError.fromGrpc(err));
        return;
      }
      resolve(resp);
    });
  });
}

/**
 * ONN-Core v16.0+ 官方 TypeScript / Node.js gRPC 客户端。
 */
export class OnnClient {
  private readonly gatewayToken?: string;
  private readonly bearerToken?: string;
  private readonly defaultTimeoutMs: number;
  private readonly sysClient: any;
  private readonly nsClient: any;
  private readonly vecClient: any;
  private readonly ontClient: any;
  private readonly relClient: any;
  private readonly lockClient: any;
  private readonly sandboxClient: any;
  private readonly blobClient: any;

  constructor(options: OnnClientOptions) {
    if (!options?.target || !options.target.trim()) {
      throw new Error("OnnClient target must not be empty");
    }
    this.gatewayToken = options.gatewayToken;
    this.bearerToken = options.bearerToken;
    this.defaultTimeoutMs = options.defaultTimeoutMs ?? 30_000;

    const proto = loadOnnProto(options.protoPath);
    const creds = grpc.credentials.createInsecure();
    const channelOpts: grpc.ChannelOptions = {
      "grpc.max_receive_message_length": MAX_MESSAGE_BYTES,
      "grpc.max_send_message_length": MAX_MESSAGE_BYTES,
    };
    const target = options.target.trim();
    this.sysClient = new proto.SystemService(target, creds, channelOpts);
    this.nsClient = new proto.NamespaceService(target, creds, channelOpts);
    this.vecClient = new proto.VectorService(target, creds, channelOpts);
    this.ontClient = new proto.OntologyService(target, creds, channelOpts);
    this.relClient = new proto.RelationalService(target, creds, channelOpts);
    this.lockClient = new proto.LockService(target, creds, channelOpts);
    this.sandboxClient = new proto.SandboxService(target, creds, channelOpts);
    this.blobClient = new proto.BlobService(target, creds, channelOpts);
  }

  /** @internal */
  buildMetadata(domainId?: string, sandboxId?: string): grpc.Metadata {
    const md = new grpc.Metadata();
    if (domainId && domainId.trim()) {
      md.set("x-oms-domain", domainId.trim());
    }
    if (sandboxId && sandboxId.trim()) {
      md.set("x-oms-sandbox", sandboxId.trim());
    }
    if (this.gatewayToken) {
      md.set("x-oms-gateway-token", this.gatewayToken);
    }
    if (this.bearerToken) {
      md.set("authorization", `Bearer ${this.bearerToken}`);
    }
    return md;
  }

  /** @internal */
  timeoutMs(): number {
    return this.defaultTimeoutMs;
  }

  async readyz(): Promise<{
    status: string;
    version: string;
    activeDomains: number;
    sqliteReady: boolean;
    managedDatabases: number;
    activeLocks: number;
  }> {
    const resp = await unaryCall<any>(this.sysClient, "Readyz", {}, new grpc.Metadata(), this.defaultTimeoutMs);
    return {
      status: resp.status,
      version: resp.version,
      activeDomains: Number(resp.active_domains ?? 0),
      sqliteReady: Boolean(resp.sqlite_ready),
      managedDatabases: Number(resp.managed_databases ?? 0),
      activeLocks: Number(resp.active_locks ?? 0),
    };
  }

  async createNamespace(domainId: string, description = ""): Promise<any> {
    return unaryCall(this.nsClient, "CreateNamespace", { domain_id: domainId, description }, this.buildMetadata(), this.defaultTimeoutMs);
  }

  async purgeNamespace(domainId: string): Promise<boolean> {
    const resp = await unaryCall<any>(this.nsClient, "PurgeNamespace", { domain_id: domainId }, this.buildMetadata(), this.defaultTimeoutMs);
    return Boolean(resp.purged);
  }

  /** 派生绑定到特定业务域（x-oms-domain）的本体与向量客户端。 */
  forDomain(domainId: string): OnnDomainClient {
    const resolved = domainId?.trim() || "default";
    return new OnnDomainClient(this, resolved, this.vecClient, this.ontClient, this.sandboxClient, this.blobClient);
  }

  /** 获取受管 SQLite 数据库客户端（支持 query / exec / batch / withTransaction）。 */
  sql(dbName: string, opts?: { autoCreate?: boolean; readOnlyToken?: string }): OnnSqlClient {
    return new OnnSqlClient(this, dbName, opts?.autoCreate ?? true, this.relClient, this.lockClient, opts?.readOnlyToken);
  }

  /** 获取绑定数据库级只读凭证（x-oms-sql-token）的受限只读 SQL 客户端。 */
  sqlReadOnly(dbName: string, readOnlyToken: string): OnnSqlClient {
    return new OnnSqlClient(this, dbName, false, this.relClient, this.lockClient, readOnlyToken);
  }

  /** 获取命名互斥锁与租约客户端（支持 tryAcquire / acquire / renew / release / withLock）。 */
  locks(namespace = "default"): OnnLockClient {
    return new OnnLockClient(this, namespace, this.lockClient);
  }

  close(): void {
    this.sysClient.close();
    this.nsClient.close();
    this.vecClient.close();
    this.ontClient.close();
    this.relClient.close();
    this.lockClient.close();
    this.sandboxClient.close();
    this.blobClient.close();
  }
}

export class OnnSqlClient {
  constructor(
    private readonly root: OnnClient,
    private readonly dbName: string,
    private readonly autoCreate: boolean,
    private readonly relClient: any,
    private readonly lockClient: any,
    private readonly readOnlyToken?: string,
  ) {}

  private assertWritable(opName: string): void {
    if (this.readOnlyToken) {
      const msg = `read-only SQL client cannot invoke ${opName}`;
      throw new OnnError(msg, grpc.status.PERMISSION_DENIED, msg);
    }
  }

  private buildSqlMeta(): grpc.Metadata {
    if (this.readOnlyToken) {
      // 只读 SQL 客户端仅透传最小权限凭证 x-oms-sql-token，绝不附带高权限 gatewayToken
      const md = new grpc.Metadata();
      md.set("x-oms-sql-token", this.readOnlyToken);
      return md;
    }
    return this.root.buildMetadata();
  }

  async createReadOnlyToken(opts: {
    allowedViews?: string[];
    allowedTablePrefixes?: string[];
    allowSchemaInspect?: boolean;
    expiresUnixMs?: number;
    description?: string;
  }): Promise<{ token: string; grantId: string }> {
    this.assertWritable("createReadOnlyToken");
    const resp = await unaryCall<any>(
      this.relClient,
      "CreateReadOnlyToken",
      {
        db_name: this.dbName,
        allowed_views: opts.allowedViews ?? [],
        allowed_table_prefixes: opts.allowedTablePrefixes ?? [],
        allow_schema_inspect: opts.allowSchemaInspect ?? false,
        expires_unix_ms: opts.expiresUnixMs ?? 0,
        description: opts.description ?? "",
      },
      this.buildSqlMeta(),
      this.root.timeoutMs(),
    );
    return { token: resp.token, grantId: resp.grant?.grant_id ?? "" };
  }

  async revokeReadOnlyToken(grantId: string): Promise<boolean> {
    this.assertWritable("revokeReadOnlyToken");
    const resp = await unaryCall<any>(
      this.relClient,
      "RevokeReadOnlyToken",
      { grant_id: grantId },
      this.buildSqlMeta(),
      this.root.timeoutMs(),
    );
    return Boolean(resp.revoked);
  }

  async createDatabaseIfNotExists(description = ""): Promise<any> {
    this.assertWritable("createDatabaseIfNotExists");
    return unaryCall(
      this.relClient,
      "CreateDatabase",
      { db_name: this.dbName, description, if_not_exists: true },
      this.buildSqlMeta(),
      this.root.timeoutMs(),
    );
  }

  async dropDatabase(ifExists = true): Promise<boolean> {
    this.assertWritable("dropDatabase");
    const resp = await unaryCall<any>(
      this.relClient,
      "DropDatabase",
      { db_name: this.dbName, if_exists: ifExists },
      this.buildSqlMeta(),
      this.root.timeoutMs(),
    );
    return Boolean(resp.dropped);
  }

  async exec(sql: string, params?: SqlParamValue[]): Promise<SqlExecResult> {
    this.assertWritable("exec");
    const resp = await unaryCall<any>(
      this.relClient,
      "Exec",
      { db_name: this.dbName, sql, params: encodeParams(params), auto_create: this.autoCreate },
      this.buildSqlMeta(),
      this.root.timeoutMs(),
    );
    return {
      rowsAffected: Number(resp.rows_affected ?? 0),
      lastInsertRowId: Number(resp.last_insert_rowid ?? 0),
    };
  }

  async query<T extends Record<string, unknown> = Record<string, unknown>>(
    sql: string,
    params?: SqlParamValue[],
  ): Promise<T[]> {
    const resp = await unaryCall<any>(
      this.relClient,
      "Query",
      {
        db_name: this.dbName,
        sql,
        params: encodeParams(params),
        auto_create: this.readOnlyToken ? false : this.autoCreate,
        sql_access_token: this.readOnlyToken ?? "",
      },
      this.buildSqlMeta(),
      this.root.timeoutMs(),
    );
    return decodeRows<T>(resp);
  }

  async queryOne<T extends Record<string, unknown> = Record<string, unknown>>(
    sql: string,
    params?: SqlParamValue[],
  ): Promise<T | null> {
    const rows = await this.query<T>(sql, params);
    return rows.length > 0 ? rows[0] : null;
  }

  async batch(statements: SqlStatementInput[], atomic = true): Promise<{ totalRowsAffected: number }> {
    this.assertWritable("batch");
    const resp = await unaryCall<any>(
      this.relClient,
      "BatchExec",
      {
        db_name: this.dbName,
        atomic,
        auto_create: this.autoCreate,
        statements: statements.map((s) => ({ sql: s.sql, params: encodeParams(s.params) })),
      },
      this.buildSqlMeta(),
      this.root.timeoutMs(),
    );
    return { totalRowsAffected: Number(resp.total_rows_affected ?? 0) };
  }

  /**
   * 交互式事务上下文包装：正常返回自动 Commit，异常自动 Rollback 并释放全部关联 Xact Lock。
   */
  async withTransaction<T>(options: TxOptions, fn: (tx: OnnTxClient) => Promise<T>): Promise<T> {
    this.assertWritable("withTransaction");
    const begin = await unaryCall<any>(
      this.relClient,
      "BeginTx",
      {
        db_name: this.dbName,
        mode: options.mode ?? "READ_WRITE",
        idle_timeout_ms: options.idleTimeoutMs ?? 30_000,
        max_lifetime_ms: options.maxLifetimeMs ?? 300_000,
        auto_create: options.autoCreate ?? this.autoCreate,
      },
      this.buildSqlMeta(),
      this.root.timeoutMs(),
    );
    const tx = new OnnTxClient(this.root, this.dbName, begin.tx_id, this.relClient, this.lockClient);
    try {
      const result = await fn(tx);
      await unaryCall(this.relClient, "CommitTx", { tx_id: begin.tx_id }, this.buildSqlMeta(), this.root.timeoutMs());
      return result;
    } catch (err) {
      try {
        await unaryCall(this.relClient, "RollbackTx", { tx_id: begin.tx_id }, this.buildSqlMeta(), this.root.timeoutMs());
      } catch {
        // 忽略回滚次生错误，保留原始业务异常
      }
      throw err;
    }
  }
}

export class OnnTxClient {
  constructor(
    private readonly root: OnnClient,
    private readonly dbName: string,
    public readonly txId: string,
    private readonly relClient: any,
    private readonly lockClient: any,
  ) {}

  async exec(sql: string, params?: SqlParamValue[]): Promise<SqlExecResult> {
    const resp = await unaryCall<any>(
      this.relClient,
      "Exec",
      { db_name: this.dbName, tx_id: this.txId, sql, params: encodeParams(params) },
      this.root.buildMetadata(),
      this.root.timeoutMs(),
    );
    return {
      rowsAffected: Number(resp.rows_affected ?? 0),
      lastInsertRowId: Number(resp.last_insert_rowid ?? 0),
    };
  }

  async query<T extends Record<string, unknown> = Record<string, unknown>>(
    sql: string,
    params?: SqlParamValue[],
  ): Promise<T[]> {
    const resp = await unaryCall<any>(
      this.relClient,
      "Query",
      { db_name: this.dbName, tx_id: this.txId, sql, params: encodeParams(params) },
      this.root.buildMetadata(),
      this.root.timeoutMs(),
    );
    return decodeRows<T>(resp);
  }

  async queryOne<T extends Record<string, unknown> = Record<string, unknown>>(
    sql: string,
    params?: SqlParamValue[],
  ): Promise<T | null> {
    const rows = await this.query<T>(sql, params);
    return rows.length > 0 ? rows[0] : null;
  }

  /** 在当前事务内获取事务绑定锁（等价于 pg_advisory_xact_lock），事务结束自动释放。 */
  async acquireXactLock(
    key: string,
    opts?: { namespace?: string; waitTimeoutMs?: number },
  ): Promise<LockLease> {
    const waitMs = opts?.waitTimeoutMs ?? 10_000;
    const resp = await unaryCall<any>(
      this.lockClient,
      "AcquireXactLock",
      {
        tx_id: this.txId,
        namespace: opts?.namespace ?? this.dbName,
        key,
        wait_timeout_ms: waitMs,
      },
      this.root.buildMetadata(),
      Math.max(this.root.timeoutMs(), waitMs + 5_000),
    );
    if (!resp.acquired) {
      throw new Error(`Failed to acquire xact lock ${key}, held by ${resp.current_owner}`);
    }
    return {
      namespace: resp.namespace,
      key: resp.key,
      owner: resp.owner,
      fencingToken: String(resp.fencing_token),
      expiresUnixMs: Number(resp.expires_unix_ms ?? 0),
    };
  }
}

export class OnnLockClient {
  constructor(
    private readonly root: OnnClient,
    private readonly namespace: string,
    private readonly lockClient: any,
  ) {}

  async tryAcquire(key: string, owner: string, ttlMs = 30_000): Promise<{ acquired: boolean; lease?: LockLease; currentOwner?: string }> {
    const resp = await unaryCall<any>(
      this.lockClient,
      "TryAcquire",
      { namespace: this.namespace, key, owner, ttl_ms: ttlMs },
      this.root.buildMetadata(),
      this.root.timeoutMs(),
    );
    if (!resp.acquired) {
      return { acquired: false, currentOwner: resp.current_owner };
    }
    return {
      acquired: true,
      lease: {
        namespace: resp.namespace,
        key: resp.key,
        owner: resp.owner,
        fencingToken: String(resp.fencing_token),
        expiresUnixMs: Number(resp.expires_unix_ms ?? 0),
      },
    };
  }

  async acquire(key: string, owner: string, ttlMs = 30_000, waitTimeoutMs = 10_000): Promise<LockLease | null> {
    const resp = await unaryCall<any>(
      this.lockClient,
      "Acquire",
      { namespace: this.namespace, key, owner, ttl_ms: ttlMs, wait_timeout_ms: waitTimeoutMs },
      this.root.buildMetadata(),
      Math.max(this.root.timeoutMs(), waitTimeoutMs + 5_000),
    );
    if (!resp.acquired) {
      return null;
    }
    return {
      namespace: resp.namespace,
      key: resp.key,
      owner: resp.owner,
      fencingToken: String(resp.fencing_token),
      expiresUnixMs: Number(resp.expires_unix_ms ?? 0),
    };
  }

  async renew(lease: LockLease, ttlMs = 30_000): Promise<boolean> {
    const resp = await unaryCall<any>(
      this.lockClient,
      "Renew",
      {
        namespace: lease.namespace,
        key: lease.key,
        owner: lease.owner,
        fencing_token: lease.fencingToken,
        ttl_ms: ttlMs,
      },
      this.root.buildMetadata(),
      this.root.timeoutMs(),
    );
    return Boolean(resp.renewed);
  }

  async release(lease: LockLease): Promise<boolean> {
    const resp = await unaryCall<any>(
      this.lockClient,
      "Release",
      {
        namespace: lease.namespace,
        key: lease.key,
        owner: lease.owner,
        fencing_token: lease.fencingToken,
      },
      this.root.buildMetadata(),
      this.root.timeoutMs(),
    );
    return Boolean(resp.released);
  }

  /** 带自动后台心跳续租的互斥锁语法糖，确保退出时安全释放。 */
  async withLock<T>(key: string, opts: WithLockOptions, fn: (lease: LockLease) => Promise<T>): Promise<T> {
    const ttlMs = opts.ttlMs ?? 30_000;
    const waitMs = opts.waitTimeoutMs ?? 10_000;
    const owner = opts.owner ?? `ts-${crypto.randomUUID()}`;
    const lease = await this.acquire(key, owner, ttlMs, waitMs);
    if (!lease) {
      throw new Error(`Timeout acquiring lock ${this.namespace}/${key}`);
    }
    let timer: ReturnType<typeof setInterval> | null = null;
    if (opts.autoRenew !== false) {
      const intervalMs = Math.max(200, Math.floor(ttlMs / 3));
      timer = setInterval(() => {
        void this.renew(lease, ttlMs).catch(() => {});
      }, intervalMs);
      timer.unref?.();
    }
    try {
      return await fn(lease);
    } finally {
      if (timer) {
        clearInterval(timer);
      }
      await this.release(lease).catch(() => {});
    }
  }
}

export class OnnSandboxClient {
  constructor(
    private readonly root: OnnClient,
    public readonly domainId: string,
    private readonly sandboxClient: any,
  ) {}

  private static toInfo(pb: any): SandboxInfo {
    return {
      sandboxId: pb.sandbox_id,
      domainId: pb.domain_id,
      description: pb.description ?? "",
      baseEtag: pb.base_etag ?? "",
      status: pb.status ?? "",
      createdUnixMs: Number(pb.created_unix_ms ?? 0),
      expiresUnixMs: Number(pb.expires_unix_ms ?? 0),
      mutatedInstances: Number(pb.mutated_instances ?? 0),
      mutatedEdges: Number(pb.mutated_edges ?? 0),
    };
  }

  async create(opts?: { description?: string; ttlMs?: number }): Promise<SandboxInfo> {
    const resp = await unaryCall<any>(
      this.sandboxClient,
      "CreateSandbox",
      { description: opts?.description ?? "", ttl_ms: opts?.ttlMs ?? 0 },
      this.root.buildMetadata(this.domainId),
      this.root.timeoutMs(),
    );
    return OnnSandboxClient.toInfo(resp);
  }

  async get(sandboxId: string): Promise<SandboxInfo> {
    const resp = await unaryCall<any>(
      this.sandboxClient,
      "GetSandbox",
      { sandbox_id: sandboxId },
      this.root.buildMetadata(this.domainId),
      this.root.timeoutMs(),
    );
    return OnnSandboxClient.toInfo(resp);
  }

  async list(): Promise<SandboxInfo[]> {
    const resp = await unaryCall<any>(
      this.sandboxClient,
      "ListSandboxes",
      {},
      this.root.buildMetadata(this.domainId),
      this.root.timeoutMs(),
    );
    return (resp.sandboxes ?? []).map(OnnSandboxClient.toInfo);
  }

  async diff(sandboxId: string): Promise<{ diff: Record<string, unknown>; hasConflicts: boolean }> {
    const resp = await unaryCall<any>(
      this.sandboxClient,
      "DiffSandbox",
      { sandbox_id: sandboxId },
      this.root.buildMetadata(this.domainId),
      this.root.timeoutMs(),
    );
    const raw = Buffer.isBuffer(resp.diff_json) ? resp.diff_json.toString("utf8") : String(resp.diff_json ?? "{}");
    return {
      diff: JSON.parse(raw || "{}"),
      hasConflicts: Boolean(resp.has_conflicts),
    };
  }

  async commit(
    sandboxId: string,
    opts?: { conflictPolicy?: "fail_on_conflict" | "overwrite"; idempotencyKey?: string },
  ): Promise<SandboxCommitResult> {
    const resp = await unaryCall<any>(
      this.sandboxClient,
      "CommitSandbox",
      {
        sandbox_id: sandboxId,
        conflict_policy: opts?.conflictPolicy ?? "fail_on_conflict",
        idempotency_key: opts?.idempotencyKey ?? "",
      },
      this.root.buildMetadata(this.domainId),
      this.root.timeoutMs(),
    );
    return {
      committed: Boolean(resp.committed),
      newDomainEtag: resp.new_domain_etag ?? "",
      mergedObjects: Number(resp.merged_objects ?? 0),
      mergedEdges: Number(resp.merged_edges ?? 0),
    };
  }

  async discard(sandboxId: string): Promise<boolean> {
    const resp = await unaryCall<any>(
      this.sandboxClient,
      "DiscardSandbox",
      { sandbox_id: sandboxId },
      this.root.buildMetadata(this.domainId),
      this.root.timeoutMs(),
    );
    return Boolean(resp.discarded);
  }
}

export class OnnDomainClient {
  constructor(
    private readonly root: OnnClient,
    public readonly domainId: string,
    private readonly vecClient: any,
    private readonly ontClient: any,
    private readonly sandboxClient: any,
    private readonly blobClient: any,
    public readonly sandboxId?: string,
  ) {}

  /** 派生绑定到指定 CoW 动作沙箱（x-oms-sandbox）的域客户端。 */
  withSandbox(sandboxId: string): OnnDomainClient {
    return new OnnDomainClient(
      this.root,
      this.domainId,
      this.vecClient,
      this.ontClient,
      this.sandboxClient,
      this.blobClient,
      sandboxId,
    );
  }

  /** 获取当前域的 CoW 动作沙箱生命周期客户端（v17.0.1 REQ-SBX-01 ~ 04）。 */
  sandboxes(): OnnSandboxClient {
    return new OnnSandboxClient(this.root, this.domainId, this.sandboxClient);
  }

  /** 获取当前域的 CAS 媒体流客户端（v17.0.3 REQ-BLOB-01 ~ 03）。 */
  blobs(): OnnBlobClient {
    return new OnnBlobClient(this.root, this.domainId, this.blobClient);
  }

  private domainMeta(): grpc.Metadata {
    return this.root.buildMetadata(this.domainId, this.sandboxId);
  }

  async upsertClass(classDef: Record<string, unknown>): Promise<void> {
    await unaryCall(
      this.ontClient,
      "UpsertClass",
      { json_body: Buffer.from(JSON.stringify(classDef), "utf8") },
      this.domainMeta(),
      this.root.timeoutMs(),
    );
  }

  async upsertInstance(
    classPath: string,
    id: string,
    attributes: Record<string, unknown>,
    vectorAttrs?: Record<string, Float32Array | number[]>,
  ): Promise<void> {
    const vecMap: Record<string, { values: number[] }> = {};
    if (vectorAttrs) {
      for (const [k, arr] of Object.entries(vectorAttrs)) {
        vecMap[k] = { values: Array.from(arr) };
      }
    }
    await unaryCall(
      this.ontClient,
      "UpsertInstance",
      {
        class_path: classPath,
        id,
        attributes_json: Buffer.from(JSON.stringify(attributes), "utf8"),
        vector_attrs: vecMap,
      },
      this.domainMeta(),
      this.root.timeoutMs(),
    );
  }

  async deleteInstance(classPath: string, id: string): Promise<boolean> {
    const resp = await unaryCall<any>(
      this.ontClient,
      "DeleteInstance",
      { class_path: classPath, id },
      this.domainMeta(),
      this.root.timeoutMs(),
    );
    return Boolean(resp.deleted);
  }

  async upsertEdge(
    relationPath: string,
    fromId: string,
    toId: string,
    attributes?: Record<string, unknown>,
  ): Promise<boolean> {
    const resp = await unaryCall<any>(
      this.ontClient,
      "UpsertEdge",
      {
        relation_path: relationPath,
        from_id: fromId,
        to_id: toId,
        attributes_json: attributes ? Buffer.from(JSON.stringify(attributes), "utf8") : Buffer.alloc(0),
      },
      this.domainMeta(),
      this.root.timeoutMs(),
    );
    return Boolean(resp.ok);
  }

  async deleteEdge(relationPath: string, fromId: string, toId: string): Promise<boolean> {
    const resp = await unaryCall<any>(
      this.ontClient,
      "DeleteEdge",
      { relation_path: relationPath, from_id: fromId, to_id: toId },
      this.domainMeta(),
      this.root.timeoutMs(),
    );
    return Boolean(resp.deleted);
  }

  async executeQuery<T = Record<string, unknown>>(queryOrPipeline: Record<string, unknown>): Promise<T> {
    const resp = await unaryCall<any>(
      this.ontClient,
      "ExecuteQuery",
      { json_body: Buffer.from(JSON.stringify(queryOrPipeline), "utf8") },
      this.domainMeta(),
      this.root.timeoutMs(),
    );
    const raw = Buffer.isBuffer(resp.json_body) ? resp.json_body.toString("utf8") : String(resp.json_body ?? "{}");
    return JSON.parse(raw || "{}") as T;
  }

  async vectorSearch(params: VectorSearchOptions): Promise<VectorHit[]> {
    const whereJson =
      typeof params.where === "string"
        ? params.where
        : params.where && params.where.length > 0
          ? JSON.stringify(params.where)
          : "";
    const whereLogicJson =
      typeof params.whereLogic === "string"
        ? params.whereLogic
        : params.whereLogic
          ? JSON.stringify(params.whereLogic)
          : "";
    const resp = await unaryCall<any>(
      this.vecClient,
      "Search",
      {
        class_path: params.classPath,
        vector_attr: params.vectorAttr,
        query_vector: params.queryVector ? Array.from(params.queryVector) : [],
        query_text: params.queryText ?? "",
        top_k: params.topK ?? 10,
        ef_search: params.efSearch ?? 0,
        metric: params.metric ?? "",
        has_score_threshold: params.scoreThreshold !== undefined,
        score_threshold: params.scoreThreshold ?? 0,
        has_max_distance: params.maxDistance !== undefined,
        max_distance: params.maxDistance ?? 0,
        where_json: whereJson,
        where_logic_json: whereLogicJson,
        select_attrs: params.selectAttrs ?? [],
        namespace: params.namespace ?? "",
        evaluate_recall: params.evaluateRecall ?? false,
        graph_scope: params.graphScope
          ? {
              candidate_ids: params.graphScope.candidateIds ?? [],
              inline_pipeline_json: params.graphScope.inlinePipeline
                ? Buffer.from(
                    typeof params.graphScope.inlinePipeline === "string"
                      ? params.graphScope.inlinePipeline
                      : JSON.stringify(params.graphScope.inlinePipeline),
                    "utf8",
                  )
                : Buffer.alloc(0),
              target_step_variable: params.graphScope.targetStepVariable ?? "",
            }
          : undefined,
        hybrid_keyword_query: params.hybridKeywordQuery ?? "",
        hybrid_rrf_k: params.hybridRrfK ?? 0,
        hybrid_fields: params.hybridFields ?? [],
        hybrid_keyword_weight: params.hybridKeywordWeight ?? 0,
      },
      this.domainMeta(),
      this.root.timeoutMs(),
    );
    return (resp.hits ?? []).map((h: any) => ({
      id: h.id,
      classPath: h.class_path,
      sourceTag: h.source_tag,
      distance: Number(h.distance),
      score: Number(h.score),
      metric: h.metric,
      attributesJson: h.attributes_json,
      snippet: h.snippet,
      namespace: h.namespace,
    }));
  }

  /** 创建或更新本体多态接口（REQ-GRAPH-02） */
  async upsertInterface(iface: Record<string, unknown>): Promise<Record<string, unknown>> {
    const resp = await unaryCall<any>(
      this.ontClient,
      "UpsertInterface",
      { json_body: Buffer.from(JSON.stringify(iface), "utf8") },
      this.domainMeta(),
      this.root.timeoutMs(),
    );
    return resp.json_body && resp.json_body.length > 0 ? JSON.parse(resp.json_body.toString("utf8")) : {};
  }

  /** 按路径获取本体多态接口及实现类列表（REQ-GRAPH-02） */
  async getInterface(interfacePath: string): Promise<Record<string, unknown>> {
    const resp = await unaryCall<any>(
      this.ontClient,
      "GetInterface",
      { interface_path: interfacePath },
      this.domainMeta(),
      this.root.timeoutMs(),
    );
    return resp.json_body && resp.json_body.length > 0 ? JSON.parse(resp.json_body.toString("utf8")) : {};
  }

  /** 列出当前域内全部已注册的多态接口（REQ-GRAPH-02） */
  async listInterfaces(): Promise<Record<string, unknown>> {
    const resp = await unaryCall<any>(
      this.ontClient,
      "ListInterfaces",
      {},
      this.domainMeta(),
      this.root.timeoutMs(),
    );
    return resp.json_body && resp.json_body.length > 0 ? JSON.parse(resp.json_body.toString("utf8")) : {};
  }

  /** 删除本体多态接口（默认在用保护，REQ-GRAPH-02） */
  async deleteInterface(interfacePath: string, force = false): Promise<boolean> {
    const resp = await unaryCall<any>(
      this.ontClient,
      "DeleteInterface",
      { interface_path: interfacePath, force },
      this.domainMeta(),
      this.root.timeoutMs(),
    );
    return Boolean(resp.deleted);
  }

  /** 单次提取上下游 1..16 跳影响域闭包子图（REQ-GRAPH-03，支持沙箱视图） */
  async impactClosure(req: Record<string, unknown>): Promise<Record<string, unknown>> {
    const resp = await unaryCall<any>(
      this.ontClient,
      "ImpactClosure",
      { json_body: Buffer.from(JSON.stringify(req), "utf8") },
      this.domainMeta(),
      this.root.timeoutMs(),
    );
    return resp.json_body && resp.json_body.length > 0 ? JSON.parse(resp.json_body.toString("utf8")) : {};
  }

  async multiVectorSearch(params: MultiVectorSearchOptions): Promise<VectorHit[]> {
    const targets = params.targets.map((t) => ({
      source_tag: t.sourceTag ?? "",
      class_path: t.classPath,
      vector_attr: t.vectorAttr,
      where_json: typeof t.where === "string" ? t.where : t.where && t.where.length > 0 ? JSON.stringify(t.where) : "",
      where_logic_json:
        typeof t.whereLogic === "string" ? t.whereLogic : t.whereLogic ? JSON.stringify(t.whereLogic) : "",
      select_attrs: t.selectAttrs ?? [],
      boost: t.boost ?? 1.0,
    }));
    const resp = await unaryCall<any>(
      this.vecClient,
      "MultiSearch",
      {
        query_vector: params.queryVector ? Array.from(params.queryVector) : [],
        query_text: params.queryText ?? "",
        top_k: params.topK ?? 10,
        ef_search: params.efSearch ?? 0,
        metric: params.metric ?? "",
        has_score_threshold: params.scoreThreshold !== undefined,
        score_threshold: params.scoreThreshold ?? 0,
        has_max_distance: params.maxDistance !== undefined,
        max_distance: params.maxDistance ?? 0,
        targets,
        hybrid_keyword_query: (params as any).hybridKeywordQuery ?? "",
        hybrid_rrf_k: (params as any).hybridRrfK ?? 0,
        hybrid_keyword_weight: (params as any).hybridKeywordWeight ?? 0,
      },
      this.domainMeta(),
      this.root.timeoutMs(),
    );
    return (resp.hits ?? []).map((h: any) => ({
      id: h.id,
      classPath: h.class_path,
      sourceTag: h.source_tag,
      distance: Number(h.distance),
      score: Number(h.score),
      metric: h.metric,
      attributesJson: h.attributes_json,
      snippet: h.snippet,
      namespace: h.namespace,
    }));
  }

  async clearVectors(classPath: string, vectorAttr = ""): Promise<{ clearedInstances: number; clearedIndexes: number }> {
    const resp = await unaryCall<any>(
      this.vecClient,
      "ClearVectors",
      { class_path: classPath, vector_attr: vectorAttr },
      this.domainMeta(),
      this.root.timeoutMs(),
    );
    return {
      clearedInstances: Number(resp.cleared_instances ?? 0),
      clearedIndexes: Number(resp.cleared_indexes ?? 0),
    };
  }

  async batchFillVectors(params: {
    classPath: string;
    vectorAttr: string;
    metric?: DistanceMetric;
    items: FillVectorItemInput[];
  }): Promise<{ updated: number; failed: number; errors: string[] }> {
    const resp = await unaryCall<any>(
      this.vecClient,
      "BatchFillVectors",
      {
        class_path: params.classPath,
        vector_attr: params.vectorAttr,
        metric: params.metric ?? "",
        items: params.items.map((it) => ({
          id: it.id,
          vector: Array.from(it.vector),
          extra_attrs_json: it.extraAttrs ? JSON.stringify(it.extraAttrs) : "",
        })),
      },
      this.domainMeta(),
      this.root.timeoutMs(),
    );
    return {
      updated: Number(resp.updated ?? 0),
      failed: Number(resp.failed ?? 0),
      errors: resp.errors ?? [],
    };
  }
}

/** 按业务域隔离的流式 CAS 媒体客户端（v17.0.3 REQ-BLOB-01 ~ 03）。 */
export class OnnBlobClient {
  constructor(
    private readonly root: OnnClient,
    public readonly domainId: string,
    private readonly blobClient: any,
  ) {}

  /** 流式上传媒体数据（支持 Node Readable / AsyncIterable<Uint8Array>，恒定低内存）。 */
  async putStream(source: AsyncIterable<Uint8Array | Buffer>, opts: import("./types.js").PutBlobOptions = {}): Promise<import("./types.js").BlobMetadata> {
    const md = this.root.buildMetadata(this.domainId);
    return new Promise((resolve, reject) => {
      const call = this.blobClient.PutBlob(md, (err: grpc.ServiceError | null, resp: any) => {
        if (err) {
          reject(OnnError.fromGrpc(err));
          return;
        }
        resolve({
          sha256: resp.sha256,
          sizeBytes: Number(resp.size_bytes ?? 0),
          mediaType: resp.media_type ?? "",
          pinCount: Number(resp.pin_count ?? 0),
          createdUnixMs: Number(resp.created_unix_ms ?? 0),
          filename: resp.filename || undefined,
          deduplicated: Boolean(resp.deduplicated),
        });
      });

      (async () => {
        try {
          let first = true;
          for await (const raw of source) {
            const buf = Buffer.isBuffer(raw) ? raw : Buffer.from(raw);
            const msg: any = { data: buf };
            if (first) {
              msg.filename = opts.filename ?? "";
              msg.media_type = opts.mediaType ?? "";
              msg.pin_ref = opts.pinRef ?? "";
              msg.expected_sha256 = opts.expectedSha256 ?? "";
              first = false;
            }
            if (!call.write(msg)) {
              await new Promise<void>((res) => call.once("drain", res));
            }
          }
          if (first) {
            call.write({
              filename: opts.filename ?? "",
              media_type: opts.mediaType ?? "",
              pin_ref: opts.pinRef ?? "",
              expected_sha256: opts.expectedSha256 ?? "",
              data: Buffer.alloc(0),
            });
          }
          call.end();
        } catch (e) {
          call.destroy(e as Error);
          reject(e);
        }
      })();
    });
  }

  /** 分块流式上传内存 Buffer（默认 256KB/chunk）。 */
  async putBuffer(data: Buffer | Uint8Array, opts: import("./types.js").PutBlobOptions = {}): Promise<import("./types.js").BlobMetadata> {
    const buf = Buffer.isBuffer(data) ? data : Buffer.from(data);
    const chunkSize = opts.chunkSize && opts.chunkSize > 0 ? opts.chunkSize : 256 * 1024;
    async function* gen() {
      for (let off = 0; off < buf.length; off += chunkSize) {
        yield buf.subarray(off, Math.min(off + chunkSize, buf.length));
      }
    }
    return this.putStream(gen(), opts);
  }

  /** 以 AsyncIterable 流式分片下载指定区间（支持大视频零内存堆积）。 */
  async *getStream(sha256: string, opts: import("./types.js").GetBlobOptions = {}): AsyncGenerator<Buffer> {
    const md = this.root.buildMetadata(this.domainId);
    const stream = this.blobClient.GetBlob(
      { sha256, offset: opts.offset ?? 0, length: opts.length ?? 0 },
      md,
    );
    for await (const chunk of stream) {
      if (chunk.data && chunk.data.length > 0) {
        yield Buffer.isBuffer(chunk.data) ? chunk.data : Buffer.from(chunk.data);
      }
    }
  }

  /** 下载指定字节区间为完整 Buffer。 */
  async getBuffer(sha256: string, opts: import("./types.js").GetBlobOptions = {}): Promise<Buffer> {
    const parts: Buffer[] = [];
    for await (const c of this.getStream(sha256, opts)) {
      parts.push(c);
    }
    return Buffer.concat(parts);
  }

  async stat(sha256: string): Promise<import("./types.js").BlobMetadata> {
    const resp = await unaryCall<any>(this.blobClient, "StatBlob", { sha256 }, this.root.buildMetadata(this.domainId), this.root.timeoutMs());
    return {
      sha256: resp.sha256,
      sizeBytes: Number(resp.size_bytes ?? 0),
      mediaType: resp.media_type ?? "",
      pinCount: Number(resp.pin_count ?? 0),
      createdUnixMs: Number(resp.created_unix_ms ?? 0),
      filename: resp.filename || undefined,
      deduplicated: Boolean(resp.deduplicated),
    };
  }

  async pin(sha256: string, pinRef: string): Promise<number> {
    const resp = await unaryCall<any>(this.blobClient, "PinBlob", { sha256, pin_ref: pinRef }, this.root.buildMetadata(this.domainId), this.root.timeoutMs());
    return Number(resp.pin_count ?? 0);
  }

  async unpin(sha256: string, pinRef: string): Promise<number> {
    const resp = await unaryCall<any>(this.blobClient, "UnpinBlob", { sha256, pin_ref: pinRef }, this.root.buildMetadata(this.domainId), this.root.timeoutMs());
    return Number(resp.pin_count ?? 0);
  }

  async signUrl(sha256: string, opts: { ttlSeconds?: number; dispositionFilename?: string } = {}): Promise<import("./types.js").SignedBlobUrl> {
    const resp = await unaryCall<any>(
      this.blobClient,
      "SignBlobUrl",
      {
        sha256,
        ttl_seconds: opts.ttlSeconds ?? 3600,
        disposition_filename: opts.dispositionFilename ?? "",
      },
      this.root.buildMetadata(this.domainId),
      this.root.timeoutMs(),
    );
    return {
      relativeUrl: resp.relative_url,
      expiresUnixMs: Number(resp.expires_unix_ms ?? 0),
      token: resp.token,
    };
  }
}
