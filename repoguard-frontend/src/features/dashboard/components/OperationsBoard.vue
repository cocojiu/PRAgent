<template>
  <div class="board-launch">
    <button type="button" @click="open">打开综合监控大屏</button>
  </div>
  <dialog ref="dialog" class="operations-board" aria-labelledby="board-title" @close="stop">
    <template v-if="visible">
      <header>
        <div>
          <h2 id="board-title">审查运行概览</h2>
          <p>{{ qualityState.lastSuccessLabel || "等待质量数据" }} · {{ qualityState.lastSuccessAt || "尚未更新" }}</p>
        </div>
        <div class="actions">
          <label><input v-model="automatic" type="checkbox"> 每分钟刷新</label>
          <button type="button" :disabled="busy" @click="refresh">{{ busy ? "刷新中" : "刷新数据" }}</button>
          <button type="button" autofocus @click="dialog?.close()">退出大屏</button>
        </div>
      </header>
      <DashboardModuleNotice :state="qualityState" />
      <p v-if="warning" role="status" class="attention">{{ warning }}</p>
      <p v-if="limited" role="status">效率统计仅含最近 2,000 条符合条件的任务。</p>
      <dl>
        <div v-for="card in cards" :key="card.name">
          <dt>{{ card.name }}</dt>
          <dd>{{ card.value }}</dd>
          <small>{{ card.note }}</small>
        </div>
      </dl>
      <section aria-label="服务健康">
        <h3>服务健康 <small>{{ healthState.lastSuccessAt || "尚未更新" }}</small></h3>
        <DashboardModuleNotice :state="healthState" />
        <p v-if="attention.length" role="status" class="attention">
          {{ healthState.error ? "上次记录" : "需关注" }} · {{ attention.map(item => item.name).join("、") }}
        </p>
        <ul v-if="services.length">
          <li v-for="item in services" :key="item.name" :class="{ attention: attention.includes(item) }">
            {{ item.name }} <strong>{{ item.status }}</strong>
          </li>
        </ul>
        <p v-else>{{ healthState.loading ? "正在读取服务状态" : "暂无服务状态" }}</p>
      </section>
      <div class="plots">
        <section>
          <h3>模型调用与已记费用</h3>
          <p v-if="trend">{{ trend }}</p>
          <DeferredEChartPanel
            v-if="days.length" accessible-label="每日调用量与已记费用"
            :option="efficiencyTrend(days)" :summary="costSummary"
          />
          <p v-else>暂无逐日用量</p>
        </section>
        <section>
          <h3>审查质量</h3>
          <DeferredEChartPanel
            v-if="quality.length" accessible-label="每日解析率与兜底率"
            :option="buildLlmQualityTrendOption(quality)" :summary="qualitySummary"
          />
          <p v-else>暂无质量样本</p>
        </section>
      </div>
    </template>
  </dialog>
</template>

<script setup lang="ts">
import { computed, onBeforeUnmount, ref } from "vue";
import { boardTrend } from "../boardTrend";
import type { LlmQualityTrendPoint, ReviewEfficiency, SystemHealthItem } from "@/types";
import type { DashboardModuleState } from "../composables/useDashboardOverview";
import DeferredEChartPanel from "@/components/DeferredEChartPanel.vue";
import DashboardModuleNotice from "./DashboardModuleNotice.vue";
import { buildLlmQualityTrendOption } from "../overviewChartOptions";
import { averageCost, costNumber, efficiencyTrend, hitRate, qualityWarning, yuan } from "../reviewEfficiency";

const props = defineProps<{
  services: SystemHealthItem[];
  efficiency: ReviewEfficiency[];
  quality: LlmQualityTrendPoint[];
  healthState: DashboardModuleState;
  qualityState: DashboardModuleState;
  limited: boolean;
}>();
const emit = defineEmits<{ refresh: [] }>();
const dialog = ref<HTMLDialogElement>();
const visible = ref(false);
const automatic = ref(false);
const busy = computed(() => props.healthState.loading || props.qualityState.loading);
const days = computed(() => props.efficiency.filter(row => row.dimension === "day"));
const trend = computed(() => boardTrend(days.value, props.limited));
const attention = computed(() => props.services.filter(item =>
  ["异常", "未知", "DOWN", "UNKNOWN", "OUT_OF_SERVICE"].includes(item.status)));
const warning = computed(() => qualityWarning(props.quality));
const costSummary = computed(() => days.value.map(d => d.label + " " + yuan(costNumber(d.accountedCost))).join("，"));
const qualitySummary = computed(() => props.quality.map(d =>
  `${d.date} 解析率 ${d.parseSuccessRate}，兜底率 ${d.fallbackRate}`).join("。"));
