import type { ComputedRef, InjectionKey } from "vue";
import type { KnowledgeCitation } from "@ontomato/contracts/episteme";

export interface NumberedCitation { source: KnowledgeCitation; number: number }
export const answerCitationsKey: InjectionKey<{
  items: ComputedRef<ReadonlyMap<string, NumberedCitation>>;
  open: (source: KnowledgeCitation) => void;
}> = Symbol("answer-citations");
