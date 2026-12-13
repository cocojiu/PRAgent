<template>
  <div v-loading="loading" class="detail-page">
    <el-alert v-if="errorMessage" class="page-alert" type="error" :title="errorMessage" show-icon :closable="false" />

    <template v-if="selectedTask">
      <el-alert
        v-if="pollErrorMessage"
        class="page-alert"
        type="warning"
        :title="pollErrorMessage"
        show-icon
        :closable="false"
      />

      <div class="detail-header">
        <div>
          <button class="back-link" type="button" @click="goBack">
            <ArrowLeft :size="18" />
            返回审查任务
          </button>
          <div class="detail-title-row">
            <h1>PR #{{ selectedTask.prNumber }} - {{ selectedTask.title }}</h1>
            <span :class="`status-pill ${statusClass(selectedTask.status)}`">{{ statusText(selectedTask.status) }}</span>
            <span :class="`risk-pill ${selectedTask.riskLevel}`">任务风险 · {{ riskText(selectedTask.riskLevel) }}</span>
            <el-tooltip :content="assessmentStatusDescription(selectedTask.assessmentStatus)" placement="top">
              <span :class="`status-pill ${assessmentStatusClass(selectedTask.assessmentStatus)}`">
                {{ assessmentStatusText(selectedTask.assessmentStatus) }}
              </span>
            </el-tooltip>
          </div>
          <p class="detail-meta">
            <Github :size="20" />
            {{ selectedTask.organization }} / {{ selectedTask.repository }}
            <span>创建时间：{{ formatDateTime(selectedTask.createdAt) }}</span>
            <span>创建方式：{{ sourceText(selectedTask.source) }}</span>
            <span>触发来源：{{ sourceText(selectedTask.triggerSource) }}</span>
          </p>
          <p class="refresh-meta">
            <RefreshCw :size="15" :class="{ 'refresh-icon-spinning': silentRefreshing }" />
            <span>{{ refreshStatusText }}</span>
          </p>
        </div>
        <div class="detail-actions">
          <el-button size="large" :loading="silentRefreshing" @click="refreshDetail">
            <RefreshCw :size="16" />
            刷新
          </el-button>
          <el-button size="large" @click="openPrUrl">
            在 GitHub 查看
            <ExternalLink :size="16" />
          </el-button>
          <el-tooltip :content="retryTooltip">
            <span>
              <el-button
                type="primary"
                size="large"
                :disabled="!canManage || !canRetryTask"
                :loading="retryingTask"
                @click="confirmRetryReview"
              >
                <RefreshCw :size="16" />
                {{ retryButtonText }}
              </el-button>
            </span>
          </el-tooltip>
        </div>
      </div>

      <section v-if="failureReason" class="failure-banner">
        <div class="failure-banner-main">
          <span class="failure-banner-icon"><ShieldAlert :size="22" /></span>
          <div>
            <span>{{ failureBannerTitle }}</span>
            <strong>{{ failureReason }}</strong>
            <p v-if="failureSuggestion">{{ failureSuggestion }}</p>
          </div>
        </div>
        <el-button
          type="primary"
          :disabled="!canManage || !canRetryTask"
          :loading="retryingTask"
          @click="confirmRetryReview"
        >
          <RefreshCw :size="16" />
          {{ retryButtonText }}
        </el-button>
      </section>

      <el-alert
        v-if="archiveNotice"
        class="page-alert"
        type="info"
        :title="archiveNotice"
        show-icon
        :closable="false"
      />

      <ReviewDetailKpiGrid
        :task="selectedTask"
        :started-at="formatDateTime(reviewTimeline[0]?.time ?? selectedTask.createdAt)"
        :finding-count="findingTotal"
        :changed-file-count="changedFileTotal"
      />

      <div class="detail-layout">
        <main class="detail-main">
          <ReviewDetailSummaryCard
            :task="selectedTask"
            :finding-count="findingTotal"
            :finding-counts="findingCounts"
            :risk-profile="riskProfile"
            :status-text="statusText"
            :risk-text="riskText"
            :change-type-text="changeTypeText"
          />

          <ReviewDetailAttemptComparisonCard
            :attempts="attemptComparisonAttempts"
            :comparison="attemptComparisonResult"
            :error="attemptComparisonError"
            :loading="attemptComparisonLoading"
            :page="attemptComparisonPage"
            :page-size="attemptComparisonPageSize"
            @page-change="loadAttemptComparison"
          />

          <ReviewDetailHumanReviewCard
            :can-manage="canManageHotTask"
            :can-submit-human-review="canSubmitHumanReview && !isArchivedTask"
            :human-review-status-class="humanReviewStatusClass"
            :human-review-status-text="humanReviewStatusText"
            :submitting-human-review="submittingHumanReview"
            :task="selectedTask"
            @submit="submitHumanReviewDecision"
          />

          <ReviewDetailCiSarifGuide v-if="canManageHotTask" :key="selectedTask.id" :task-id="selectedTask.id" />

          <ReviewMemberAssignmentCard
            v-if="canReadCodeowners && selectedTask.status === 'pending_human_review' && !isArchivedTask"
            :key="selectedTask.id"
            :task-id="selectedTask.id"
            :head-sha="selectedTask.commit"
            @assigned="refreshDetail()"
          />

          <CodeownersRecommendationCard
            v-if="canReadCodeowners && selectedTask.status === 'pending_human_review' && !isArchivedTask"
            :key="selectedTask.id"
            :task-id="selectedTask.id"
            :head-sha="selectedTask.commit"
            @assigned="refreshDetail()"
          />

          <ReviewDetailFindingsCard
            :can-manage="canManageHotTask"
            :archived="isArchivedTask"
            :feedback-saving-id="feedbackSavingId"
            :findings="reviewFindings"
            :loaded="findingsLoaded || isArchivedTask"
            :loading="findingsLoading"
            :current-page="findingsPage"
            :page-size="DETAIL_SECTION_PAGE_SIZE"
            :total="findingTotal"
            :source-filter="findingsSource"
            :risk-text="riskText"
            :finding-feedback-status-class="findingFeedbackStatusClass"
            :finding-feedback-status-text="findingFeedbackStatusText"
            @load="loadFindingsFirstPage"
            @source-change="setFindingsSource"
            @feedback="submitFindingFeedback"
            @page-change="loadFindingsPage"
          />

          <ReviewDetailGithubCommentsCard
            :can-manage="canManageHotTask"
            :archived="isArchivedTask"
            :can-load-github-comments="canLoadGithubComments"
            :can-publish-github-comments="canPublishGithubComments"
            :preview-loading="previewLoading"
            :history-loading="historyLoading"
            :publishing-comments="publishingComments"
            :human-review-publish-block-reason="humanReviewPublishBlockReason"
            :preview-error="previewError"
            :history-error="historyError"
            :history-page="historyPage"
            :history-page-size="historyPageSize"
            :history-total="publicationHistoryTotal"
            :history-items="historyItems"
            :preview-commentable-only="previewCommentableOnly"
            :github-comment-preview="githubCommentPreview"
            :github-comment-publish-result="githubCommentPublishResult"
            :writeback-check="writebackCheck"
            :writeback-check-status-class="writebackCheckStatusClass"
            :writeback-check-status-text="writebackCheckStatusText"
            :published-comment-count="publishedCommentCount"
            :publication-history-batches="publicationHistoryBatches"
            :repository-text="repositoryText"
            :comment-preview-key="commentPreviewKey"
            :risk-text="riskText"
            :comment-target-text="commentTargetText"
            :finding-feedback-status-class="findingFeedbackStatusClass"
            :finding-feedback-status-text="findingFeedbackStatusText"
            :comment-block-reason-text="commentBlockReasonText"
            :publication-item-status-class="publicationItemStatusClass"
            :publish-status-text="publishStatusText"
            :publication-message-text="publicationMessageText"
            :publication-batch-status-class="publicationBatchStatusClass"
            :publication-batch-status-text="publicationBatchStatusText"
            @load-preview="loadGithubCommentData"
            @history-page-change="loadGithubCommentPublicationHistoryPage"
            @history-batch-toggle="toggleGithubCommentHistoryBatch"
            @history-items-page-change="changeGithubCommentHistoryItemsPage"
            @preview-commentable-only-change="loadGithubCommentPreviewCommentableOnly"
            @preview-page-change="loadGithubCommentPreviewPage"
            @publish="confirmPublishGithubComments"
          />

          <ReviewPublicationResolutionPanel v-if="canManageHotTask" :key="selectedTask.id" :task-id="selectedTask.id" @resolved="loadGithubCommentData" />

          <ReviewDetailFilesSection
            :archived="isArchivedTask"
            :missing-tests="missingTests"
            :changed-files="changedFilesWithFindingCounts"
            :missing-tests-loaded="missingTestsLoaded || isArchivedTask"
            :changed-files-loaded="changedFilesLoaded || isArchivedTask"
            :missing-tests-loading="missingTestsLoading"
            :changed-files-loading="changedFilesLoading"
            :missing-tests-page="missingTestsPage"
            :changed-files-page="changedFilesPage"
            :page-size="DETAIL_SECTION_PAGE_SIZE"
            :missing-tests-total="missingTestTotal"
            :changed-files-total="changedFileTotal"
            :change-type-text="changeTypeText"
            @missing-tests-load="loadMissingTestsFirstPage"
            @changed-files-load="loadChangedFilesFirstPage"
            @missing-tests-page-change="loadMissingTestsPage"
            @changed-files-page-change="loadChangedFilesPage"
          />
        </main>

        <ReviewDetailSidePanel
          :task="selectedTask"
          :timeline="localizedTimeline"
          :timeline-loaded="timelineLoaded || localizedTimeline.length > 0"
          :timeline-loading="timelineLoading"
          :llm-model-text="llmModelText"
          :llm-parse-status-text="llmParseStatusText"
          :llm-parse-status-class="llmParseStatusClass"
          :llm-duration-text="llmDurationText"
          :llm-token-usage-text="llmTokenUsageText"
          :llm-cost-text="llmCostText"
          :status-reason="statusReason"
          :status-text="statusText"
          :status-class="statusClass"
          :risk-text="riskText"
          :chunk-aggregate-risk-text="chunkAggregateRiskText"
          :chunk-reason-text="chunkReasonText"
          :consume-status-text="consumeStatusText"
          @timeline-load="loadTimelineItems"
        />
      </div>
    </template>
    <el-empty v-else-if="!loading" :description="emptyDescription">
      <el-button type="primary" plain @click="goBack">返回列表</el-button>
      <el-button :loading="loading" @click="loadDetail">重新加载</el-button>
    </el-empty>
  </div>
