<template>
  <details v-if="groups.length" class="diagnosis">
    <summary>本页异常与重试 · {{ groups.length }} 类</summary>
    <p>各类按任务去重，消息重试可与其他类别重叠。只统计本页，点击编号查看详情。</p>
    <button v-if="partial.length" type="button" :disabled="busy" @click="checkBudget">
      {{ busy ? "核对中…" : "核对部分审查的执行预算" }}
    </button>
    <p v-if="result" role="status">{{ result }}</p>
    <section v-for="group in groups" :key="group.category">
      <strong>{{ group.label }} · {{ group.ids.length }} 项</strong>
      <p>{{ group.advice }}</p>
      <button v-for="id in group.ids" :key="id" type="button" @click="$emit('view', id)">#{{ id }}</button>
    </section>
  </details>
</template>

<script setup lang="ts">
import { computed, onUnmounted, ref, watch } from "vue";
import { fetchReviewExecutionAttempts } from "@/api/reviews";
import type { ReviewTask } from "@/types";
import { currentBudget, diagnose } from "../diagnose";

const props = defineProps<{ tasks: ReviewTask[] }>();
defineEmits<{ view: [id: number] }>();
const budgets = ref(new Set<number>());
const busy = ref(false);
const result = ref("");
const groups = computed(() => diagnose(props.tasks, budgets.value));
const partial = computed(() => props.tasks.filter(t => t.assessmentStatus === "partial" && t.status !== "superseded"));
let controller: AbortController | undefined;
function reset() {
  controller?.abort();
  budgets.value = new Set();
  result.value = "";
  busy.value = false;
}
watch(() => props.tasks, reset, { deep: true, flush: "sync" });
onUnmounted(reset);

async function checkBudget() {
  if (busy.value) return;
  reset();
  busy.value = true;
  controller = new AbortController();
  const { signal } = controller;
  let failed = 0;
  const confirmed = new Set<number>();
  for (const task of partial.value) {
    try {
      const rows = await fetchReviewExecutionAttempts(task.id, { signal });
      if (currentBudget(task.id, rows)) confirmed.add(task.id);
    } catch {
      failed++;
    }
    if (signal.aborted) return;
  }
  budgets.value = confirmed;
  result.value = `确认预算耗尽 ${confirmed.size} 项，读取失败 ${failed} 项。其余保留为部分审查。`;
  busy.value = false;
}
</script>

<style scoped>
.diagnosis { margin: 12px 0; padding: 12px; border: 1px solid #e2e8f0; border-radius: 8px; }
summary { cursor: pointer; font-weight: 600; }
section { padding: 10px 0; }
p { margin: 6px 0; font-size: 14px; }
button { margin: 4px 8px 0 0; color: #1d4ed8; background: transparent; border: 0; cursor: pointer; }
</style>
