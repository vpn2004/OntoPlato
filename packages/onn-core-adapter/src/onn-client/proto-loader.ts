import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";
import * as grpc from "@grpc/grpc-js";
import * as protoLoader from "@grpc/proto-loader";

export interface LoadedOnnProto {
  SystemService: grpc.ServiceClientConstructor;
  NamespaceService: grpc.ServiceClientConstructor;
  VectorService: grpc.ServiceClientConstructor;
  OntologyService: grpc.ServiceClientConstructor;
  RelationalService: grpc.ServiceClientConstructor;
  LockService: grpc.ServiceClientConstructor;
  SandboxService: grpc.ServiceClientConstructor;
  BlobService: grpc.ServiceClientConstructor;
}

let cachedProto: LoadedOnnProto | null = null;

function resolveDefaultProtoPath(): string {
  const here = path.dirname(fileURLToPath(import.meta.url));
  const candidates = [
    path.resolve(here, "../../proto/onn/v1/onn.proto"), // self-contained inside @ontomato/onn-core-adapter
    path.resolve(here, "../proto/onn/v1/onn.proto"),
    path.resolve(here, "../../../proto/onn/v1/onn.proto"),
    path.resolve(here, "../../../../proto/onn/v1/onn.proto"),
    path.resolve(process.cwd(), "proto/onn/v1/onn.proto"),
    path.resolve(process.cwd(), "../../proto/onn/v1/onn.proto"),
  ];
  for (const c of candidates) {
    if (fs.existsSync(c)) {
      return c;
    }
  }
  throw new Error(`Cannot locate onn.proto; tried: ${candidates.join(", ")}`);
}

export function loadOnnProto(customPath?: string): LoadedOnnProto {
  if (!customPath && cachedProto) {
    return cachedProto;
  }
  const protoPath = customPath || resolveDefaultProtoPath();
  const packageDef = protoLoader.loadSync(protoPath, {
    keepCase: true,
    longs: String,
    enums: String,
    defaults: true,
    oneofs: true,
    bytes: Buffer,
  });
  const root = grpc.loadPackageDefinition(packageDef) as any;
  const v1 = root.onn.v1;
  const loaded: LoadedOnnProto = {
    SystemService: v1.SystemService,
    NamespaceService: v1.NamespaceService,
    VectorService: v1.VectorService,
    OntologyService: v1.OntologyService,
    RelationalService: v1.RelationalService,
    LockService: v1.LockService,
    SandboxService: v1.SandboxService,
    BlobService: v1.BlobService,
  };
  if (!customPath) {
    cachedProto = loaded;
  }
  return loaded;
}
