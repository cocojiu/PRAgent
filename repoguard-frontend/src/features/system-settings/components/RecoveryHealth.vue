<template>
  <section class="recovery" aria-label="灾备健康">
    <h3>灾备健康</h3>
    <div class="checks">
      <div v-for="item in checks" :key="item.label" class="check" :class="{ attention: !item.ok }">
        <span>{{ item.label }}</span>
        <strong>{{ item.state }}</strong>
        <small>{{ item.at ? date(item.at) : '暂无核查时间' }}</small>
      </div>
    </div>
    <p>每日北京时间 20:00 计划备份，20:30 核查。最近触发 {{ date(m.timerAt) }}，手动快照不计入定时执行。</p>
    <p v-if="alerts.length" role="alert">请核查{{ alerts.join('、') }}。未通过核查前，请保留原始备份。</p>
    <p>最近验证的回放截止时间为 {{ cutoff }}。日志归档通过仅覆盖本批次，不能证明可恢复到当前时间。</p>
    <div class="storage" aria-label="时间点演练目标">
      <span>恢复耗时 / RTO <strong>{{ goal(m.recoverySeconds, m.rto) }}</strong></span>
      <span>数据损失窗口 / RPO <strong>{{ goal(m.lossSeconds, m.rpo) }}</strong></span>
      <span>近 {{ m.drills ?? 0 }} 次可评估演练达标率
        <strong>{{ m.drills && m.met != null ? (100 * m.met / m.drills).toFixed(1) + '%' : '未测量' }}</strong>
      </span>
    </div>
    <p v-if="exceeded" role="alert">最近一次演练超出恢复目标，请核查耗时及日志缺口。</p>
    <div class="storage">
      <span>文件系统剩余 <strong>{{ size(m.free) }}</strong></span>
      <span>预计可用 <strong>{{ estimate }}</strong></span>
      <span>演练版本 <strong>{{ m.schema ? 'V' + m.schema : '未记录' }}</strong></span>
      <span>采样时间 {{ date(m.sampled) }}</span>
    </div>
    <details v-if="rows.length" open>
      <summary>近期快照趋势 · {{ rows.length }} 次</summary>
      <div class="scroll">
        <table>
          <thead><tr><th>完成时间</th><th>归档大小</th><th>耗时</th><th>剩余空间</th></tr></thead>
          <tbody>
            <tr v-for="row in rows" :key="row.at">
              <td>{{ date(row.at) }}</td>
              <td><span class="bar" :style="{ width: (row.bytes / peak * 100) + '%' }" />{{ size(row.bytes) }}</td>
              <td>{{ row.duration }} 秒</td><td>{{ size(row.space) }}</td>
            </tr>
          </tbody>
        </table>
      </div>
      <small>按首尾样本的文件系统净消耗估算，保留 512 MiB。轮换或其他进程写入会影响结果。</small>
    </details>
  </section>
</template>

<script setup lang="ts">
import { computed } from "vue";
import type { BackupStatus } from "@/types";
import { formatDateTime } from "@/utils/dateTime";

const props = defineProps<{ status: BackupStatus }>();
const m = computed<Record<string, number>>(() => props.status.metrics ?? {});
const now = computed(() => Date.parse(props.status.checkedAt) / 1000);
const goal = (actual?: number, target?: number) => actual == null || target == null ? "未测量" : `${actual} 秒 / ${target} 秒`;
const exceeded = computed(() => {
  const { recoverySeconds, lossSeconds, rto, rpo } = m.value;
  return (recoverySeconds != null && rto != null && recoverySeconds > rto)
    || (lossSeconds != null && rpo != null && lossSeconds > rpo);
});
const valid = (at?: number) => at != null && at > 0 && at <= now.value;
const date = (at?: number) => valid(at) ? formatDateTime(new Date(Number(at) * 1000)) : "未记录";
const size = (bytes?: number) => bytes == null ? "未记录" : bytes >= 1073741824
  ? (bytes / 1073741824).toFixed(2) + " GiB" : (bytes / 1048576).toFixed(2) + " MiB";
