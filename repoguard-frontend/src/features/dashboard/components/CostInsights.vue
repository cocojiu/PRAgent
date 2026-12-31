<template>
  <section class="cost-insights" aria-label="预算与费用异常">
    <h3>预算与费用异常</h3>
    <template v-if="trend">
      <p>近 {{ trend.days }} 个完整日按任务创建日统计，按日均外推本月约 {{ yuan(trend.forecast) }}，仅供预算参考。</p>
      <p>昨日每 PR {{ yuan(trend.last) }} · 前期每日均费中位数 {{ yuan(trend.typical) }}
        <strong v-if="trend.spike" role="status">昨日均费达到前期两倍或以上</strong>
      </p>
      <label>月预算（元） <input v-model="budget" type="number" min="0" step="any" placeholder="仅本页试算"></label>
      <span v-if="Number(budget) > 0"> 预计使用 {{ (trend.forecast / Number(budget) * 100).toFixed(1) }}%
        {{ trend.forecast > Number(budget) ? "预计超支" : "" }}</span>
    </template>
    <p v-else>预测需截至昨日连续至少 3 天完整费用，截断、缺日或未结算时暂停估算。</p>
    <details>
      <summary>配对费用对比与高费用任务</summary>
      <p>选择同一租户、仓库、批次、模型和币种的脱敏 pairs.json（最多 8 MiB）。仅本地计算，不作灰度依据。</p>
      <input type="file" accept=".json" aria-label="导入配对费用" @change="load">
      <p v-if="error" role="alert">{{ error }}</p>
      <template v-if="report">
        <p>{{ report.model }} · {{ report.count }} 组 · {{ report.currency }} · 全量 {{ money(report.full) }} /
          增量 {{ money(report.trial) }} · 样本节省率 {{ report.saving == null ? "—" : report.saving.toFixed(2) + "%" }}</p>
        <p>按增量费用列出前五项，至少三组时标记达到正中位数两倍的任务。</p>
        <ol>
          <li v-for="item in report.top" :key="item.id">
            {{ item.id }} · {{ money(item.baseline) }} → {{ money(item.amount) }}
            <strong v-if="item.unusual">费用偏高</strong>
          </li>
        </ol>
        <button type="button" @click="clear">清除样本</button>
      </template>
    </details>
  </section>
</template>

<script setup lang="ts">
import { computed, ref } from "vue";
import type { ReviewEfficiency } from "@/types";
import { budgetTrend, compareCosts } from "../costInsights";
import { yuan } from "../reviewEfficiency";

const props = defineProps<{ days: ReviewEfficiency[]; limited?: boolean }>();
const budget = ref("");
const error = ref("");
const report = ref<ReturnType<typeof compareCosts>>();
const trend = computed(() => budgetTrend(props.days, !!props.limited,
  new Date(Date.now() + 8 * 3600000).toISOString().slice(0, 10)));
const money = (micros: number) => (micros / 1e6).toFixed(6);
let version = 0;
function clear() {
  version++;
  error.value = "";
  report.value = undefined;
}
async function load(event: Event) {
  const input = event.target as HTMLInputElement;
  const file = input.files?.[0];
  input.value = "";
  clear();
  if (!file) return;
  const current = version;
  try {
    if (file.size > 8 * 1024 * 1024) throw new Error();
    const text = await file.text();
    if (version === current) report.value = compareCosts(text);
  } catch {
    if (version === current) error.value = "请检查文件大小、费用、范围与样本配对。";
  }
}
</script>

<style scoped>
.cost-insights { padding: 12px; background: var(--el-fill-color-light); border-radius: 8px; overflow-wrap: anywhere; }
.cost-insights input { max-width: 100%; }
.cost-insights strong { color: var(--el-color-warning-dark-2); }
summary { cursor: pointer; margin-top: 12px; }
</style>
