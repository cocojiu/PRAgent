<template>
  <main class="ops">
    <header class="page-heading page-heading-row">
      <div><h1>运维中心</h1><p>只读视图 · 前端版本 {{ APP_VERSION }}</p></div>
      <el-button :loading="healthLoading || llmQualityLoading" @click="refresh">刷新健康与费用</el-button>
    </header>
    <section class="dashboard-card">
      <h2>服务健康 <small>{{ lastHealthCheckAt }}</small></h2>
      <DashboardModuleNotice :state="moduleStates.systemHealth" />
      <ul v-if="systemHealth.length" class="services">
        <li v-for="item in systemHealth" :key="item.name">{{ item.name }} <strong>{{ item.status }}</strong></li>
      </ul>
      <p v-else>暂无服务数据</p>
    </section>
    <nav aria-label="运维中心模块">
      <button
        v-for="(label, index) in sections"
        :key="label"
        :aria-pressed="selected === index"
        @click="selected = index"
      >{{ label }}</button>
    </nav>
    <section v-show="selected === 0">
      <p>主机资源与异常时间线来自本地快照。展开日报后导入 host-status.json。</p>
      <HostReport />
    </section>
    <BackupStatusPanel v-if="selected === 1 && canManageTenants" />
    <section v-show="selected === 2">
      <DashboardModuleNotice :state="moduleStates.llmQuality" />
      <ReviewEfficiencyPanel v-if="efficiency.length" :rows="efficiency" :limited="efficiencyLimited" />
      <p v-else>暂无近七天用量记录</p>
    </section>
    <section v-for="(name, index) in files" v-show="selected === index + 3" :key="name" class="dashboard-card">
      <h2>{{ sections[index + 3] }}</h2>
      <p>导入{{ name }}，仅在浏览器本地读取，最大 1 MiB。</p>
      <input type="file" accept=".json" :aria-label="'选择' + name" @change="load($event, index)">
      <p v-if="errors[index]" role="alert">文件过大或报告数据不一致，请核对后重新导入。</p>
      <div v-if="index === 0 && audit.length" class="scroll">
        <table>
          <thead><tr><th>北京时间</th><th>已采样 / 288</th><th>结果</th><th>关联服务</th></tr></thead>
          <tbody><tr v-for="item in audit" :key="item.date">
            <td>{{ item.date }}</td><td>{{ item.sampled ?? "—" }}</td>
            <td>{{ item.status }}</td><td>{{ item.issues }}</td>
          </tr></tbody>
        </table>
      </div>
      <template v-if="index === 1 && release">
        <p>导出时运行提交 <code>{{ release.current }}</code> · {{ release.trust }} · {{ release.freshness }}</p>
        <section v-if="periods.length" aria-label="多版本发布趋势">
          <h3>最近 {{ periods.length }} 次发布</h3>
          <label>观察窗口
            <select v-model="hours"><option v-for="h in [1, 6, 24]" :key="h" :value="h">{{ h }} 小时</option></select>
          </label>
          <label>对比指标
            <select v-model="trendMetric"><option v-for="(label, i) in indicators" :key="label" :value="i">{{ label }}</option></select>
          </label>
          <DeferredEChartPanel
            v-if="selected === 4 && trend.some(r => r.after != null)"
            :accessible-label="indicators[trendMetric] + '多版本趋势'"
            :option="bars(trend.map(r => r.version), [['发布前', trend.map(r => r.before)], ['发布后', trend.map(r => r.after)]])"
            summary="从早到晚排列，蓝色为发布前，绿色为发布后。缺测、模拟及不连续版本不参与连续退化判断。"
          />
          <div class="scroll">
            <table aria-label="多版本对比明细">
              <thead><tr><th>北京时间</th><th>版本</th><th>发布前</th><th>发布后</th><th>建议</th></tr></thead>
              <tbody><tr v-for="r in trend" :key="r.date">
                <td>{{ r.date }}</td><td><code :title="r.fullVersion">{{ r.version }}</code></td>
                <td>{{ r.before ?? "—" }}</td><td>{{ r.after ?? "—" }}</td><td>{{ r.note }}</td>
              </tr></tbody>
            </table>
          </div>
        </section>
        <p v-if="!release.rows.length">尚无已结束的对比窗口</p>
        <details v-for="row in release.rows" :key="row.hours">
          <summary>{{ row.hours }} 小时 · {{ row.status }}
            <code v-if="row.before">{{ row.before }} → {{ row.after }}</code>
          </summary>
          <DeferredEChartPanel
            v-if="row.changes.length"
            accessible-label="发布前后延迟对比"
            :option="latencyChart(row.changes)"
            summary="网关与审查 P95，单位毫秒。蓝色为发布前，绿色为发布后。"
          />
          <table v-if="row.changes.length">
            <thead><tr><th>指标</th><th>发布前</th><th>发布后</th></tr></thead>
            <tbody><tr v-for="metric in row.changes" :key="metric.label">
              <td>{{ metric.label }} <strong v-if="metric.warning">需复核</strong></td>
              <td>{{ metric.before }}</td><td>{{ metric.after }}</td>
            </tr></tbody>
          </table>
        </details>
      </template>
    </section>
    <section v-show="selected === 5" class="dashboard-card">
      <h2>审查阶段耗时</h2>
      <p>选择 review-stage-report.py 导出的 JSON。仅在本机读取，最大 1 MiB，文件来源未经验证。</p>
      <input type="file" accept=".json" aria-label="选择阶段耗时报告" @change="load($event, 2)">
      <p v-if="errors[2]" role="alert">阶段数据不一致，请检查统计时段、调用数与分位数。</p>
      <template v-if="timing">
        <p>北京时间 {{ timing.range }} · {{ timing.tasks }} 个任务 · {{ timing.stale ? "历史数据已超过 24 小时" : "最近 24 小时内结束" }}</p>
        <DeferredEChartPanel
          v-if="selected === 5"
          accessible-label="审查各阶段 P95 耗时"
          :option="bars(timing.rows.map(r => r.label), [['P95 (ms)', timing.rows.map(r => r.p95)]])"
          summary="按调用统计，单位毫秒。无样本显示为横线，并行阶段耗时不可相加。"
        />
        <div class="scroll">
          <table aria-label="阶段耗时明细">
            <thead><tr><th>阶段</th><th>调用</th><th>P50</th><th>P95</th><th>P99</th><th>失败率</th><th>重试率</th></tr></thead>
            <tbody><tr v-for="r in timing.rows" :key="r.label">
              <th>{{ r.label }}</th><td>{{ r.samples }}</td><td>{{ r.p50 ?? "—" }}</td>
              <td>{{ r.p95 ?? "—" }}</td><td>{{ r.p99 ?? "—" }}</td>
              <td>{{ r.failure == null ? "—" : r.failure + "%" }}</td><td>{{ r.retry == null ? "—" : r.retry + "%" }}</td>
            </tr></tbody>
          </table>
        </div>
      </template>
    </section>
  </main>
