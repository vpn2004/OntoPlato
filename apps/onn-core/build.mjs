// Offline builder for the closed-source ONN-Core runtime container image.
// Packages pre-compiled static binaries (oms + optional onnctl) from a local directory
// without committing proprietary binaries or source code into the OntoPlato repository.
import { createHash } from "node:crypto";
import { chmodSync, cpSync, existsSync, mkdirSync, readFileSync, statSync } from "node:fs";
import { dirname, join, resolve } from "node:path";
import { fileURLToPath } from "node:url";
import {
  docker,
  imageBuildArgs,
  imageCacheArgs,
  parseOptions,
  stagingDirectory,
} from "../../scripts/build-support.mjs";

const root = resolve(dirname(fileURLToPath(import.meta.url)), "../..");

/** Resolves pre-compiled oms (required) and onnctl (optional) binaries for the target arch. */
export function resolveBinaryPaths(binDir, arch) {
  if (!binDir) {
    throw new Error(
      "Missing ONN-Core binary directory. Pass --bin-dir <path> or set ONN_CORE_BIN_DIR=<path> containing pre-compiled oms (and optional onnctl).",
    );
  }
  const absDir = resolve(binDir);
  if (!existsSync(absDir) || !statSync(absDir).isDirectory()) {
    throw new Error(`ONN-Core binary directory does not exist: ${absDir}`);
  }
  const archCandidates = [join(absDir, `linux-${arch}`), join(absDir, arch), absDir];
  const baseDir = archCandidates.find((dir) => existsSync(join(dir, "oms")));
  if (!baseDir) {
    throw new Error(
      `Cannot find pre-compiled 'oms' binary in ${absDir} (checked linux-${arch}/oms, ${arch}/oms, and oms).`,
    );
  }
  const omsPath = join(baseDir, "oms");
  const onnctlCandidate = join(baseDir, "onnctl");
  const onnctlPath = existsSync(onnctlCandidate) ? onnctlCandidate : null;
  const shaFileCandidate = join(baseDir, "SHA256SUMS");
  const sha256File = existsSync(shaFileCandidate)
    ? shaFileCandidate
    : existsSync(join(absDir, "SHA256SUMS"))
      ? join(absDir, "SHA256SUMS")
      : null;
  return { baseDir, omsPath, onnctlPath, sha256File };
}

/** Computes lowercase hex SHA256 digest of a file. */
export function sha256OfFile(filePath) {
  return createHash("sha256").update(readFileSync(filePath)).digest("hex");
}

/** Verifies staged binary files against a standard SHA256SUMS file when provided. */
export function verifySha256Sums(sha256File, files) {
  const lines = readFileSync(sha256File, "utf8")
    .split(/\r?\n/)
    .map((line) => line.trim())
    .filter((line) => line && !line.startsWith("#"));
  const expectedByName = new Map();
  for (const line of lines) {
    const match = /^([0-9a-fA-F]{64})\s+\*?(.+)$/.exec(line);
    if (!match) continue;
    const digest = match[1].toLowerCase();
    const rawName = match[2].trim().replace(/^\.\//, "");
    const baseName = rawName.split("/").at(-1);
    expectedByName.set(rawName, digest);
    if (baseName) expectedByName.set(baseName, digest);
  }
  for (const { name, filePath } of files) {
    const expected = expectedByName.get(name);
    if (!expected) continue;
    const actual = sha256OfFile(filePath);
    if (actual !== expected) {
      throw new Error(`SHA256 mismatch for ${name}: expected ${expected}, got ${actual}`);
    }
  }
}

/** Parses CLI flags and environment defaults for the ONN-Core offline builder. */
export function parseBuildArgs(argv, env = process.env) {
  const opts = parseOptions(argv, {
    "--arch": "value",
    "--bin-dir": "value",
    "--version": "value",
    "--tag": "value",
    "--sha256-file": "value",
    "--export-tar": "value",
  });
  const hostArch = process.arch === "x64" ? "amd64" : process.arch;
  const arch = opts["--arch"] || env.ARCH || hostArch;
  const version = opts["--version"] || env.ONN_CORE_VERSION || "v16.0.1";
  const binDir = opts["--bin-dir"] || env.ONN_CORE_BIN_DIR || "";
  const sha256File = opts["--sha256-file"] || env.ONN_CORE_SHA256_FILE || "";
  const exportTar = opts["--export-tar"] || env.ONN_CORE_EXPORT_TAR || "";
  const primaryTag = opts["--tag"] || env.ONN_CORE_IMAGE || `ontoplato-onn-core:${version}-${arch}`;
  return { arch, version, binDir, sha256File, exportTar, primaryTag };
}

function main() {
  const { arch, version, binDir, sha256File, exportTar, primaryTag } = parseBuildArgs(process.argv.slice(2));
  const resolved = resolveBinaryPaths(binDir, arch);
  const checksumPath = sha256File ? resolve(sha256File) : resolved.sha256File;

  const binaries = [{ name: "oms", filePath: resolved.omsPath }];
  if (resolved.onnctlPath) binaries.push({ name: "onnctl", filePath: resolved.onnctlPath });

  if (checksumPath) {
    verifySha256Sums(checksumPath, binaries);
    console.log(`[onn-core] Verified SHA256 checksums via ${checksumPath}`);
  }

  const context = stagingDirectory(root, "onn-core", arch, "image");
  const binStage = join(context, "bin");
  mkdirSync(binStage, { recursive: true });
  for (const { name, filePath } of binaries) {
    const dest = join(binStage, name);
    cpSync(filePath, dest);
    chmodSync(dest, 0o755);
  }

  const tags = [primaryTag];
  if (primaryTag !== "ontoplato-onn-core:local") {
    tags.push("ontoplato-onn-core:local");
  }

  docker([
    "buildx",
    "build",
    "--provenance=false",
    "--platform",
    `linux/${arch}`,
    ...imageCacheArgs(),
    ...imageBuildArgs(),
    "--load",
    "--label",
    `org.opencontainers.image.title=ontoplato-onn-core`,
    "--label",
    `org.opencontainers.image.version=${version}`,
    "--label",
    `org.opencontainers.image.licenses=Proprietary`,
    ...tags.flatMap((tag) => ["-t", tag]),
    "-f",
    join(root, "apps/onn-core/Dockerfile"),
    context,
  ]);

  if (exportTar) {
    const absTar = resolve(exportTar);
    mkdirSync(dirname(absTar), { recursive: true });
    docker(["save", "-o", absTar, ...tags]);
    console.log(`[onn-core] Exported offline image archive to ${absTar}`);
  }
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  main();
}
