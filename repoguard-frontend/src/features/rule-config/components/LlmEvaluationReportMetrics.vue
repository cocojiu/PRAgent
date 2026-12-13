<template>
  <section class="report-metrics" aria-label="评估报告聚合指标">
    <h3>报告 #{{ report.id }} · 聚合指标</h3>
    <p>统计仅覆盖本次数据集。预期有问题的样本返回任一发现即计为命中，每个样本只计一次。位置是否匹配由锚点率单独衡量。</p>
    <h4>样本覆盖</h4>
    <p>以下数量按实际记录 / 数据集清单展示，包含执行失败的样本。</p>
    <dl class="report-metrics-grid">
      <div v-for="row in coverage" :key="row.label">
        <dt>{{ row.label }}</dt>
        <dd>{{ count(row.actual) }} / {{ count(row.declared) }}
          <strong v-if="row.actual !== undefined && row.actual !== row.declared">数量不符</strong>
        </dd>
      </div>
    </dl>
    <p v-if="report.blockers?.includes('DATASET_FINGERPRINT_MISMATCH')">
      样本指纹与清单不一致，即使数量相同也无法确认样本完全覆盖。
    </p>
    <h4>评估结果</h4>
    <p v-if="observed === 0">本次报告没有样本，无法计算比率。</p>
    <template v-else>
      <p v-if="report.predictedFindings === 0">没有样本产生发现，无法计算精确率、锚点率和重复率。</p>
      <p v-if="report.expectedFindings === 0">数据集中没有预期应命中的样本，无法计算召回率。</p>
    </template>
    <p v-if="report.metrics?.parseFailures || report.metrics?.transportFailures">
      存在解析或传输失败，请核对失败记录后再判断漏报原因。
    </p>
    <dl class="report-metrics-grid">
      <div><dt>实际样本 / 预期有发现 / 实际有发现</dt><dd>{{ count(observed) }} / {{ count(report.expectedFindings) }} / {{ count(report.predictedFindings) }}</dd></div>
      <div><dt>精确率 / 召回率</dt><dd>{{ reportRate(report, "precision") }} / {{ reportRate(report, "recall") }}</dd></div>
      <div><dt>命中 / 误报 / 漏报（样本）</dt><dd>{{ count(report.truePositives) }} / {{ count(report.falsePositives) }} / {{ count(report.falseNegatives) }}</dd></div>
      <div><dt>发现贡献（LLM / 规则 / 复核）</dt><dd>{{ count(report.metrics?.llmFindings) }} / {{ count(report.metrics?.ruleFindings) }} / {{ count(report.metrics?.verifiedFindings) }}</dd></div>
      <div><dt>解析失败样本</dt><dd>{{ count(report.metrics?.parseFailures) }}</dd></div>
      <div><dt>传输失败样本 / 比例</dt><dd>{{ count(report.metrics?.transportFailures) }} / {{ evaluationRate(report.metrics?.transportFailureRate, observed) }}</dd></div>
      <div><dt>样本耗时 P50 / P95</dt><dd>{{ duration(report.metrics?.p50LatencyMs) }} / {{ duration(report.metrics?.p95LatencyMs) }}</dd></div>
      <div><dt>每样本平均 Token / 估算费用</dt><dd>{{ meanTokens }} / {{ meanCost }}</dd></div>
      <div><dt>累计 Token / 估算费用</dt><dd>{{ count(report.totalTokens) }} / {{ estimatedCostText(report.totalCost) }}</dd></div>
      <div><dt>评论标注 / 发布尝试 / 发布成功</dt><dd>{{ count(report.metrics?.labeledComments) }} / {{ count(report.metrics?.publishAttempts) }} / {{ count(report.metrics?.publishedComments) }}</dd></div>
    </dl>
    <p>较早报告未记录的指标显示“未记录”；费用为系统估算，非实际账单。</p>
  </section>
</template>

<script setup lang="ts">
import { computed } from "vue";
import { evaluationRate, observedCount, reportRate } from "../evaluationRate";
import type { LlmEvaluationReport } from "@/types";
import { estimatedCostText } from "@/utils/estimatedCost";

const props = defineProps<{ report: LlmEvaluationReport }>();
const observed = computed(() => observedCount(props.report.sampleCount, props.report.blockers));
const coverage = computed(() => {
  const r = props.report;
  return [
    { label: "全部样本", declared: r.sampleCount, actual: observed.value },
    { label: "来源仓库", declared: r.sourceRepositoryCount, actual: observedCount(r.sourceRepositoryCount, r.blockers, "REPOSITORY") },
    { label: "固定回归", declared: r.fixedRegressionSamples, actual: observedCount(r.fixedRegressionSamples, r.blockers, "FIXED_SPLIT") },
    { label: "滚动观察", declared: r.rollingObservationSamples, actual: observedCount(r.rollingObservationSamples, r.blockers, "ROLLING_SPLIT") }
  ];
});

const finiteNonNegative = (value: unknown): value is number =>
  typeof value === "number" && Number.isFinite(value) && value >= 0;
const count = (value: unknown) => finiteNonNegative(value) && Number.isSafeInteger(value)
  ? String(value) : "未记录";

function average(total: number, format: (value: number) => string) {
  const size = observed.value;
  if (size === 0) return "无法计算";
  if (!size || !finiteNonNegative(total)) return "未记录";
  return format(total / size);
}
const meanTokens = computed(() => average(props.report.totalTokens, value => value.toFixed(1)));
const meanCost = computed(() => average(props.report.totalCost, value =>
  value > 0 && value < 0.000001 ? "低于 ¥0.000001（估算）" : estimatedCostText(value)
));

const duration = (value: unknown) => finiteNonNegative(value)
  ? `${(value / 1000).toFixed(2)} 秒` : "未记录";
</script>

<style scoped>
.report-metrics { margin-top: 16px; }
.report-metrics-grid strong { margin-left: 8px; color: var(--el-color-warning-dark-2); }
.report-metrics p { color: var(--el-text-color-secondary); }
.report-metrics-grid { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 12px; }
.report-metrics-grid > div { min-width: 0; padding: 12px; border: 1px solid var(--el-border-color-lighter); border-radius: 8px; }
.report-metrics-grid dt { color: var(--el-text-color-secondary); }
.report-metrics-grid dd { margin: 8px 0 0; overflow-wrap: anywhere; }
@media (max-width: 600px) { .report-metrics-grid { grid-template-columns: minmax(0, 1fr); } }
</style>
