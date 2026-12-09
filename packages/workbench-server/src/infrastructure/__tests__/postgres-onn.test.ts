import { afterEach, describe, expect, it, vi } from "vitest";
import { OnnPgPool } from "@ontomato/onn-core-adapter";

vi.mock("../../i18n", () => ({ tApp: (key: string) => key }));

import { closePostgres, getPostgresPool } from "../postgres";

describe("workbench-server postgres backend switching", () => {
  const prevBackend = process.env.WORKBENCH_STORAGE_BACKEND;
  const prevGlobal = process.env.ONTOMATO_RELATIONAL_BACKEND;
  const prevTarget = process.env.ONN_CORE_GRPC_TARGET;

  afterEach(async () => {
    await closePostgres();
    if (prevBackend === undefined) delete process.env.WORKBENCH_STORAGE_BACKEND;
    else process.env.WORKBENCH_STORAGE_BACKEND = prevBackend;
    if (prevGlobal === undefined) delete process.env.ONTOMATO_RELATIONAL_BACKEND;
    else process.env.ONTOMATO_RELATIONAL_BACKEND = prevGlobal;
    if (prevTarget === undefined) delete process.env.ONN_CORE_GRPC_TARGET;
    else process.env.ONN_CORE_GRPC_TARGET = prevTarget;
  });

  it("uses OnnPgPool by default when WORKBENCH_STORAGE_BACKEND is unset or onn-core", () => {
    delete process.env.WORKBENCH_STORAGE_BACKEND;
    delete process.env.ONTOMATO_RELATIONAL_BACKEND;
    process.env.ONN_CORE_GRPC_TARGET = "127.0.0.1:19090";

    const pool = getPostgresPool();
    expect(pool).toBeInstanceOf(OnnPgPool);
  });
});