const cards = computed(() => {
  const row = props.efficiency.find(item => item.dimension === "total");
  return [
    { name: "审查任务", value: row?.tasks ?? "—", note: row ? `覆盖 ${row.pullRequests} 个 PR` : "等待用量数据" },
    { name: "任务耗时 P95", value: row?.p95Seconds == null ? "—" : row.p95Seconds + " 秒",
      note: row?.p50Seconds == null ? "中位数未知" : `中位数 ${row.p50Seconds} 秒` },
    { name: "已记费用", value: yuan(costNumber(row?.accountedCost)),
      note: !row ? "暂无用量" : row.uncertain || row.missing
        ? `数据不完整 · 不确定 ${row.uncertain} · 缺失 ${row.missing}` : "每 PR 均费 " + yuan(averageCost(row)) },
    { name: "增量复用命中率", value: row ? hitRate(row) : "—",
      note: row ? `命中 ${row.reused} · 未命中 ${row.missed}` : "暂无查询" }
  ];
});

let timer: ReturnType<typeof setTimeout> | undefined;
let lastRefresh = 0;
function refresh() {
  if (!visible.value || busy.value || document.hidden) return;
  lastRefresh = Date.now();
  emit("refresh");
}
function refreshIfDue() {
  if (automatic.value && Date.now() - lastRefresh >= 60000) refresh();
}
function schedule() {
  clearTimeout(timer);
  if (document.hidden || !visible.value) return;
  refreshIfDue();
  const remaining = lastRefresh + 60000 - Date.now();
  timer = setTimeout(schedule, remaining > 0 ? Math.min(remaining, 60000) : 60000);
}
function open() {
  if (!dialog.value || visible.value) return;
  dialog.value.showModal();
  visible.value = true;
  lastRefresh = Date.now();
  document.addEventListener("visibilitychange", schedule);
  schedule();
}
function stop() {
  visible.value = false;
  automatic.value = false;
  document.removeEventListener("visibilitychange", schedule);
  clearTimeout(timer);
}
onBeforeUnmount(stop);
</script>

<style scoped>
.board-launch { display: flex; justify-content: flex-end; margin-bottom: 12px; }
.operations-board {
  box-sizing: border-box; width: 100vw; height: 100dvh; max-width: none; max-height: none;
  padding: clamp(16px, 3vw, 52px); border: 0; background: var(--el-bg-color-page);
  color: var(--el-text-color-primary); font-variant-numeric: tabular-nums;
}
header, .actions, ul, li { display: flex; align-items: center; gap: 14px; flex-wrap: wrap; }
header { justify-content: space-between; }
button {
  background: var(--el-bg-color); color: var(--el-color-primary); border: 1px solid var(--el-border-color);
  padding: 9px 14px; border-radius: 8px; font: inherit; cursor: pointer;
}
button:hover { background: var(--el-color-primary-light-9); }
button:disabled { opacity: .65; cursor: wait; }
h2, h3, p, ul, dd { margin: 0; }
p, small { color: var(--el-text-color-regular); font-size: 14px; font-weight: 400; }
p, ul { margin-top: 10px; }
dl, .plots { display: grid; gap: 16px; grid-template-columns: repeat(4, minmax(0, 1fr)); }
.plots { margin-top: 16px; grid-template-columns: repeat(2, minmax(0, 1fr)); }
dl > div, section { min-width: 0; padding: 20px; background: var(--el-bg-color); border-radius: 14px; overflow-wrap: anywhere; }
dd { margin: 10px 0; font-size: clamp(24px, 2.5vw, 42px); font-weight: 650; }
ul { padding: 0; }
li { padding: 8px 12px; border-radius: 8px; background: var(--el-fill-color-light); }
@media (max-width: 900px) {
  dl { grid-template-columns: repeat(2, minmax(0, 1fr)); }
  .plots { grid-template-columns: minmax(0, 1fr); }
}
.attention { color: var(--el-color-danger); font-weight: 600; overflow-wrap: anywhere; }
@media (max-width: 480px) {
  .operations-board { padding: 12px; }
  dl { grid-template-columns: minmax(0, 1fr); }
  dl > div, section { padding: 14px; }
  header, .actions { gap: 8px; width: 100%; }
  .actions button { flex: 1; min-height: 44px; }
  .actions label { width: 100%; }
  li { min-width: 0; max-width: 100%; box-sizing: border-box; }
}
</style>
