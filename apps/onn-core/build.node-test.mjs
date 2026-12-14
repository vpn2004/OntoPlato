import assert from "node:assert/strict";
import { mkdtempSync, mkdirSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import test from "node:test";
import { parseBuildArgs, resolveBinaryPaths, sha256OfFile, verifySha256Sums } from "./build.mjs";

test("resolveBinaryPaths finds arch-specific and flat pre-compiled binaries", () => {
  const dir = mkdtempSync(join(tmpdir(), "onn-core-build-test-"));
  try {
    mkdirSync(join(dir, "linux-amd64"), { recursive: true });
    writeFileSync(join(dir, "linux-amd64", "oms"), "fake-oms-amd64");
    writeFileSync(join(dir, "linux-amd64", "onnctl"), "fake-onnctl-amd64");

    const resolved = resolveBinaryPaths(dir, "amd64");
    assert.equal(resolved.omsPath, join(dir, "linux-amd64", "oms"));
    assert.equal(resolved.onnctlPath, join(dir, "linux-amd64", "onnctl"));

    const flatDir = mkdtempSync(join(tmpdir(), "onn-core-build-flat-"));
    try {
      writeFileSync(join(flatDir, "oms"), "fake-oms-flat");
      const flat = resolveBinaryPaths(flatDir, "arm64");
      assert.equal(flat.omsPath, join(flatDir, "oms"));
      assert.equal(flat.onnctlPath, null);
    } finally {
      rmSync(flatDir, { recursive: true, force: true });
    }
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});

test("verifySha256Sums accepts matching digests and rejects tampered binaries", () => {
  const dir = mkdtempSync(join(tmpdir(), "onn-core-sha-test-"));
  try {
    const omsPath = join(dir, "oms");
    writeFileSync(omsPath, "binary-payload-v16.0.1");
    const goodHash = sha256OfFile(omsPath);
    const sumsPath = join(dir, "SHA256SUMS");
    writeFileSync(sumsPath, `${goodHash}  oms\n`);

    assert.doesNotThrow(() => verifySha256Sums(sumsPath, [{ name: "oms", filePath: omsPath }]));

    writeFileSync(sumsPath, `${"0".repeat(64)}  oms\n`);
    assert.throws(
      () => verifySha256Sums(sumsPath, [{ name: "oms", filePath: omsPath }]),
      /SHA256 mismatch for oms/,
    );
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});

test("parseBuildArgs respects CLI flags and environment defaults", () => {
  const parsed = parseBuildArgs(
    ["--arch", "amd64", "--bin-dir", "/tmp/onn-bin", "--version", "v16.0.1", "--export-tar", "dist/onn.tar"],
    {},
  );
  assert.equal(parsed.arch, "amd64");
  assert.equal(parsed.binDir, "/tmp/onn-bin");
  assert.equal(parsed.version, "v16.0.1");
  assert.equal(parsed.primaryTag, "ontoplato-onn-core:v16.0.1-amd64");
  assert.equal(parsed.exportTar, "dist/onn.tar");
});