</template>

<script setup lang="ts">
import "@/features/review-detail/reviewDetail.css";
import ReviewMemberAssignmentCard from "@/features/review-detail/components/ReviewMemberAssignmentCard.vue";
import CodeownersRecommendationCard from "@/features/review-detail/components/CodeownersRecommendationCard.vue";
import { enterpriseEditionEnabled } from "@/config/edition";
import ReviewDetailCiSarifGuide from "@/features/review-detail/components/ReviewDetailCiSarifGuide.vue";
import { computed } from "vue";
import { ArrowLeft, ExternalLink, RefreshCw, ShieldAlert } from "@lucide/vue";
import ReviewPublicationResolutionPanel from "@/features/review-detail/components/ReviewPublicationResolutionPanel.vue";
import Github from "@/components/icons/GithubIcon.vue";
import { canManage, currentUser } from "@/stores/authState";
import { useRoute, useRouter } from "vue-router";
import { routeNames } from "@/router/names";
import {
  DETAIL_SECTION_PAGE_SIZE,
  ReviewDetailFilesSection,
  ReviewDetailFindingsCard,
  ReviewDetailGithubCommentsCard,
  ReviewDetailHumanReviewCard,
  ReviewDetailKpiGrid,
  ReviewDetailSidePanel,
  ReviewDetailSummaryCard,
  ReviewDetailAttemptComparisonCard,
  changeTypeText,
  chunkAggregateRiskText,
  chunkReasonText,
  commentBlockReasonText,
  commentPreviewKey,
  commentTargetText,
  consumeStatusText,
  findingFeedbackStatusClass,
  findingFeedbackStatusText,
  publicationBatchStatusClass,
  publicationBatchStatusText,
  publicationItemStatusClass,
  publicationMessageText,
  publishStatusText,
  refreshStatusText as mapRefreshStatusText,
  repositoryText,
  sourceText,
  useReviewDetailViewModel,
  useReviewDetailDerivedCollections,
  useReviewDetailLlmDisplay,
  writebackCheckStatusText as mapWritebackCheckStatusText
} from "@/features/review-detail";
import {
  assessmentStatusClass,
  assessmentStatusDescription,
  assessmentStatusText
} from "@/utils/assessment";
import { riskText } from "@/utils/risk";
import { statusClass, statusText } from "@/utils/status";
import { formatDateTime } from "@/utils/dateTime";

