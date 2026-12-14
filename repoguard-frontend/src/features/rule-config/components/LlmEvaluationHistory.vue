<template>
  <section class="history" aria-label="评估历史趋势">
    <h3>评估历史 · {{ current.model }}</h3>
    <p v-if="!previous">当前列表中没有可比较的历史报告。仅对比同模型、同数据集版本、同样本指纹且数量匹配的有效报告。</p>
    <template v-else>
      <p>与上次可比报告 #{{ previous.id }} 相比，Token {{ usageDelta(current.totalTokens, previous.totalTokens) }}，
        估算费用{{ usageDelta(current.totalCost, previous.totalCost) }}。</p>
      <p v-if="current.falsePositives > previous.falsePositives" role="alert">
        误报样本从 {{ previous.falsePositives }} 增至 {{ current.falsePositives }}，请复核标注和发现来源。
        <span v-if="current.totalTokens > previous.totalTokens">同时增加了 {{ current.totalTokens - previous.totalTokens }} Token，建议先诊断再扩大运行范围。</span>
      </p>
      <p v-if="current.codeRevision && previous.codeRevision && current.codeRevision !== previous.codeRevision">
        代码版本不同（{{ previous.codeRevision.slice(0, 8) }} → {{ current.codeRevision.slice(0, 8) }}），无法仅凭聚合结果确定变化原因。
      </p>
      <div class="scroll">
        <table>
          <caption>同模型、同数据集版本与样本指纹，按报告编号倒序，最多展示 6 份</caption>
          <thead><tr><th scope="col">报告</th><th scope="col">精确率</th><th scope="col">召回率</th>
            <th scope="col">误报样本</th><th scope="col">LLM / 规则发现</th><th scope="col">P95 耗时</th><th scope="col">总 Token</th><th scope="col">总估算费用</th></tr></thead>
          <tbody>
            <tr v-for="row in rows" :key="row.id">
              <th scope="row">#{{ row.id }}{{ row.id === current.id ? " · 当前" : "" }}</th>
              <td>{{ reportRate(row, "precision") }}</td><td>{{ reportRate(row, "recall") }}</td>
              <td>{{ row.falsePositives ?? "未记录" }}</td>
              <td>{{ row.metrics?.llmFindings ?? "未记录" }} / {{ row.metrics?.ruleFindings ?? "未记录" }}</td>
              <td>{{ row.metrics?.p95LatencyMs >= 0 ? row.metrics.p95LatencyMs + " ms" : "未记录" }}</td>
              <td>{{ row.totalTokens > 0 ? row.totalTokens.toLocaleString("zh-CN") : "未确认" }}</td>
              <td>{{ estimatedCostText(row.totalCost) }}</td>
            </tr>
          </tbody>
        </table>
      </div>
    </template>
  </section>
</template>

<script setup lang="ts">
import { computed } from "vue";
import type { LlmEvaluationReport } from "@/types";
import { estimatedCostText } from "@/utils/estimatedCost";
import { reportRate } from "../evaluationRate";
import { reportHistory, usageDelta } from "../evaluationHistory";

const props = defineProps<{ current: LlmEvaluationReport; reports: LlmEvaluationReport[] }>();
const rows = computed(() => reportHistory(props.reports, props.current));
const previous = computed(() => rows.value[1]);
</script>

<style scoped>
.history { margin-top: 20px; }
.scroll { overflow-x: auto; }
table { width: 100%; border-collapse: collapse; font-variant-numeric: tabular-nums; }
caption { text-align: left; color: var(--el-text-color-secondary); padding-bottom: 8px; }
th, td { padding: 10px; white-space: nowrap; text-align: right; border-bottom: 1px solid var(--el-border-color-lighter); }
th:first-child { text-align: left; }
tbody tr:first-child { background: var(--el-color-primary-light-9); }
</style>