</template>

<script setup lang="ts">
import { computed, onMounted, ref, shallowRef } from "vue";
import { history as releaseHistory, indicators, trajectory } from "@/features/operations/releaseTrends";
import DeferredEChartPanel from "@/components/DeferredEChartPanel.vue";
import { bars, stageReport } from "@/features/operations/stageReport";
import { APP_VERSION } from "@/config/appVersion";
import { canManageTenants } from "@/stores/authState";
import HostReport from "@/features/message-queue/HostReport.vue";
import BackupStatusPanel from "@/features/system-settings/components/BackupStatusPanel.vue";
import ReviewEfficiencyPanel from "@/features/dashboard/components/ReviewEfficiencyPanel.vue";
import DashboardModuleNotice from "@/features/dashboard/components/DashboardModuleNotice.vue";
import { useDashboardOverview } from "@/features/dashboard/composables/useDashboardOverview";
import { auditRows, releaseReport } from "@/features/operations/operationsReport";

const { loadSystemHealth, loadLlmQuality, lastHealthCheckAt, moduleStates, systemHealth,
  healthLoading, llmQualityLoading, efficiency, efficiencyLimited } = useDashboardOverview();
const refresh = () => Promise.all([loadSystemHealth(), loadLlmQuality()]);
onMounted(refresh);
const selected = ref(0);
const sections = ["资源与异常", "备份与恢复", "模型费用", "巡检历史", "发布对比", "阶段耗时"];
const timing = ref<ReturnType<typeof stageReport>>();
function latencyChart(changes: { label: string; before: number; after: number }[]) {
  const latency = changes.filter(item => item.label.endsWith("(ms)"));
  return bars(latency.map(row => row.label), [["发布前", latency.map(r => r.before)], ["发布后", latency.map(r => r.after)]]);
}
const files = ["主机日报回执 host-daily-audit.json", "发布观察器输出或单窗口对比 JSON"];
const errors = ref([false, false, false]);
const generation = [0, 0, 0];
const audit = ref<ReturnType<typeof auditRows>>([]);
const release = ref<ReturnType<typeof releaseReport>>();
const periods = shallowRef<ReturnType<typeof releaseHistory>>([]);
const hours = ref(1);
const trendMetric = ref(0);
const trend = computed(() => trajectory(periods.value, hours.value, trendMetric.value));
async function load(event: Event, index: number) {
  const id = ++generation[index];
  const file = (event.target as HTMLInputElement).files?.[0];
  if (index === 0) audit.value = [];
  else if (index === 1) {
    release.value = undefined;
    periods.value = [];
  }
  else timing.value = undefined;
  errors.value[index] = false;
  if (!file) return;
  try {
    if (file.size > 1048576) throw new Error();
    const source = await file.text();
    if (generation[index] !== id) return;
    if (index === 0) audit.value = auditRows(source);
    else if (index === 1) {
      const report = releaseReport(source);
      periods.value = releaseHistory(source);
      release.value = report;
    }
    else timing.value = stageReport(source);
  } catch {
    if (generation[index] === id) errors.value[index] = true;
  }
}
</script>

<style scoped>
.ops { display: grid; gap: 18px; grid-template-columns: minmax(0, 1fr); }
.ops h2 { font-size: 17px; margin: 0 0 12px; }
.ops p, small { color: var(--el-text-color-secondary); font-size: 13px; font-weight: 400; }
.services, nav { display: flex; flex-wrap: wrap; gap: 10px; margin: 0; padding: 0; list-style: none; }
.services li, button { border: 1px solid var(--el-border-color); border-radius: 8px; padding: 10px 14px; }
.services strong { margin-left: 10px; }
nav button { cursor: pointer; background: var(--el-bg-color); color: var(--el-text-color-primary); }
nav button[aria-pressed="true"] { background: var(--el-color-primary); color: white; }
.scroll { overflow-x: auto; }
table { width: 100%; font-variant-numeric: tabular-nums; border-collapse: collapse; }
th, td, summary { text-align: left; padding: 12px 6px; border-bottom: 1px solid var(--el-border-color); }
td strong { color: var(--el-color-warning-dark-2); }
summary { cursor: pointer; }
input, select { max-width: 100%; }
select { padding: 6px 10px; margin: 4px 12px 10px 2px; border: 1px solid var(--el-border-color); border-radius: 6px; color: inherit; background: var(--el-bg-color); }
</style>
