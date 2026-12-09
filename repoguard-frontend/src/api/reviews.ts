import { apiRequest, type ApiRequestOptions } from "@/api/contracts";
import type {
  FindingFeedbackRequest,
  HumanReviewRequest
} from "@/api/generated/reviewDetailTypes";
import type {
  ManualReviewRequest,
  ReviewQuery,
  ReviewTaskListSummaryQuery
} from "@/types";

/**
 * 查询评审任务列表，参数与后端只读 API 保持一致。
 */
export const fetchReviews = (query: ReviewQuery, options?: ApiRequestOptions) =>
  apiRequest("fetchReviews", query, options);

/**
 * 查询当前筛选条件下的任务聚合指标，筛选口径与列表接口同源。
 */
export const fetchReviewListSummary = (query: ReviewTaskListSummaryQuery, options?: ApiRequestOptions) =>
  apiRequest("fetchReviewListSummary", query, options);

/**
 * 查询单个评审任务首屏 summary；findings/files/missing-tests/timeline 通过分页接口加载。
 */
export const fetchReviewDetail = (id: number, options?: ApiRequestOptions) =>
  apiRequest("fetchReviewDetail", { id }, options);

export const fetchReviewFindings = (
  id: number,
  params?: {
    page?: number;
    pageSize?: number;
    severity?: string;
    category?: string;
    feedbackStatus?: string;
    source?: string;
  },
  options?: ApiRequestOptions
) => apiRequest("fetchReviewFindings", { id, ...params }, options);

export const fetchReviewChangedFiles = (
  id: number,
  params?: { page?: number; pageSize?: number; hasFinding?: boolean },
  options?: ApiRequestOptions
) => apiRequest("fetchReviewChangedFiles", { id, ...params }, options);

export const fetchReviewMissingTests = (
  id: number,
  params?: { page?: number; pageSize?: number },
  options?: ApiRequestOptions
) => apiRequest("fetchReviewMissingTests", { id, ...params }, options);

export const fetchReviewTimeline = (
  id: number,
  params?: { limit?: number },
  options?: ApiRequestOptions
) => apiRequest("fetchReviewTimeline", { id, ...params }, options);

export const fetchReviewExecutionSummary = (taskId: number, attemptId: number) =>
  apiRequest("fetchReviewExecutionSummary", { taskId, attemptId });

export const fetchReviewExecutionAttempts = (taskId: number, options?: ApiRequestOptions) =>
  apiRequest("fetchReviewExecutionAttempts", { taskId }, options);

export const fetchReviewExecutionAttemptResult = (
  taskId: number,
  attemptId: number,
  params?: { page?: number; pageSize?: number }
) => apiRequest("fetchReviewExecutionAttemptResult", { taskId, attemptId, ...params });

export const fetchReviewAttemptComparison = (
  taskId: number,
  candidateAttemptId: number,
  params?: { baselineAttemptId?: number; page?: number; pageSize?: number },
  options?: ApiRequestOptions
) => apiRequest("fetchReviewAttemptComparison", { taskId, candidateAttemptId, ...params }, options);

export const fetchReviewRepositories = (options?: ApiRequestOptions) =>
  apiRequest("fetchReviewRepositories", undefined, options);

export const fetchReviewStatus = (id: number, options?: ApiRequestOptions) =>
  apiRequest("fetchReviewStatus", { id }, options);

export const fetchGithubCommentPreview = (
  id: number,
  params?: { page?: number; pageSize?: number; commentableOnly?: boolean },
  options?: ApiRequestOptions
) => apiRequest("fetchGithubCommentPreview", { id, ...params }, options);

export const fetchGithubCommentPublicationHistory = (
  id: number,
  params?: { page?: number; pageSize?: number; status?: string }
) => apiRequest("fetchGithubCommentPublicationHistory", { id, ...params });

export const fetchGithubCommentPublicationBatches = (
  id: number,
  params?: { page?: number; pageSize?: number; status?: string },
  options?: ApiRequestOptions
) => apiRequest("fetchGithubCommentPublicationBatches", { id, ...params }, options);

export const fetchGithubCommentPublicationItems = (
  id: number,
  batchId: number,
  params?: { afterId?: number; pageSize?: number },
  options?: ApiRequestOptions
) => apiRequest("fetchGithubCommentPublicationItems", { id, batchId, ...params }, options);

export const publishGithubComments = (id: number) =>
  apiRequest("publishGithubComments", { id });

export const submitHumanReview = (id: number, payload: HumanReviewRequest) =>
  apiRequest("submitHumanReview", { id, payload });

export const updateFindingFeedback = (id: number, findingId: number, payload: FindingFeedbackRequest) =>
  apiRequest("updateFindingFeedback", { id, findingId, payload });

export const retryReview = (id: number) =>
  apiRequest("retryReview", { id });

export const fetchGithubPullRequestOptions = () =>
  apiRequest("fetchGithubPullRequestOptions", undefined);

export const triggerManualReview = (payload: ManualReviewRequest) =>
  apiRequest("triggerManualReview", payload);
