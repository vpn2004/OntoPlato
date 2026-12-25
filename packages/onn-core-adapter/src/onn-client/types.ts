import type { ServiceError } from "@grpc/grpc-js";

export type DistanceMetric = "cosine" | "l2" | "ip";

export interface OnnClientOptions {
  target: string;
  gatewayToken?: string;
  bearerToken?: string;
  defaultTimeoutMs?: number;
  protoPath?: string;
}

export type SqlParamValue =
  | null
  | undefined
  | boolean
  | number
  | bigint
  | string
  | Buffer
  | Uint8Array;

export interface SqlExecResult {
  rowsAffected: number;
  lastInsertRowId: number;
}

export interface SqlStatementInput {
  sql: string;
  params?: SqlParamValue[];
}

export interface TxOptions {
  mode?: "READ_WRITE" | "READ_ONLY";
  idleTimeoutMs?: number;
  maxLifetimeMs?: number;
  autoCreate?: boolean;
}

export interface LockLease {
  namespace: string;
  key: string;
  owner: string;
  fencingToken: string;
  expiresUnixMs: number;
}

export interface WithLockOptions {
  ttlMs?: number;
  waitTimeoutMs?: number;
  owner?: string;
  autoRenew?: boolean;
}

export interface VectorCondition {
  attribute: string;
  operator: string;
  value?: unknown;
}

export interface VectorSearchOptions {
  classPath: string;
  vectorAttr: string;
  queryVector?: Float32Array | number[];
  queryText?: string;
  topK?: number;
  efSearch?: number;
  metric?: DistanceMetric;
  scoreThreshold?: number;
  maxDistance?: number;
  where?: VectorCondition[] | string;
  whereLogic?: Record<string, unknown> | string;
  selectAttrs?: string[];
  namespace?: string;
  evaluateRecall?: boolean;
}

export interface MultiVectorTargetInput {
  sourceTag?: string;
  classPath: string;
  vectorAttr: string;
  where?: VectorCondition[] | string;
  whereLogic?: Record<string, unknown> | string;
  selectAttrs?: string[];
  boost?: number;
}

export interface MultiVectorSearchOptions {
  queryVector?: Float32Array | number[];
  queryText?: string;
  topK?: number;
  efSearch?: number;
  metric?: DistanceMetric;
  scoreThreshold?: number;
  maxDistance?: number;
  targets: MultiVectorTargetInput[];
}

export interface FillVectorItemInput {
  id: string;
  vector: Float32Array | number[];
  extraAttrs?: Record<string, unknown>;
}

export interface VectorHit {
  id: string;
  classPath: string;
  sourceTag: string;
  distance: number;
  score: number;
  metric: string;
  attributesJson: string;
  snippet: string;
  namespace: string;
}

export class OnnError extends Error {
  public readonly code: number;
  public readonly details: string;

  constructor(message: string, code: number, details: string) {
    super(message);
    this.name = "OnnError";
    this.code = code;
    this.details = details;
  }

  static fromGrpc(err: ServiceError): OnnError {
    const details = err.details || err.message || "gRPC error";
    return new OnnError(details, err.code ?? 2, details);
  }
}
