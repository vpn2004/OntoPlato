export interface DatedDocument {
  state?: string;
  review_at?: string | null;
  effective_to?: string | null;
}

export function documentDeadlines(document: DatedDocument, now = Date.now()) {
  if (document.state !== "active") return [];
  return ([
    { kind: "review" as const, date: document.review_at },
    { kind: "expiry" as const, date: document.effective_to },
  ]).filter((entry): entry is { kind: "review" | "expiry"; date: string } =>
    typeof entry.date === "string" && Date.parse(entry.date) <= now);
}
