<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from "vue";
import { getUserInfo } from "@ontomato/platform-auth";
import { knowledgeMembers } from "./knowledge-members";
import { useEpistemeText } from "./text";

const model = defineModel<string>({ required: true });
const t = useEpistemeText(), user = getUserInfo();
const options = ref<{ id: string; name: string }[]>([]), selectedName = ref("");
const loading = ref(false), failed = ref(false);
let searchController: AbortController | undefined;
let timer: ReturnType<typeof setTimeout> | undefined;
const currentUserName = String(user?.userName || user?.loginCode || "");
const selectedLabel = computed(() => selectedName.value || (
  model.value === String(user?.userId ?? user?.id ?? "") && currentUserName
    ? currentUserName : t("memberNameUnavailable")
));

watch(model, async (id, _, onCleanup) => {
  selectedName.value = "";
  if (!id) return;
  const controller = new AbortController(); onCleanup(() => controller.abort());
  try {
    const result = await knowledgeMembers({ kind: "member", ids: [id] }, controller.signal);
    if (!controller.signal.aborted) selectedName.value = result.find(item => item.id === id)?.name ?? "";
  } catch { /* Preserve the selected ID when its name cannot be read. */ }
}, { immediate: true });

async function search(keyword = "") {
  searchController?.abort();
  const controller = new AbortController(); searchController = controller;
  loading.value = true; failed.value = false;
  try {
    const result = await knowledgeMembers({ kind: "member", keyword, limit: 30 }, controller.signal);
    if (!controller.signal.aborted) options.value = result;
  } catch {
    if (!controller.signal.aborted) { options.value = []; failed.value = true; }
  } finally { if (!controller.signal.aborted) loading.value = false; }
}
function remoteSearch(keyword: string) {
  if (timer) clearTimeout(timer);
  searchController?.abort();
  timer = setTimeout(() => { void search(keyword); }, 250);
}
onBeforeUnmount(() => { searchController?.abort(); if (timer) clearTimeout(timer); });
</script>

<template>
  <div class="knowledge-member-picker">
    <el-select v-model="model" :value-on-clear="''" :aria-label="t('owner')" filterable remote :remote-method="remoteSearch" :loading="loading" clearable :placeholder="currentUserName || t('chooseOwner')" @visible-change="(open: boolean) => { if (open) search(); }">
      <el-option v-for="item in options" :key="item.id" :value="item.id" :label="item.name" />
      <el-option v-if="model && !options.some(item => item.id === model)" :key="`${model}:${selectedLabel}`" :value="model" :label="selectedLabel" />
    </el-select>
    <span v-if="failed" class="member-error" role="alert">{{ t('memberLoadFailed') }} <button type="button" @click="search()">{{ t('memberRetry') }}</button></span>
  </div>
</template>

<style scoped>
.knowledge-member-picker, .el-select { width: 100%; min-width: 0; }
.member-error { display: block; color: var(--el-color-danger); font-size: var(--text-xs); line-height: var(--leading-base); margin-top: var(--spacing-xs); }
.member-error button { padding: 0; border: 0; background: none; color: var(--el-color-primary); font: inherit; cursor: pointer; }
</style>
