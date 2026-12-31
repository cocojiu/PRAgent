<template>
  <article v-loading="previewLoading || historyLoading" class="dashboard-card github-preview-card">
    <div class="card-title-row">
      <h2>GitHub 评论预览</h2>
      <el-button
        v-if="!githubCommentPreview"
        type="primary"
        plain
        :disabled="!canLoadGithubComments"
        :loading="previewLoading || historyLoading"
        @click="$emit('loadPreview')"
      >
        <Github :size="16" />
        加载预览
      </el-button>
      <el-button
        v-else
        type="primary"
        :disabled="!canManage || !canPublishGithubComments"
        :loading="publishingComments"
        @click="$emit('publish')"
      >
        <Github :size="16" />
        回写到 GitHub
      </el-button>
    </div>
    <el-alert
      v-if="archived"
      class="preview-alert"
      type="info"
      title="归档任务仅保留审查摘要，GitHub 评论预览和回写已关闭"
      show-icon
      :closable="false"
    />
    <el-alert
      v-if="humanReviewPublishBlockReason"
      class="preview-alert"
      type="warning"
      :title="humanReviewPublishBlockReason"
      show-icon
      :closable="false"
    />
    <el-alert
      v-if="previewError"
      class="preview-alert"
      type="warning"
      :title="previewError"
      show-icon
      :closable="false"
    />
    <template v-if="githubCommentPreview">
      <div v-if="writebackCheck" :class="['writeback-check', `writeback-check--${writebackCheck.level}`]">
        <div class="writeback-check-head">
          <span :class="`status-pill ${writebackCheckStatusClass}`">{{ writebackCheckStatusText }}</span>
          <span>任务仓库：{{ repositoryText(writebackCheck.taskOwner, writebackCheck.taskRepository) }}</span>
          <span>配置仓库：{{ repositoryText(writebackCheck.configuredOwner, writebackCheck.configuredRepository) }}</span>
        </div>
        <p v-for="message in writebackCheck.messages" :key="message">{{ message }}</p>
        <RouterLink
          v-if="writebackCheck.status !== 'ready'"
          class="writeback-check-link"
          :to="{ name: 'integrations' }"
        >
          前往集成配置
        </RouterLink>
      </div>
      <div class="comment-preview-summary">
        <span>总审查发现：{{ githubCommentPreview.totalFindings }}</span>
        <span>可回写：{{ githubCommentPreview.commentableCount }}</span>
        <span>已发布：{{ publishedCommentCount }}</span>
        <span>不可回写：{{ githubCommentPreview.blockedCount }}</span>
      </div>
      <div class="comment-preview-controls">
        <span class="count-badge">预览项：{{ githubCommentPreview.itemTotal }}</span>
        <el-switch
          :model-value="previewCommentableOnly"
          active-text="仅可回写"
          @change="$emit('previewCommentableOnlyChange', Boolean($event))"
        />
      </div>
      <div v-if="githubCommentPublishResult" class="comment-publish-summary">
        <template v-if="githubCommentPublishResult.status === 'queued'">
          <span :class="`status-pill ${publicationBatchStatusClass(githubCommentPublishResult.status)}`">
            {{ publicationBatchStatusText(githubCommentPublishResult.status) }}
          </span>
          <span v-if="githubCommentPublishResult.batchId">批次：#{{ githubCommentPublishResult.batchId }}</span>
          <span>审查发现：{{ githubCommentPublishResult.totalFindings }}</span>
        </template>
        <template v-else>
          <span>已尝试：{{ githubCommentPublishResult.attemptedCount }}</span>
          <span>成功：{{ githubCommentPublishResult.succeededCount }}</span>
          <span>失败：{{ githubCommentPublishResult.failedCount }}</span>
          <span>跳过：{{ githubCommentPublishResult.skippedCount }}</span>
        </template>
        <div
          v-if="githubCommentPublishResult.nextRetryAt || githubCommentPublishResult.lastError"
          class="publication-batch-note"
        >
          <span v-if="githubCommentPublishResult.nextRetryAt">
            下次重试：{{ formatDateTime(githubCommentPublishResult.nextRetryAt) }}
          </span>
          <span v-if="githubCommentPublishResult.lastError">
            {{ githubCommentPublishResult.lastError }}
          </span>
        </div>
      </div>
      <div v-if="renderedPreviewItems.length" class="comment-preview-list">
        <section
          v-for="item in renderedPreviewItems"
          :key="commentPreviewKey(item)"
          :class="['comment-preview-item', { blocked: !item.commentable }]"
        >
          <div class="comment-preview-head">
            <span :class="`risk-pill ${item.severity}`">{{ riskText(item.severity) }}</span>
            <code>{{ item.file }}</code>
            <span v-if="item.line" class="line-badge">L{{ item.line }}</span>
            <span class="count-badge">{{ commentTargetText(item.targetType) }}</span>
            <span :class="`status-pill ${findingFeedbackStatusClass(item.feedbackStatus)}`">
              {{ findingFeedbackStatusText(item.feedbackStatus) }}
            </span>
            <span :class="`status-pill ${item.published ? 'success' : item.commentable ? 'success' : 'warning'}`">
              {{ item.published ? "已发布" : item.commentable ? "可回写" : "需处理" }}
            </span>
          </div>
          <p v-if="!item.commentable" class="comment-preview-reason">{{ commentBlockReasonText(item.reason) }}</p>
          <a
            v-if="item.publicationUrl"
            class="comment-preview-link"
            :href="item.publicationUrl"
            target="_blank"
            rel="noopener noreferrer"
          >
            查看已发布评论
          </a>
          <pre :title="item.commentBody">{{ commentBodyPreview(item.commentBody) }}</pre>
        </section>
        <p v-if="hiddenPreviewItemCount" class="render-budget-note">
          当前页另有 {{ hiddenPreviewItemCount }} 条预览
        </p>
      </div>
      <el-empty v-else description="暂无评论草稿" />
      <el-pagination
        v-if="githubCommentPreview.itemTotal > githubCommentPreview.pageSize"
        class="detail-pagination"
        layout="prev, pager, next"
        :current-page="githubCommentPreview.page"
        :page-size="githubCommentPreview.pageSize"
        :total="githubCommentPreview.itemTotal"
        @current-change="$emit('previewPageChange', $event)"
      />
      <div v-if="githubCommentPublishResult?.items.length" class="comment-result-list">
        <section
          v-for="item in githubCommentPublishResult.items"
          :key="`${item.findingId ?? item.targetType}-${item.status}`"
          :class="['comment-result-item', publicationItemStatusClass(item.status)]"
        >
          <div>
            <strong>{{ item.file }}{{ item.line ? `:L${item.line}` : "" }}</strong>
            <span>{{ publishStatusText(item.status) }}</span>
          </div>
          <p>{{ publicationMessageText(item.message, item.status) }}</p>
          <div v-if="item.failureReason || item.failureSuggestion" class="publication-failure-note">
            <strong v-if="item.failureReason">{{ item.failureReason }}</strong>
            <span v-if="item.failureSuggestion">{{ item.failureSuggestion }}</span>
          </div>
          <a v-if="item.url" :href="item.url" target="_blank" rel="noopener noreferrer">查看 GitHub 评论</a>
        </section>
      </div>
      <el-alert
        v-if="historyError"
        class="preview-alert"
        type="warning"
        :title="historyError"
        show-icon
        :closable="false"
      />
      <div v-if="publicationHistoryBatches.length" class="comment-history">
        <div class="comment-history-title">
          <h3>回写历史</h3>
          <span>{{ publicationHistoryBatches.length }} 次</span>
        </div>
        <section v-for="batch in publicationHistoryBatches" :key="batch.batchId" class="comment-history-batch">
          <div class="comment-history-batch-head">
            <div>
              <strong>{{ formatDateTime(batch.createdAt) }}</strong>
              <span>回写批次耗时（含等待）{{ durationLabel(elapsed(batch.createdAt, batch.completedAt)) }}</span>
              <span :class="`status-pill ${publicationBatchStatusClass(batch.status)}`">
                {{ publicationBatchStatusText(batch.status) }}
              </span>
            </div>
            <div class="comment-history-counts">
              <span>尝试 {{ batch.attemptedCount }}</span>
              <span>成功 {{ batch.succeededCount }}</span>
              <span>失败 {{ batch.failedCount }}</span>
              <span>跳过 {{ batch.skippedCount }}</span>
            </div>
          </div>
          <div v-if="batch.nextRetryAt || batch.lastError" class="publication-batch-note">
            <span v-if="batch.nextRetryAt">下次重试：{{ formatDateTime(batch.nextRetryAt) }}</span>
            <span v-if="batch.lastError">{{ batch.lastError }}</span>
          </div>
          <el-button text @click="$emit('historyBatchToggle', batch.batchId)">
            {{ historyItems?.[batch.batchId]?.expanded ? "收起明细" : "查看明细" }}
            （{{ batch.itemsTotal ?? batch.items.length }} 条）
          </el-button>
          <div v-if="historyItems?.[batch.batchId]?.expanded" v-loading="historyItems[batch.batchId]?.loading" class="comment-history-items">
            <el-alert
              v-if="historyItems[batch.batchId]?.error"
              type="warning"
              :title="historyItems[batch.batchId]?.error"
              :closable="false"
              show-icon
            />
            <div
              v-for="(item, index) in historyItems[batch.batchId]?.items ?? []"
              :key="`${batch.batchId}-${historyItems[batch.batchId]?.page}-${index}`"
              :class="['comment-history-item', publicationItemStatusClass(item.status)]"
            >
              <div>
                <strong>{{ item.file || "PR 总评" }}{{ item.line ? `:L${item.line}` : "" }}</strong>
                <span>{{ publishStatusText(item.status) }}</span>
              </div>
              <p>{{ publicationMessageText(item.message, item.status) }}</p>
              <div v-if="item.failureReason || item.failureSuggestion" class="publication-failure-note">
                <strong v-if="item.failureReason">{{ item.failureReason }}</strong>
                <span v-if="item.failureSuggestion">{{ item.failureSuggestion }}</span>
              </div>
              <a v-if="item.url" :href="item.url" target="_blank" rel="noopener noreferrer">查看 GitHub 评论</a>
            </div>
            <el-empty v-if="!historyItems[batch.batchId]?.loading && !historyItems[batch.batchId]?.error && !historyItems[batch.batchId]?.items.length" description="暂无批次明细" />
            <div class="comment-history-counts">
              <span>第 {{ historyItems[batch.batchId]?.page }} 页，共 {{ historyItems[batch.batchId]?.total }} 条</span>
              <el-button
                :disabled="historyItems[batch.batchId]?.loading || (historyItems[batch.batchId]?.page ?? 1) <= 1"
                @click="$emit('historyItemsPageChange', batch.batchId, 'previous')"
              >上一页</el-button>
              <el-button
                :disabled="historyItems[batch.batchId]?.loading || !historyItems[batch.batchId]?.hasMore"
                @click="$emit('historyItemsPageChange', batch.batchId, 'next')"
              >下一页</el-button>
            </div>
          </div>
        </section>
      </div>
      <el-pagination
        v-if="historyTotal > historyPageSize"
        class="detail-pagination"
        layout="prev, pager, next"
        :current-page="historyPage"
        :page-size="historyPageSize"
        :total="historyTotal"
        @current-change="$emit('historyPageChange', $event)"
      />
      <el-empty v-else-if="!historyError && !publicationHistoryBatches.length" description="暂无回写历史" />
    </template>
    <el-empty v-else-if="!previewError" description="评论预览尚未加载">
      <el-button
        type="primary"
        plain
        :disabled="!canLoadGithubComments"
        :loading="previewLoading || historyLoading"
        @click="$emit('loadPreview')"
      >
        加载评论预览
      </el-button>
    </el-empty>
  </article>
