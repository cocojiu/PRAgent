import type { MetricColor, RiskLevel } from "./shared";

export interface DashboardMetric {
  label: string;
  value: string;
  trend: string;
  trendType: "period" | "share" | "share-danger" | "up" | "up-danger" | "down";
  color: MetricColor;
}

export interface ReviewTrendPoint {
  date: string;
  value: number;
}

export interface ChartSlice {
  name: string;
  value: number;
  color: string;
  percent?: string;
}

export interface HighRiskReview {
  title: string;
  repository: string;
  riskLevel: RiskLevel;
  ruleHits: number;
  reviewedAt: string;
  status: string;
}

export interface FailedRuleStat {
  name: string;
  count: number;
  trend: string;
  direction: "none" | "up" | "down";
  percent: string;
}

export interface SystemHealthItem {
  name: string;
  status: string;
}

export interface LlmQualityByModel {
  model: string;
  taskCount: number;
  averageDuration: string;
  averageTokens: string;
  averageCost: string;
  parseSuccessRate: string;
  fallbackRate: string;
  partialFallbackRate: string;
  validRate: string;
  falsePositiveRate: string;
}

export interface LlmQualityByRepository {
  repository: string;
  taskCount: number;
  fallbackRate: string;
  partialFallbackRate: string;
  validRate: string;
  falsePositiveRate: string;
}

export interface LlmQualityTrendPoint {
  date: string;
  taskCount: number;
  parseSuccessRate: string;
  fallbackRate: string;
  partialFallbackRate: string;
}

export interface ReviewEfficiency {
  dimension: "total" | "day" | "model" | "repository";
  label: string;
  tasks: number;
  pullRequests: number;
  calls: number;
  uncertain: number;
  missing: number;
  accountedCost?: string | null;
  p50Seconds?: number | null;
  p95Seconds?: number | null;
  reused: number;
  missed: number;
  sameHead: number;
  bypassed: number;
  savedTokens: number;
  savedCost?: string | null;
}

export interface DashboardOverview {
  efficiency?: ReviewEfficiency[];
  efficiencyLimited?: boolean;
  overviewMetrics: DashboardMetric[];
  reviewTrend: ReviewTrendPoint[];
  riskDistribution: ChartSlice[];
  ruleHits: Required<ChartSlice>[];
  highRiskReviews: HighRiskReview[];
  failedRules: FailedRuleStat[];
  systemHealth: SystemHealthItem[];
  llmQualityByModel: LlmQualityByModel[];
  llmQualityByRepository: LlmQualityByRepository[];
  llmQualityTrend: LlmQualityTrendPoint[];
}

export interface DashboardRules {
  ruleHits: Required<ChartSlice>[];
  failedRules: FailedRuleStat[];
}

export interface DashboardLlmQuality {
  efficiency?: ReviewEfficiency[];
  efficiencyLimited?: boolean;
  byModel: LlmQualityByModel[];
  byRepository: LlmQualityByRepository[];
  trend: LlmQualityTrendPoint[];
}
