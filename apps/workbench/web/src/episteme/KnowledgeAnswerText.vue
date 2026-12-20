<script setup lang="ts">
import { computed, provide } from "vue";
import { MarkdownView } from "@ontomato/foundation-ui/markdown";
import { parseProductMarkdown } from "@ontomato/markdown";
import { randomId } from "@ontomato/contracts/random-id";
import type { KnowledgeCitation } from "@ontomato/contracts/episteme";
import KnowledgeCitationLink from "./KnowledgeCitationLink.vue";
import { answerCitationsKey, type NumberedCitation } from "./answer-citations";
const props = defineProps<{ content: string; citations: NumberedCitation[] }>();
const emit = defineEmits<{ cite: [citation: KnowledgeCitation] }>();
const prefix = `#knowledge-evidence-${randomId()}-`;
const items = computed(() => new Map(props.citations.map(item => [`${prefix}${item.number}`, item])));
provide(answerCitationsKey, { items, open: source => emit("cite", source) });
const nodes = { link: KnowledgeCitationLink };
const content = computed(() => {
  const source = props.content.trimEnd();
  const markers = [...items.value].map(([href, item]) => `[${item.number}](${href})`).join("");
  if (!markers) return source;
  const last = parseProductMarkdown(source).at(-1);
  // Paragraph citations stay on their sentence; structured blocks keep their own layout.
  return source + (last?.type === "paragraph" ? " " : "\n\n") + markers;
});
</script>
<template><MarkdownView class="knowledge-answer-text" :content="content" :nodes="nodes" /></template>
<style scoped>
.knowledge-answer-text { --ms-text-body: var(--text-reading); --ms-leading-body: 1.7; --ms-flow-paragraph-y: var(--spacing-md); --ms-flow-list-y: var(--spacing-md); --ms-flow-list-item-y: var(--spacing-xs); --ms-flow-table-y: var(--spacing-md); --ms-flow-blockquote-y: var(--spacing-md); }
.knowledge-answer-text :deep(.paragraph-node:first-child) { margin-top: 0; }
.knowledge-answer-text :deep(.paragraph-node:last-child) { margin-bottom: 0; }
</style>
