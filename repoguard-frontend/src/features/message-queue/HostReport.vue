<template>
  <details class="dashboard-card host-report">
    <summary>主机监控日报</summary>
    <p>仅在浏览器中读取主机导出的 JSON 快照。时间按北京时间统计，缺测不计入成功或失败。</p>
    <input type="file" accept=".json" aria-label="选择主机监控报告" @change="load">
    <p v-if="error" role="alert">报告无效，请选择不超过 64 KiB 的主机日报或状态报告。</p>
    <template v-if="report">
      <p role="status">{{ report.date }} · 已采集 {{ report.sampled }} / {{ report.expected }} · 缺测 {{ report.missing }}
        <strong v-if="report.stale">导出时数据已过期</strong>
      </p>
      <table>
        <thead><tr><th>服务</th><th>正常</th><th>失败</th><th>未知</th></tr></thead>
        <tbody>
          <tr v-for="row in report.rows" :key="row.name">
            <th scope="row">{{ row.name }}</th><td>{{ row.ok }}</td><td>{{ row.failed }}</td><td>{{ row.unknown }}</td>
          </tr>
        </tbody>
      </table>
      <p>最低可用磁盘 {{ report.disk }} MiB · 最低可用内存 {{ report.ram }} MiB · 网关 P95 {{ report.latency }} ms</p>
    </template>
  </details>
</template>

<script setup lang="ts">
import { ref } from "vue";
import { parseHostReport } from "./hostReport";

const report = ref<ReturnType<typeof parseHostReport>>();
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
    if (generation === id) report.value = parsed;
  } catch {
    if (generation === id) error.value = true;
  }
}
</script>

<style scoped>
.host-report summary { cursor: pointer; font-weight: 600; }
.host-report table { width: 100%; max-width: 640px; font-variant-numeric: tabular-nums; }
.host-report th, .host-report td { padding: 6px; text-align: right; }
.host-report th:first-child { text-align: left; }
.host-report input { max-width: 100%; }
</style>