</template>

<script setup lang="ts">
import { computed, watch } from "vue";
import { durationLabel, elapsed } from "../attemptTiming";
import Github from "@/components/icons/GithubIcon.vue";
import { RouterLink } from "vue-router";
import { formatDateTime } from "@/utils/dateTime";
import type { GithubCommentHistoryItemsState } from "../composables/useGithubCommentHistoryItems";
import {
  COMMENT_BODY_PREVIEW_CHARS,
  boundedDetailItems,
  hiddenDetailItemCount,
  observeDetailRegionRender,
  truncateDetailText
} from "../reviewDetailRenderBudget";
import type {
  FindingFeedbackStatus,
  GithubCommentPreview,
  GithubCommentPreviewItem,
  GithubCommentPublicationBatch,
  GithubCommentPublish,
  GithubCommentWritebackCheck,
  RiskLevel
} from "@/types";

const props = defineProps<{
  canManage: boolean;
  archived: boolean;
  canLoadGithubComments: boolean;
  canPublishGithubComments: boolean;
  previewLoading: boolean;
  historyLoading: boolean;
  publishingComments: boolean;
  humanReviewPublishBlockReason: string;
  previewError: string;
  historyError: string;
  historyPage: number;
  historyPageSize: number;
  historyTotal: number;
  historyItems?: Record<number, GithubCommentHistoryItemsState>;
  previewCommentableOnly: boolean;
  githubCommentPreview: GithubCommentPreview | null;
  githubCommentPublishResult: GithubCommentPublish | null;
  writebackCheck?: GithubCommentWritebackCheck;
  writebackCheckStatusClass: string;
  writebackCheckStatusText: string;
  publishedCommentCount: number;
  publicationHistoryBatches: GithubCommentPublicationBatch[];
  repositoryText: (owner?: string, repository?: string) => string;
  commentPreviewKey: (item: GithubCommentPreviewItem) => string | number;
  riskText: (risk: RiskLevel) => string;
  commentTargetText: (targetType: string) => string;
  findingFeedbackStatusClass: (status?: FindingFeedbackStatus | string) => string;
  findingFeedbackStatusText: (status?: FindingFeedbackStatus | string) => string;
  commentBlockReasonText: (reason?: string) => string;
  publicationItemStatusClass: (status: string) => string;
  publishStatusText: (status: string) => string;
  publicationMessageText: (message: string | undefined, status: string) => string;
  publicationBatchStatusClass: (status: string) => string;
  publicationBatchStatusText: (status: string) => string;
}>();