const canReadCodeowners = computed(() => enterpriseEditionEnabled
  && new Set(["ADMIN", "PLATFORM_ADMIN", "TENANT_ADMIN", "REVIEWER"]).has(currentUser.value?.role?.toUpperCase() || ""));

const MAX_POLL_FAILURES = 3;

const router = useRouter();
const route = useRoute();

const {
  canManageHotTask,
  canPublishGithubComments,
  canRetryTask,
  failureReason,
  confirmRetryReview,
  retryingTask,
  canSubmitHumanReview,
  humanReviewPublishBlockReason,
  humanReviewStatusClass,
  humanReviewStatusText,
  submittingHumanReview,
  submitHumanReviewDecision,
  loadGithubCommentPreviewPage,
  loadGithubCommentPreviewCommentableOnly,
  loadGithubCommentPublicationHistoryPage,
  toggleGithubCommentHistoryBatch,
  changeGithubCommentHistoryItemsPage,
  feedbackSavingId,
  submitFindingFeedback,
  confirmPublishGithubComments,
  loadGithubCommentData,
  githubCommentPreview,
  githubCommentPublishResult,
  historyError,
  historyPage,
  historyPageSize,
  historyLoading,
  historyItems,
  previewError,
  previewCommentableOnly,
  previewLoading,
  publicationHistoryBatches,
  publicationHistoryTotal,
  publishedCommentCount,
  publishingComments,
  writebackCheck,
  errorMessage,
  progressConnectionState,
  currentPollIntervalSeconds,
  lastRefreshedAt,
  loading,
  loadDetail,
  pollErrorMessage,
  pollFailureCount,
  refreshDetail,
  selectedTask,
  silentRefreshing,
  isTerminalTask,
  isArchivedTask,
  isSupersededTask,
  canLoadGithubComments,
  attemptComparisonAttempts,
  attemptComparisonResult,
  attemptComparisonError,
  attemptComparisonLoading,
  attemptComparisonPage,
  attemptComparisonPageSize,
  changedFilesLoaded,
  changedFilesLoading,
  changedFilesPage,
  findingsLoaded,
  findingsLoading,
  findingsPage,
  findingsSource,
  loadChangedFilesFirstPage,
  loadChangedFilesPage,
  loadFindingsFirstPage,
  loadFindingsPage,
  setFindingsSource,
  loadMissingTestsFirstPage,
  loadMissingTestsPage,
  loadTimelineItems,
  missingTestsLoaded,
  missingTestsLoading,
  missingTestsPage,
  timelineLoaded,
  timelineLoading,
  loadAttemptComparison
} = useReviewDetailViewModel({ getTaskId: () => Number(route.params.id) });
const emptyDescription = computed(() => (errorMessage.value ? "审查详情加载失败" : "未找到审查任务"));
const shouldPollTask = computed(() => Boolean(selectedTask.value && !isTerminalTask.value));
const failureSuggestion = computed(() => selectedTask.value?.failureSuggestion ?? "");
const failureBannerTitle = computed(() => isSupersededTask.value ? "审查已过期" : "审查失败");
const retryButtonText = computed(() => isSupersededTask.value ? "按最新提交重评" : "重试");
const archiveNotice = computed(() => {
  if (!selectedTask.value?.archived) {
    return "";
  }
  const parts = ["该审查任务已归档，当前展示摘要、计数和归档索引信息"];
  if (selectedTask.value.archivedAt) {
    parts.push(`归档时间：${formatDateTime(selectedTask.value.archivedAt)}`);
  }
  if (selectedTask.value.archiveCleanupBatchId) {
    parts.push(`清理批次：#${selectedTask.value.archiveCleanupBatchId}`);
  }
  if (selectedTask.value.archiveBackupReference) {
    parts.push(`备份引用：${selectedTask.value.archiveBackupReference}`);
  }
  return parts.join("；");
});
const {
  changedFiles,
  changedFilesWithFindingCounts,
  findingCounts,
  localizedTimeline,
  missingTests,
  reviewFindings,
  reviewTimeline,
  riskProfile,
  statusReason
} = useReviewDetailDerivedCollections({
  failureReason,
  selectedTask
});
const findingTotal = computed(() => selectedTask.value?.findingTotal ?? reviewFindings.value.length);
const missingTestTotal = computed(() => selectedTask.value?.missingTestTotal ?? missingTests.value.length);
const changedFileTotal = computed(() => selectedTask.value?.changedFileTotal ?? changedFiles.value.length);
const {
  llmCostText,
  llmDurationText,
  llmModelText,
  llmParseStatusClass,
  llmParseStatusText,
  llmTokenUsageText
} = useReviewDetailLlmDisplay({
  selectedTask
});
const retryTooltip = computed(() => {
  if (!canRetryTask.value) {
    return "仅失败或已过期任务支持重试";
  }
  if (isSupersededTask.value) {
    return failureSuggestion.value || "读取 PR 最新提交并重新审查";
  }
  return failureSuggestion.value || "重新入队执行审查";
});
const refreshStatusText = computed(() => {
  return mapRefreshStatusText({
    connectionState: progressConnectionState.value,
    currentPollIntervalSeconds: currentPollIntervalSeconds.value,
    lastRefreshedAt: lastRefreshedAt.value,
    pollErrorMessage: pollErrorMessage.value,
    pollFailureCount: pollFailureCount.value,
    selectedTaskStatus: selectedTask.value?.status,
    shouldPollTask: shouldPollTask.value,
    silentRefreshing: silentRefreshing.value,
    maxPollFailures: MAX_POLL_FAILURES
  });
});

const writebackCheckStatusText = computed(() => {
  return writebackCheck.value ? mapWritebackCheckStatusText(writebackCheck.value.status) : "";
});

const writebackCheckStatusClass = computed(() => {
  const level = writebackCheck.value?.level;
  if (level === "success") {
    return "success";
  }
  if (level === "warning") {
    return "warning";
  }
  return "danger";
});

const goBack = () => {
  if (route.query.from === "calibration") {
    void router.push({
      name: routeNames.rules,
      query: typeof route.query.calibrationRule === "string"
        ? { calibrationRule: route.query.calibrationRule }
        : {}
    });
    return;
  }
  void router.push({ name: routeNames.tasks });
};

const openPrUrl = () => {
  if (selectedTask.value?.prUrl) {
    window.open(selectedTask.value.prUrl, "_blank", "noopener,noreferrer");
  }
};

</script>
