import { expect, it } from "vitest";
import { sourcePassages } from "../source-passages";
it("removes only overlapping source text without changing stored citation passages", () => {
  const source = "abcdefghijkl";
  const passages = [
    { id: "a", text: source.slice(0, 8), location: JSON.stringify({ kind: "text", start: 0, end: 8 }) },
    { id: "b", text: source.slice(5), location: JSON.stringify({ kind: "text", start: 5, end: 12 }) },
  ];
  expect(sourcePassages(passages).map(item => item.text).join("")).toBe(source);
  expect(passages[1].text).toBe("fghijkl");
});
