<template>
  <article v-if="total" class="dashboard-card chart-card chart-card--wide efficiency">
    <div class="efficiency-head">
      <h2>审查效率与费用</h2>
      <span>{{ limited ? "最近 2,000 个已结束任务，数据已截断" : `已结束任务 ${total.tasks} 个` }} · {{ total.pullRequests }} 个 PR</span>
    </div>
    <dl class="efficiency-stats">
      <div><dt>模型调用</dt><dd>{{ total.missing === total.tasks ? "—" : total.calls }}</dd></div>
      <div><dt>已记费用</dt><dd>{{ yuan(costNumber(total.accountedCost)) }}</dd></div>
      <div><dt>每个 PR 均费</dt><dd>{{ yuan(averageCost(total)) }}</dd></div>
      <div><dt>初审缓存命中率</dt><dd>{{ hitRate(total) }}</dd></div>
      <div><dt>审查 P50 / P95</dt><dd>{{ seconds(total.p50Seconds) }} / {{ seconds(total.p95Seconds) }}</dd></div>
    </dl>
    <p v-if="total.uncertain || total.missing" class="incomplete" role="status">
      {{ total.uncertain }} 次调用待结算或缺少价格，{{ total.missing }} 个任务缺少调用记录。仅显示已知费用，暂不计算整体均费。
    </p>
    <DeferredEChartPanel accessible-label="每日模型调用次数与已记费用" :option="trend" :summary="summary" />
    <p>
      省去 {{ total.reused }} 次初审，按历史用量估算节省 {{ total.savedTokens.toLocaleString("zh-CN") }} Token
      <template v-if="costNumber(total.savedCost) !== null">（约 {{ yuan(costNumber(total.savedCost)) }}）</template>。
      未命中 {{ total.missed }} 次，同提交重审 {{ total.sameHead }} 次，条件不符 {{ total.bypassed }} 次。
    </p>
    <div class="efficiency-head">
      <h3>用量明细</h3>
      <el-segmented v-model="dimension" :options="options" aria-label="切换用量统计维度" />
    </div>
    <el-table :data="breakdown" class="rg-table" max-height="330" aria-label="审查用量分组统计">
      <el-table-column prop="label" :label="dimension === 'model' ? '模型' : '仓库'" min-width="180" />
      <el-table-column prop="tasks" label="任务" width="75" />
      <el-table-column prop="count" label="调用" width="85" />
      <el-table-column prop="cost" label="已记费用" min-width="120" />
      <el-table-column prop="average" label="PR 均费" min-width="120" />
      <el-table-column prop="rate" label="命中率" width="95" />
      <el-table-column prop="saved" label="估算节省" min-width="120" />
      <el-table-column prop="latency" label="P50 / P95" min-width="120" />
    </el-table>
    <p>按任务创建日分组，含重试，费用按已结算用量估算。耗时取任务总时长。命中率仅统计可复用查询。明细按任务数显示前 10 项。</p>
    <CostInsights :days="days" :limited="limited" />
  </article>
</template>

<script setup lang="ts">
import { computed, ref } from "vue";
import CostInsights from "./CostInsights.vue";
import type { ReviewEfficiency } from "@/types";
import DeferredEChartPanel from "@/components/DeferredEChartPanel.vue";
import { averageCost, costNumber, efficiencyTrend, hitRate, yuan } from "../reviewEfficiency";

const props = defineProps<{ rows: ReviewEfficiency[]; limited?: boolean }>();
const dimension = ref("model");
const options = [{ label: "按模型", value: "model" }, { label: "按仓库", value: "repository" }];
const total = computed(() => props.rows.find(row => row.dimension === "total"));
const days = computed(() => props.rows.filter(row => row.dimension === "day"));
const trend = computed(() => efficiencyTrend(days.value));
const summary = computed(() => days.value.map(row =>
  `${row.label} 调用 ${row.missing === row.tasks ? "未知" : row.calls} 次，已记费用 ${yuan(costNumber(row.accountedCost))}`
).join("；"));
const seconds = (value?: number | null) => value == null ? "—" : `${value} s`;
const breakdown = computed(() => props.rows.filter(row => row.dimension === dimension.value).map(row => ({
  ...row,
  count: row.missing === row.tasks ? "—" : row.calls,
  cost: yuan(costNumber(row.accountedCost)),
  average: yuan(averageCost(row)),
  saved: yuan(costNumber(row.savedCost)),
  rate: hitRate(row),
  latency: `${seconds(row.p50Seconds)} / ${seconds(row.p95Seconds)}`
})));
</script>

<style scoped>
.efficiency {
  grid-column: 1 / -1;
  min-width: 0;
  height: auto;
}
.efficiency-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 12px;
}
.efficiency-stats {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(140px, 1fr));
  gap: 16px;
  margin: 20px 0;
}
.efficiency dd {
  margin: 6px 0 0;
  font-weight: 600;
  font-size: 19px;
  font-variant-numeric: tabular-nums;
  overflow-wrap: anywhere;
}
.efficiency dt, .efficiency p, .efficiency-head span {
  font-size: 13px;
  line-height: 1.65;
  color: var(--el-text-color-regular);
}
.efficiency .incomplete {
  border-left: 3px solid var(--el-color-warning);
  padding-left: 10px;
}
.efficiency h3 { font-size: 15px; }
</style>
