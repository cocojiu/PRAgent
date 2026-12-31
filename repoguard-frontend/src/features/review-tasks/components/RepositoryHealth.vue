<template>
  <details class="repository-health">
    <summary>仓库健康变化</summary>
    <p>按所选仓库读取最近最多 100 项任务，忽略其他列表筛选。每个仓库按创建时间分成等量两组，排除进行中、已过期和多出的最早一项。</p>
    <button type="button" :disabled="loading" @click="refresh">
      {{ loading ? "正在读取…" : "对比 " + repository }}
    </button>
    <p v-if="message" role="status">{{ message }}</p>
    <section v-for="item in report" :key="item.repository">
      <h3>{{ item.repository }}</h3>
      <p v-if="!item.size">至少需要两项有结果的任务。</p>
      <template v-else>
        <p>{{ item.earliestAt }} 至 {{ item.latestAt }} · 每组 {{ item.size }} 项
          <span v-if="item.size < 30"> · 样本较少，仅供排查</span>
        </p>
        <table>
          <caption>部分审查只统计评估状态明确的结果，高危占比排除失败及风险未知项。</caption>
          <thead><tr><th>指标</th><th>前一组</th><th>最近一组</th><th>变化</th></tr></thead>
          <tbody>
            <tr v-for="row in item.rows" :key="row.label">
              <th scope="row">{{ row.label }}</th>
              <td>{{ row.previous }}</td><td>{{ row.current }}</td><td>{{ row.change }}</td>
            </tr>
          </tbody>
        </table>
      </template>
    </section>
  </details>
</template>

<script setup lang="ts">
import { onUnmounted, ref, watch } from "vue";
import { fetchReviews } from "@/api/reviews";
import { repositoryHealth } from "../repositoryHealth";

const props = defineProps<{ repository: string }>();
const report = ref<ReturnType<typeof repositoryHealth>>([]);
const message = ref("");
const loading = ref(false);
let controller: AbortController | undefined;

function reset() {
  controller?.abort();
  loading.value = false;
  report.value = [];
  message.value = "";
}
watch(() => props.repository, reset, { flush: "sync" });
onUnmounted(reset);

async function refresh() {
  reset();
  controller = new AbortController();
  const { signal } = controller;
  loading.value = true;
  try {
    const page = await fetchReviews({ repository: props.repository, page: 1, pageSize: 100 }, { signal });
    if (signal.aborted) return;
    report.value = repositoryHealth(page.items);
    if (!report.value.length) message.value = "当前样本没有可比任务。";
    else if (page.hasMore || page.total > page.items.length) message.value = "仅显示首批样本，未覆盖全部历史。";
  } catch {
    if (!signal.aborted) message.value = "暂时无法读取仓库任务，请稍后再试。";
  } finally {
    if (!signal.aborted) loading.value = false;
  }
}
</script>

<style scoped>
.repository-health { padding: 14px; overflow-x: auto; }
summary { font-weight: 600; cursor: pointer; }
table { width: 100%; border-collapse: collapse; min-width: 520px; }
caption, p { font-size: 14px; text-align: left; line-height: 1.6; }
th, td { text-align: left; padding: 10px 0; border-bottom: 1px solid #e2e8f0; }
button { padding: 6px 12px; cursor: pointer; }
</style>
