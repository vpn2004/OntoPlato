<script setup lang="ts">
import { Check, Flag, ThumbsUp } from "lucide-vue-next";
import { useEpistemeText } from "./text";
import { useKnowledgeLabels } from "./knowledge-links";

defineProps<{ disabled?: boolean; received?: boolean; kind?: "helpful" | "correction" }>();
const emit = defineEmits<{ feedback: [helpful: boolean] }>();
const t = useEpistemeText(), { text } = useKnowledgeLabels();
</script>

<template>
  <div class="knowledge-feedback-actions">
    <span v-if="received" class="feedback-received" role="status"><Check :size="14" aria-hidden="true" />{{ kind === 'helpful' ? text('已评价有帮助', 'Marked helpful') : t('feedbackSubmitted') }}</span>
    <template v-else>
      <button type="button" class="answer-action" :disabled="disabled" :aria-label="t('helpful')" @click="emit('feedback', true)"><ThumbsUp :size="14" aria-hidden="true" />{{ t('helpful') }}</button>
      <button type="button" class="answer-action" :disabled="disabled" :aria-label="t('sendFeedback')" @click="emit('feedback', false)"><Flag :size="14" aria-hidden="true" />{{ text('纠错', 'Report') }}</button>
    </template>
  </div>
</template>

<style scoped>
.knowledge-feedback-actions { display: flex; align-items: center; flex-wrap: wrap; gap: 2px; }
.answer-action, .feedback-received { display: inline-flex; align-items: center; gap: 5px; min-height: 28px; padding: 4px 7px; font: inherit; font-size: var(--text-xs); }
.answer-action { border: 0; border-radius: var(--radius-sm); background: transparent; color: var(--el-text-color-secondary); cursor: pointer; }
.answer-action:hover:not(:disabled) { color: var(--el-text-color-primary); background: var(--el-fill-color-light); }
.answer-action:focus-visible { outline: 2px solid var(--el-color-primary); outline-offset: 2px; }
.answer-action:disabled { opacity: .5; cursor: wait; }
.feedback-received { color: var(--el-color-success); }
svg { flex-shrink: 0; }
</style>