const timerState = computed(() => {
  const { timerDue, timerAt, timerChecked, timerResult } = m.value;
  if (!valid(timerChecked) || !timerChecked || !timerDue) return "证据不足";
  const due = Math.floor((now.value - 43200) / 86400) * 86400 + 43200;
  const waiting = now.value < due + 1800;
  if (timerDue !== due || timerChecked < due || now.value - timerChecked > 7200) {
    return waiting ? "等待核查" : "记录过期";
  }
  if (timerAt == null || timerAt < 0 || timerAt > timerChecked) return "证据不足";
  if (timerAt < due) {
    if (waiting) return "等待核查";
    return timerResult === 3 || timerResult === 5 ? "未按时触发" : "证据不足";
  }
  if (timerResult === 1) return "已匹配";
  if (timerResult === 2) return "执行失败";
  if (timerResult === 4 && now.value - timerAt <= 960) return "运行中";
  return waiting ? "等待核查" : "证据不足";
});
const checks = computed(() => {
  const data = m.value;
  const check = (label: string, at: number | undefined, result: number | undefined, hours: number) => {
    const state = !valid(at) || (result !== 0 && result !== 1) ? "未验证" : result === 0 ? "失败"
      : now.value - Number(at) > hours * 3600 ? "记录过期" : "通过";
    return { label, at, state, ok: state === "通过" };
  };
  return [
    { label: "定时执行", at: data.timerChecked, state: timerState.value,
      ok: ["已匹配", "等待核查", "运行中"].includes(timerState.value) },
    check("本地完整性", data.inspected, data.integrity, 2),
    check("异地主副恢复", data.offsiteAt, data.offsiteOk, 8),
    check("日志连续性", data.binlogAt, data.binlogOk, 2),
    check("时间点回放", data.pitrAt, data.pitrOk, 24)
  ];
});
const alerts = computed(() => checks.value.filter(item => !item.ok).map(item => item.label));
const cutoff = computed(() => {
  const { pitrOk, cutoff, pitrAt } = m.value;
  return pitrOk === 1 && valid(pitrAt) && valid(cutoff) && Number(cutoff) <= Number(pitrAt) ? date(cutoff) : "未验证";
});
const rows = computed(() => Array.from({ length: 7 }, (_, i) => ({
  at: m.value["at" + i] ?? 0, bytes: m.value["size" + i] ?? 0,
  space: m.value["space" + i], duration: m.value["duration" + i]
})).filter(row => valid(row.at) && row.bytes > 0 && row.space != null && row.duration != null));
const peak = computed(() => Math.max(1, ...rows.value.map(row => row.bytes)));
const estimate = computed(() => {
  const first = rows.value.at(-1);
  const { free, sampled } = m.value;
  if (free == null || !valid(sampled) || sampled == null || now.value - sampled > 7200) return "待采样";
  if (free <= 536870912) return "已达预留线";
  if (!first || first.space == null || rows.value.length < 2 || sampled - first.at < 86400) return "样本不足";
  if (first.space <= free) return "未见净消耗";
  return Math.floor((free - 536870912) * (sampled - first.at) / (first.space - free) / 86400) + " 天";
});
</script>

<style scoped>
.recovery { margin: 18px 0; font-variant-numeric: tabular-nums; }
.checks { display: grid; grid-template-columns: repeat(auto-fit, minmax(160px, 1fr)); gap: 10px; }
.check { display: grid; gap: 6px; padding: 14px; border: 1px solid var(--el-border-color); border-radius: 8px; }
.check strong { color: var(--el-color-success); }
.attention strong, [role="alert"] { color: var(--el-color-warning-dark-2); }
.storage { display: flex; gap: 12px 24px; flex-wrap: wrap; padding: 12px 0; }
summary { cursor: pointer; font-weight: 600; }
.scroll { overflow-x: auto; }
table { width: 100%; white-space: nowrap; border-collapse: collapse; }
th, td { text-align: left; padding: 9px; border-bottom: 1px solid var(--el-border-color-lighter); position: relative; }
.bar { position: absolute; left: 0; bottom: 0; height: 3px; background: var(--el-color-primary); }
small { color: var(--el-text-color-secondary); }
</style>
