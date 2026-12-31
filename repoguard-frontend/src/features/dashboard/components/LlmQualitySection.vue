<template>
  <section class="dashboard-grid llm-quality-grid">
    <article class="dashboard-card chart-card chart-card--wide">
      <div class="quality-card-head">
        <h2>LLM 质量趋势</h2>
        <el-segmented
          :model-value="trendDays"
          :options="trendWindowOptions"
          size="small"
          :disabled="loading"
          @update:model-value="onTrendDaysChange"
        />
      </div>
      <DashboardModuleNotice :state="state" />
      <p v-if="warning && !loading" role="status">{{ warning }}</p>
      <ul v-if="qualityTrend.length" class="chart-inline-legend" aria-label="LLM 质量趋势图例">
        <li><span class="legend-swatch legend-swatch--task"></span>任务数</li>
        <li><span class="legend-swatch legend-swatch--parse"></span>解析率</li>
        <li><span class="legend-swatch legend-swatch--fallback"></span>兜底率</li>
        <li><span class="legend-swatch legend-swatch--partial"></span>部分补位率</li>
      </ul>
      <DeferredEChartPanel
        v-if="qualityTrend.length"
        accessible-label="LLM 质量趋势图"
        :option="qualityTrendOption"
        :summary="qualityTrendSummary"
      />
      <el-empty v-else class="chart-empty-state" description="暂无 LLM 质量趋势数据" />
    </article>
    <article class="dashboard-card">
      <h2>模型质量</h2>
      <DashboardModuleNotice :state="state" />
      <el-table :data="qualityByModel" class="rg-table" size="large" max-height="360" aria-label="模型质量统计">
        <el-table-column prop="model" label="模型" min-width="180" />
        <el-table-column prop="taskCount" label="任务" width="80" />
        <el-table-column prop="averageDuration" label="均耗时" width="100" />
        <el-table-column prop="averageTokens" label="均 Token" width="110" />
        <el-table-column prop="averageCost" label="均成本" width="120" />
        <el-table-column prop="parseSuccessRate" label="解析率" width="100" />
        <el-table-column prop="fallbackRate" label="兜底率" width="100" />
        <el-table-column prop="partialFallbackRate" label="补位率" width="100" />
        <el-table-column prop="validRate" label="有效率" width="100" />
        <el-table-column prop="falsePositiveRate" label="误报率" width="100" />
        <template #empty>
          <el-empty description="暂无模型质量数据" />
        </template>
      </el-table>
    </article>
    <article class="dashboard-card">
      <h2>仓库质量</h2>
      <DashboardModuleNotice :state="state" />
      <el-table :data="qualityByRepository" class="rg-table" size="large" max-height="360" aria-label="仓库质量统计">
        <el-table-column prop="repository" label="仓库" min-width="180" />
        <el-table-column prop="taskCount" label="任务" width="80" />
        <el-table-column prop="fallbackRate" label="兜底率" width="100" />
        <el-table-column prop="partialFallbackRate" label="补位率" width="100" />
        <el-table-column prop="validRate" label="有效率" width="100" />
        <el-table-column prop="falsePositiveRate" label="误报率" width="100" />
        <template #empty>
          <el-empty description="暂无仓库质量数据" />
        </template>
      </el-table>
    </article>
    <QualityReport />
    <ReviewEfficiencyPanel v-if="efficiency?.length" :rows="efficiency" :limited="efficiencyLimited" />
  </section>
</template>

<script setup lang="ts">
import { qualityWarning } from "../reviewEfficiency";
import { computed } from "vue";
import QualityReport from "./QualityReport.vue";
import ReviewEfficiencyPanel from "./ReviewEfficiencyPanel.vue";
import type { ReviewEfficiency } from "@/types";
import type { EChartsOption } from "echarts";
import DeferredEChartPanel from "@/components/DeferredEChartPanel.vue";
import DashboardModuleNotice from "./DashboardModuleNotice.vue";
import type { DashboardModuleState } from "../composables/useDashboardOverview";
import type { LlmQualityByModel, LlmQualityByRepository, LlmQualityTrendPoint } from "@/types";

interface TrendWindowOption {
  label: string;
  value: number;
}

const props = defineProps<{
  loading: boolean;
  efficiency?: ReviewEfficiency[];
  efficiencyLimited?: boolean;
  state?: DashboardModuleState;
  trendDays: number;
  trendWindowOptions: TrendWindowOption[];
  qualityTrend: LlmQualityTrendPoint[];
  qualityTrendOption: EChartsOption;
  qualityByModel: LlmQualityByModel[];
  qualityByRepository: LlmQualityByRepository[];
}>();

const warning = computed(() => qualityWarning(props.qualityTrend));
const qualityTrendSummary = computed(() =>
  props.qualityTrend
    .map((item) =>
      `${item.date} ${item.taskCount} 个任务，解析率 ${item.parseSuccessRate}，兜底率 ${item.fallbackRate}，部分补位率 ${item.partialFallbackRate}`
    )
    .join("；")
);

const emit = defineEmits<{
  trendDaysChange: [value: number];
}>();

const onTrendDaysChange = (value: string | number | boolean) => {
  emit("trendDaysChange", Number(value));
};
</script>
