/** Keep citation passages intact while displaying overlapping source ranges only once. */
export function sourcePassages<T extends { text: string; location?: unknown }>(passages: readonly T[]): T[] {
  let displayedEnd = 0;
  return passages.map(passage => {
    let location = passage.location;
    if (typeof location === "string") {
      try { location = JSON.parse(location); } catch { return passage; }
    }
    if (!location || typeof location !== "object") return passage;
    const range = location as { kind?: string; start?: number; end?: number };
    if (range.kind !== "text" || typeof range.start !== "number" || typeof range.end !== "number") return passage;
    const overlap = Math.max(0, displayedEnd - range.start);
    displayedEnd = Math.max(displayedEnd, range.end);
    return overlap ? { ...passage, text: passage.text.slice(overlap) } : passage;
  });
}
