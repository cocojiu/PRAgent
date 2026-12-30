<template>
  <div v-loading="loading" class="overview-page">
    <el-alert
      v-if="errorMessage"
      class="page-alert"
      type="error"
      :title="errorMessage"
      :description="moduleStates.summary.lastSuccessAt ? `当前显示上次成功数据：${moduleStates.summary.lastSuccessAt}` : undefined"
      show-icon
      :closable="false"
    />

    <PersonalOnboardingCard v-if="canManage" />

    <OperationsBoard
      v-if="deferredSectionsVisible"
      :services="systemHealth" :efficiency="efficiency" :limited="efficiencyLimited"
      :quality="llmQualityTrend" :quality-state="moduleStates.llmQuality" :health-state="moduleStates.systemHealth"
      @refresh="refreshBoard"
    />

    <MetricGrid
      :metrics="overviewMetricItems"
      :resolve-icon="getMetricIcon"
      :loading="loading || (!errorMessage && !moduleStates.summary.lastSuccessAt)"
    />

    <DashboardChartSection
      :review-trend="reviewTrend"
      :risk-distribution="riskDistribution"
      :rule-hits="ruleHits"
      :total-rule-hits="totalRuleHits"
      :trend-option="trendOption"
      :risk-option="riskOption"
      :module-states="moduleStates"
    />

    <template v-if="deferredSectionsVisible">
      <LlmQualitySection
        :loading="llmQualityLoading"
        :state="moduleStates.llmQuality"
        :trend-days="llmTrendDays"
        :trend-window-options="llmTrendWindowOptions"
        :quality-trend="llmQualityTrend"
        :efficiency="efficiency"
        :efficiency-limited="efficiencyLimited"
        :quality-trend-option="llmQualityTrendOption"
        :quality-by-model="llmQualityByModel"
        :quality-by-repository="llmQualityByRepository"
        @trend-days-change="updateLlmTrendDays"
      />

      <DashboardBottomSection
        :high-risk-reviews="highRiskReviews"
        :failed-rules="failedRules"
        :system-health="systemHealth"
        :last-health-check-at="lastHealthCheckAt"
        :loading="healthLoading"
        :high-risk-state="moduleStates.highRiskReviews"
        :rules-state="moduleStates.rules"
        :health-state="moduleStates.systemHealth"
        @refresh="loadSystemHealth"
      />
    </template>
  </div>
</template>

<script setup lang="ts">
import { computed, defineAsyncComponent, nextTick, onBeforeUnmount, onMounted, ref, watch } from "vue";
import { Clock, FileText, ShieldAlert, Wallet } from "@lucide/vue";
import MetricGrid from "@/components/MetricGrid.vue";
import { useMetricIcon } from "@/composables/useMetricIcon";
import DashboardChartSection from "@/features/dashboard/components/DashboardChartSection.vue";
import { useDashboardOverview } from "@/features/dashboard/composables/useDashboardOverview";
import {
  buildLlmQualityTrendOption,
  buildReviewTrendOption,
  buildRiskDistributionOption
} from "@/features/dashboard/overviewChartOptions";
import { recordRoutePerformanceMilestone } from "@/observability/frontendPerformanceDiagnosticsBridge";
import { routeNames } from "@/router/names";
import { canManage } from "@/stores/authState";
import { PersonalOnboardingCard } from "@/features/onboarding";

const LlmQualitySection = defineAsyncComponent(
  () => import("@/features/dashboard/components/LlmQualitySection.vue")
);
const OperationsBoard = defineAsyncComponent(
  () => import("@/features/dashboard/components/OperationsBoard.vue")
);
const DashboardBottomSection = defineAsyncComponent(
  () => import("@/features/dashboard/components/DashboardBottomSection.vue")
);
const metricIconMap = {
  blue: FileText,
  red: ShieldAlert,
  green: Wallet,
  orange: Clock
} as const;

