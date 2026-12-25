import { readdirSync, readFileSync, statSync } from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";
import { describe, expect, it } from "vitest";

const here = path.dirname(fileURLToPath(import.meta.url));
const repoRoot = path.resolve(here, "../../..");

function walkFiles(dir: string, ext: string, ignoreSubpaths: string[] = []): string[] {
  const out: string[] = [];
  for (const entry of readdirSync(dir)) {
    const full = path.join(dir, entry);
    const rel = path.relative(repoRoot, full);
    if (ignoreSubpaths.some((skip) => rel.includes(skip))) continue;
    const st = statSync(full);
    if (st.isDirectory()) {
      out.push(...walkFiles(full, ext, ignoreSubpaths));
    } else if (entry.endsWith(ext)) {
      out.push(full);
    }
  }
  return out;
}

describe("SQLite / ONN-Core compatibility static regression guards", () => {
  it("forbids unsafe JDBC casts of Integer/Boolean/Timestamp/UUID on ResultSet/Map rows in Java", () => {
    const javaRoot = path.join(repoRoot, "packages/data-engine-core/src/main/java");
    const files = walkFiles(javaRoot, ".java");
    const unsafeCast =
      /\(\s*(?:java\.sql\.)?(?:Integer|Boolean|Timestamp|UUID|PGobject)\s*\)\s*(?:rs|row|r|map)\.(?:getObject|get)\s*\(/g;

    const violations: string[] = [];
    for (const file of files) {
      const content = readFileSync(file, "utf8");
      const lines = content.split("\n");
      lines.forEach((line, idx) => {
        if (unsafeCast.test(line)) {
          violations.push(`${path.relative(repoRoot, file)}:${idx + 1}: ${line.trim()}`);
        }
        unsafeCast.lastIndex = 0;
      });
    }

    expect(
      violations,
      "Use typed rs.getObject(col, Class) or Number/Instant-safe helpers instead of raw PG JDBC casts",
    ).toEqual([]);
  });

  it("requires explicit OnnCoreSqliteDataSource guards on Java files using data-modifying CTEs", () => {
    const javaRoot = path.join(repoRoot, "packages/data-engine-core/src/main/java");
    const files = walkFiles(javaRoot, ".java");
    const modifyingCte = /\bWITH\s+[a-zA-Z0-9_]+\s+AS\s*\(\s*(?:DELETE|UPDATE|INSERT)\b/i;

    const violations: string[] = [];
    for (const file of files) {
      const content = readFileSync(file, "utf8");
      if (modifyingCte.test(content) && !content.includes("OnnCoreSqliteDataSource")) {
        violations.push(path.relative(repoRoot, file));
      }
    }

    expect(
      violations,
      "SQLite does not support data-modifying CTEs; add an OnnCoreSqliteDataSource branch",
    ).toEqual([]);
  });

  it("requires explicit ONN-Core/SQLite guards on TS files using PG-only SQL constructs (@>, LATERAL, jsonb_array_elements, jsonb_agg, string_agg)", () => {
    const tsRoots = [
      path.join(repoRoot, "packages/agent-runtime/src"),
      path.join(repoRoot, "packages/workbench-server/src"),
      path.join(repoRoot, "apps/praxis/src"),
    ];
    const pgOnlyPattern = /\b(?:LATERAL|jsonb_array_elements|jsonb_agg|string_agg)\b|@>|\bunnest\s*\([^)]+\)[\s\S]{0,120}\bJOIN\b|\b(?:SELECT|USING)\s+unnest\s*\(/i;
    const onnGuardPattern = /\b(?:OnnPgPool|isOnnCore|isOnnClient)\b/;

    const violations: string[] = [];
    for (const root of tsRoots) {
      const files = walkFiles(root, ".ts", ["__tests__", ".test.ts", "postgres-migrations"]);
      for (const file of files) {
        const content = readFileSync(file, "utf8");
        if (pgOnlyPattern.test(content) && !onnGuardPattern.test(content)) {
          violations.push(path.relative(repoRoot, file));
        }
      }
    }

    expect(
      violations,
      "TS files using PG-only SQL constructs must branch cleanly for ONN-Core SQLite (OnnPgPool / isOnnCore / isOnnClient)",
    ).toEqual([]);
  });

  it("requires explicit ONN-Core vector column guards on Java DAOs referencing PG vector columns (knowledge_vector / brief_vector)", () => {
    const daoRoot = path.join(repoRoot, "packages/data-engine-core/src/main/java/io/ontomato/dataengine/dao");
    const files = walkFiles(daoRoot, ".java", ["VectorResourceNaming.java"]);
    const pgVectorCol = /\b(?:knowledge_vector|brief_vector)\b/;
    const onnVectorGuard = /\b(?:isOnnCoreBackend|OnnCoreSqliteDataSource)\b/;

    const violations: string[] = [];
    for (const file of files) {
      const content = readFileSync(file, "utf8");
      if (pgVectorCol.test(content) && !onnVectorGuard.test(content)) {
        violations.push(path.relative(repoRoot, file));
      }
    }

    expect(
      violations,
      "Java DAOs referencing knowledge_vector / brief_vector must branch on isOnnCoreBackend() to use vector_dims on ONN-Core SQLite",
    ).toEqual([]);
  });
});