defineEmits<{
  loadPreview: [];
  historyPageChange: [page: number];
  historyBatchToggle: [batchId: number];
  historyItemsPageChange: [batchId: number, direction: "next" | "previous"];
  previewCommentableOnlyChange: [value: boolean];
  previewPageChange: [page: number];
  publish: [];
}>();

const previewItems = computed(() => props.githubCommentPreview?.items ?? []);
const renderedPreviewItems = computed(() => boundedDetailItems(previewItems.value));
const hiddenPreviewItemCount = computed(() => hiddenDetailItemCount(previewItems.value));
const commentBodyPreview = (value?: string) => truncateDetailText(value, COMMENT_BODY_PREVIEW_CHARS);

watch(
  () => [
    props.githubCommentPreview?.page,
    props.githubCommentPreview?.items.length,
    props.githubCommentPreview?.itemTotal
  ] as const,
  () => {
    if (!props.githubCommentPreview) {
      return;
    }
    void observeDetailRegionRender({
      region: "review-detail.comment-preview",
      operation: "fetchGithubCommentPreview",
      itemCount: renderedPreviewItems.value.length,
      totalCount: props.githubCommentPreview.itemTotal,
      startedAtMs: now()
    });
  },
  { flush: "post" }
);

const now = () => (typeof performance === "undefined" ? Date.now() : performance.now());
</script>