const getMetricIcon = useMetricIcon(metricIconMap, FileText);
const {
  loading,
  moduleLoading,
  llmQualityLoading,
  healthLoading,
  errorMessage,
  moduleStates,
  lastHealthCheckAt,
  llmTrendDays,
  llmTrendWindowOptions,
  overviewMetricItems,
  reviewTrend,
  riskDistribution,
  ruleHits,
  totalRuleHits,
  highRiskReviews,
  failedRules,
  systemHealth,
  llmQualityByModel,
  llmQualityByRepository,
  llmQualityTrend,
  efficiency,
  efficiencyLimited,
  loadOverview,
  loadDashboardModules,
  loadDeferredModules,
  loadLlmQuality,
  loadSystemHealth,
  updateLlmTrendDays
} = useDashboardOverview();

function refreshBoard() {
  void loadSystemHealth();
  void loadLlmQuality();
}

onMounted(() => {
  void loadOverview({ deferModules: true });
});

const deferredSectionsVisible = ref(false);
let pageDisposed = false;
let firstPaintFrame: number | undefined;
let secondPaintFrame: number | undefined;
let deferredIdleHandle: number | undefined;
let deferredTimer: ReturnType<typeof setTimeout> | undefined;

const loadPrimaryModulesAfterPaint = () => {
  if (pageDisposed) return;
  firstPaintFrame = window.requestAnimationFrame(() => {
    firstPaintFrame = undefined;
    if (pageDisposed) return;
    secondPaintFrame = window.requestAnimationFrame(() => {
      secondPaintFrame = undefined;
      if (pageDisposed) return;
      void loadDashboardModules();
    });
  });
};

const activateDeferredSections = () => {
  deferredIdleHandle = undefined;
  deferredTimer = undefined;
  if (pageDisposed || deferredSectionsVisible.value) {
    return;
  }
  deferredSectionsVisible.value = true;
  void loadDeferredModules();
  void loadSystemHealth();
};

const scheduleDeferredSections = () => {
  if (pageDisposed || deferredSectionsVisible.value || deferredIdleHandle !== undefined || deferredTimer !== undefined) {
    return;
  }
  if ("requestIdleCallback" in window) {
    deferredIdleHandle = window.requestIdleCallback(activateDeferredSections, { timeout: 1200 });
    return;
  }
  deferredTimer = setTimeout(activateDeferredSections, 300);
};

watch(loading, async (isLoading, wasLoading) => {
  if (wasLoading && !isLoading && !errorMessage.value) {
    await nextTick();
    if (pageDisposed) return;
    recordRoutePerformanceMilestone(routeNames.overview, "summary-ready");
    loadPrimaryModulesAfterPaint();
  }
});

watch(moduleLoading, async (isLoading, wasLoading) => {
  if (wasLoading && !isLoading) {
    await nextTick();
    if (pageDisposed) return;
    if ([moduleStates.reviewTrend, moduleStates.riskDistribution, moduleStates.rules].every(state => !state.error)) {
      recordRoutePerformanceMilestone(routeNames.overview, "data-ready");
    }
    scheduleDeferredSections();
  }
});

const trendOption = computed(() => buildReviewTrendOption(reviewTrend.value));

const riskOption = computed(() => buildRiskDistributionOption(riskDistribution.value));

const llmQualityTrendOption = computed(() => buildLlmQualityTrendOption(llmQualityTrend.value));

onBeforeUnmount(() => {
  pageDisposed = true;
  if (firstPaintFrame !== undefined) {
    window.cancelAnimationFrame(firstPaintFrame);
  }
  if (secondPaintFrame !== undefined) {
    window.cancelAnimationFrame(secondPaintFrame);
  }
  if (deferredIdleHandle !== undefined && "cancelIdleCallback" in window) {
    window.cancelIdleCallback(deferredIdleHandle);
  }
  if (deferredTimer !== undefined) {
    clearTimeout(deferredTimer);
  }
});
</script>
