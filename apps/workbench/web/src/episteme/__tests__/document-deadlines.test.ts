import { expect, it } from "vitest";
import { documentDeadlines } from "../document-deadlines";

it("keeps expired validity actionable after the next review date is moved forward", () => {
  const now = Date.parse("2026-12-14T00:00:00Z");
  const document = { state: "active", review_at: "2026-12-10T00:00:00Z", effective_to: "2026-12-01T00:00:00Z" };
  expect(documentDeadlines(document, now).map(entry => entry.kind)).toEqual(["review", "expiry"]);
  expect(documentDeadlines({ ...document, review_at: "2027-01-01T00:00:00Z" }, now).map(entry => entry.kind)).toEqual(["expiry"]);
  expect(documentDeadlines({ ...document, state: "offline" }, now)).toEqual([]);
});
