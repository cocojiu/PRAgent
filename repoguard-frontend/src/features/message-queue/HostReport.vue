<template>
  <details class="dashboard-card host-report">
    <summary>主机监控日报</summary>
    <p>仅在浏览器中读取主机导出的 JSON 快照。时间按北京时间统计，缺测不计入成功或失败。</p>
    <input type="file" accept=".json" aria-label="选择主机监控报告" @change="load">
    <p v-if="error" role="alert">报告无效，请选择不超过 64 KiB 的主机日报或状态报告。</p>
    <template v-if="report && period">
      <label v-if="report.trend">统计范围
        <select v-model="selection">
          <option v-for="(item, index) in report.periods" :key="item.label" :value="index">{{ item.label }}</option>
        </select>
      </label>
      <p role="status">{{ period.date }} · 已采集 {{ period.sampled }} / {{ period.expected }} · 缺测 {{ period.missing }}
        <strong v-if="report.stale">导出时数据已过期</strong>
      </p>
      <table>
        <thead><tr><th>服务</th><th>正常</th><th>失败</th><th>未知</th><th>未知原因</th></tr></thead>
        <tbody>
          <tr v-for="row in period.rows" :key="row.name">
            <th scope="row">{{ row.name }}</th><td>{{ row.ok }}</td><td>{{ row.failed }}</td><td>{{ row.unknown }}</td>
            <td>{{ row.reasons }}</td>
          </tr>
        </tbody>
      </table>
      <p>最低可用磁盘 {{ period.disk }} MiB · 最低可用内存 {{ period.ram }} MiB · 网关 P95 {{ period.latency }} ms</p>
      <template v-if="period.start && report.trend">
        <label>资源趋势
          <select v-model="metric">
            <option v-for="(name, index) in metrics" :key="name" :value="index">{{ name }}</option>
          </select>
        </label>
        <DeferredEChartPanel :option="chart" :accessible-label="metrics[metric]" :summary="period.date + '，缺测处断开'" />
        <label>模拟{{ metric === 0 ? '高于' : '低于' }}阈值
          <input v-model.number="limits[metric]" type="number" min="0" :max="metric === 0 ? 100 : undefined">
          {{ metric === 0 ? '%' : 'MiB' }}
        </label>
        <p role="status">{{ simulation }}。仅本地试算，不发送告警。</p>
        <template v-if="analysis">
          <h3>报告截止前 24 小时</h3>
          <template v-if="report.trend.timeline">
            <p>异常按五分钟采样估算，同期变化仅供排查。另有 {{ report.trend.timeline.omitted }} 段较早异常未展示。</p>
            <div class="timeline" v-if="report.trend.timeline.rows.length">
              <table>
                <thead><tr><th>服务</th><th>首次观测</th><th>失败 / 未知</th><th>估计时长</th><th>恢复观测</th><th>同期变化</th></tr></thead>
                <tbody>
                  <tr v-for="row in report.trend.timeline.rows" :key="row.name + row.first">
                    <th scope="row">{{ row.name }}</th><td>{{ row.first }}</td><td>{{ row.failed }} / {{ row.unknown }}</td>
                    <td>{{ row.minutes }} 分钟</td><td>{{ row.recovery }}</td><td>{{ row.changes }}</td>
                  </tr>
                </tbody>
              </table>
            </div>
            <p v-else>已采样时段未发现异常。</p>
          </template>
          <p v-if="analysis.gap.count">最长连续缺测 {{ analysis.gap.count * 5 }} 分钟，从 {{ report.trend.times[analysis.gap.start] }} 开始。</p>
          <p v-if="analysis.memoryDelta != null">可用内存变化 {{ analysis.memoryDelta > 0 ? "+" : "" }}{{ analysis.memoryDelta }} MiB（首尾小时中位数之差）。</p>
          <p v-if="analysis.days != null">按小时中位数之间的下降速度中位数估算，磁盘约剩 {{ analysis.days }} 天。备份轮换可能影响结果。</p>
          <p v-else>数据缺测、导出时过期或磁盘下降趋势不稳定时，暂停预测。</p>
        </template>
      </template>
    </template>
  </details>
</template>

<script setup lang="ts">
import { computed, ref } from "vue";
import type { EChartsOption } from "echarts";
import DeferredEChartPanel from "@/components/DeferredEChartPanel.vue";
import { parseHostReport } from "./hostReport";
import { longestRun, resourceTrend } from "./resourceTrend";

const report = ref<ReturnType<typeof parseHostReport>>();
const analysis = computed(() => report.value?.trend
  ? resourceTrend(report.value.trend.points, report.value.stale) : null);
const selection = ref(0);
const period = computed(() => report.value?.periods[selection.value]);
const metric = ref(0);
const metrics = ["CPU 使用率 (%)", "可用内存 (MiB)", "可用磁盘 (MiB)"];
const limits = ref([85, 512, 5120]);
const values = computed(() => report.value?.trend?.points.slice(-(period.value?.expected ?? 0))
  .map(point => point?.[metric.value] ?? null) ?? []);
const simulation = computed(() => {
  const limit = limits.value[metric.value];
  if (!Number.isFinite(limit) || limit < 0 || (metric.value === 0 && limit > 100)) return "请输入有效阈值";
  const known = values.value.filter(v => v !== null);
  const hits = known.filter(v => metric.value === 0 ? v > limit : v < limit);
  const run = longestRun(values.value.map(v => v !== null && (metric.value === 0 ? v > limit : v < limit)));
  return `有效采样 ${known.length} 次，越界 ${hits.length} 次，最长连续越界 ${run.count * 5} 分钟`;
});
const chart = computed<EChartsOption>(() => ({
  tooltip: { trigger: "axis" },
  grid: { left: 68, right: 24, top: 24, bottom: 44 },
  xAxis: { type: "category", data: report.value?.trend?.times.slice(-values.value.length) },
  yAxis: { type: "value", max: metric.value === 0 ? 100 : undefined },
  series: [{ type: "line", data: values.value, connectNulls: false, symbolSize: 4 }]
}));
const error = ref(false);
let generation = 0;
async function load(event: Event) {
  const id = ++generation;
  report.value = undefined;
  error.value = false;
  const file = (event.target as HTMLInputElement).files?.[0];
  if (!file) return;
  try {
    if (file.size > 65536) throw new Error();
    const parsed = parseHostReport(await file.text());
    if (generation === id) {
      selection.value = parsed.periods.length - 1;
      report.value = parsed;
    }
  } catch {
    if (generation === id) error.value = true;
  }
}
</script>

<style scoped>
.timeline { overflow-x: auto; white-space: nowrap; }
.host-report summary { cursor: pointer; font-weight: 600; }
.host-report table { width: 100%; max-width: 640px; font-variant-numeric: tabular-nums; }
.host-report th, .host-report td { padding: 6px; text-align: right; }
.host-report th:first-child { text-align: left; }
.host-report input { max-width: 100%; }
</style>
