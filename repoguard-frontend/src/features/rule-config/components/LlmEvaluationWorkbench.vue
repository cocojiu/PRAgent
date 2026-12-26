<template>
  <section class="dashboard-card evaluation-workbench-card">
    <div class="policy-governance-heading">
      <div>
        <h2>真实 PR 质量评估工作台</h2>
        <p>仅展示服务端生成的不可变聚合报告；原始 PR、补丁、Prompt 和供应商响应不会写入系统。</p>
      </div>
      <div class="evaluation-actions">
        <el-button :loading="loading" @click="loadReports">刷新报告</el-button>
        <el-button v-if="selectedReport && selectedReport.lifecycleStatus !== 'DELETED'" :disabled="exporting" @click="downloadReport('json')">导出 JSON</el-button>
        <el-button v-if="selectedReport && selectedReport.lifecycleStatus !== 'DELETED'" :disabled="exporting" @click="downloadReport('html')">导出 HTML</el-button>
        <el-button
          v-if="selectedReport && selectedReport.lifecycleStatus !== 'FROZEN' && selectedReport.lifecycleStatus !== 'DELETED'"
          type="warning"
          plain
          @click="transitionLifecycle('FREEZE')"
        >冻结报告</el-button>
        <el-button
          v-if="selectedReport && selectedReport.lifecycleStatus === 'ACTIVE'"
          type="danger"
          plain
          @click="transitionLifecycle('REVOKE_AUTHORIZATION')"
        >撤销授权</el-button>
        <el-button
          v-if="selectedReport && selectedReport.lifecycleStatus !== 'DELETED'"
          type="danger"
          plain
          @click="transitionLifecycle('DELETE')"
        >软删除</el-button>
      </div>
    </div>

    <LlmModelComparison />
    <div class="evaluation-run-panel" aria-label="查看已有评估或诊断">
      <p>输入运行 ID，查看已保存的评估或诊断结果；不会启动新运行或调用模型。</p>
      <div class="evaluation-run-form">
        <el-input v-model="lookupRunId" :maxlength="64" placeholder="已有运行 ID" aria-label="已有运行 ID" />
        <el-button :loading="lookupLoading" :disabled="runLoading || runCancelling" @click="loadExistingRun">查看已有运行</el-button>
      </div>
    </div>
    <div class="evaluation-run-panel" aria-label="启动真实 PR 评估">
      <p>新运行按人民币单价估算，非实际账单；失败或取消可能包含保守预算预留。历史报告不换算币种，0 不代表免费。未配置单价时费用上限无法约束真实账单，请同时设置 token 和时长上限。</p>
      <div class="evaluation-run-heading">
        <strong>运行外部真实 PR 评估</strong>
        <span>数据目录必须由平台管理员预置在受控根目录下，系统不会上传或持久化源码。</span>
      </div>
      <p v-if="selectedReport && !diagnosticMode" role="status">{{ budgetHint(selectedReport, runForm.maxTokens, runForm.maxCost) }}</p>
      <p v-if="diagnosticMode">盲测目录仅支持指定样本诊断。结果只显示发现和位置，需使用独立评分表核对，不计入命中或误报统计。</p>
      <el-switch v-model="diagnosticMode" active-text="指定样本诊断（不生成质量报告）" @change="compactPrompt = extendedChunkOutput = false" />
      <div v-if="diagnosticMode">
        <el-switch v-model="compactPrompt" active-text="试用精简提示（仅主审和分块）" />
        <el-switch v-model="extendedChunkOutput" active-text="试用 2,048 Token 分块输出" />
        <p>仅适用于通义千问 qwen3.7-plus。开启后分块思考预算固定为 256 Token，单次预算预留增加，整批上限不变。更改设置请使用新运行幂等键。</p>
        <p>同批样本共享令牌和费用上限。建议将小样本排在前面，最大并发设为 1，后续样本可用剩余预算。</p>
        <p>分块输出截断后，该样本停止发起新的分块和复核，已发出的请求仍可能计费。</p>
        <p>对照时保持样本和预算一致，切换提示后请使用新的运行幂等键。每次启动均可能产生模型费用。</p>
      </div>
      <el-input
        v-if="diagnosticMode" v-model="sampleIdsText" type="textarea"
        placeholder="输入受控数据集中的样本 ID，以换行或逗号分隔" aria-label="诊断样本 ID"
      />
      <div class="evaluation-run-form run-limits">
        <el-input v-model="runForm.runKey" placeholder="运行幂等键" aria-label="运行幂等键" />
        <el-input v-model="runForm.dataDirectory" placeholder="受控数据目录相对路径" aria-label="受控数据目录" />
        <div class="run-limit"><span>最大并发</span><el-input-number v-model="runForm.maxConcurrency" :min="1" :max="8" controls-position="right" aria-label="最大并发" /></div>
        <div class="run-limit"><span>最大 Token 数</span><el-input-number v-model="runForm.maxTokens" :min="1" :max="1000000" controls-position="right" aria-label="最大令牌数" /></div>
        <div class="run-limit"><span>最大估算费用（元）</span><el-input-number v-model="runForm.maxCost" :min="0" :precision="4" :step="1" controls-position="right" aria-label="最大估算费用（人民币）" /></div>
        <div class="run-limit"><span>最长运行时间（秒）</span><el-input-number v-model="runForm.maxDurationSeconds" :min="1" :max="3600" controls-position="right" aria-label="最大时长秒数" /></div>
        <el-button type="primary" :loading="runLoading" :disabled="lookupLoading || runCancelling" @click="startRun">{{ diagnosticMode ? "启动诊断" : "启动评估" }}</el-button>
      </div>
      <el-alert
        v-if="activeRun"
        class="evaluation-run-status"
        :type="activeRun.diagnostics && activeRun.status === 'COMPLETE' && activeRun.completedSamples < activeRun.totalSamples ? 'warning' : runAlertType(activeRun.status)"
        :title="`${activeRun.diagnostics ? '诊断' : '评估'} ${activeRun.runKey}：${activeRun.status}`"
        :closable="false"
      >
        <template #default>
          <span>
            <span>运行 ID：{{ activeRun.runId }} · </span>
            {{ activeRun.completedSamples }} / {{ activeRun.totalSamples || "待加载" }} {{ activeRun.diagnostics ? "个成功样本" : "个样本" }}，
            {{ activeRun.totalTokens }} tokens，费用 {{ estimatedCostText(activeRun.totalCost) }}
            <span v-if="activeRun.failureCode"> · {{ activeRun.failureCode }}</span>
            <span v-if="activeRun.reportId"> · 报告 #{{ activeRun.reportId }}</span>
            <span v-if="runUpdatedAt"> · 状态更新 {{ formatDate(runUpdatedAt) }}</span>
          </span>
          <el-button
            v-if="activeRun.status === 'QUEUED' || activeRun.status === 'RUNNING'"
            size="small"
            :loading="runCancelling"
            :disabled="runLoading || lookupLoading"
            type="danger"
            plain
            @click="cancelRun"
          >取消运行</el-button>
        </template>
      </el-alert>
      <p v-if="activeRun?.payloadPurgedAt">该运行的过期诊断载荷已于 {{ formatDate(activeRun.payloadPurgedAt) }} 清理；汇总和幂等键仍保留，重复提交不会再次调用模型。</p>
      <template v-if="activeRun?.diagnostics">
        <p v-if="activeRun.diagnostics.extendedChunkOutput">分块输出上限 2,048 Token，思考预算 256 Token</p>
        <p>主审与分块提示版本：{{ activeRun.diagnostics.promptVersion ?? "历史记录未提供" }}</p>
        <p>诊断仅用于排查，不生成正式质量报告。逐样本用量为系统记录值；未知费用和中断请求不代表免费，运行合计可能包含保守预算预留。</p>
        <p v-if="activeRun.diagnostics.budgetStop" role="status">
          {{ budgetStopText(activeRun.diagnostics.budgetStop) }}
        </p>
        <p v-for="summary in sourceSummary(activeRun.diagnostics.samples)" :key="summary">{{ summary }}</p>
        <el-table :data="activeRun.diagnostics.samples" row-key="sampleId" aria-label="逐样本诊断">
          <el-table-column prop="sampleId" label="样本 ID" />
          <el-table-column label="执行状态">
            <template #default="{ row }">{{ sampleStatus(row) }}</template>
          </el-table-column>
          <el-table-column label="标注对比" min-width="200">
            <template #default="{ row }">
              {{ diagnosticOutcome(row) }}
              <div v-if="locationText(row)">{{ locationText(row) }}</div>
            </template>
          </el-table-column>
          <el-table-column label="模型 / 规则发现" min-width="150">
            <template #default="{ row }">
              {{ row.llmFindingCount ?? "—" }} / {{ row.ruleFindingCount ?? "—" }}
              <div v-if="inputSummary(row)">{{ inputSummary(row) }}</div>
              <div v-if="candidateFlow(row)">{{ candidateFlow(row) }}</div>
              <span v-if="row.excludedModelCount">（模型候选中排除 {{ row.excludedModelCount }} 条）</span>
              <span v-if="row.predictedFinding && !row.findingSignals?.length">（未记录详情）</span>
            </template>
          </el-table-column>
          <el-table-column prop="failureCode" label="失败类型" />
          <el-table-column
            v-if="activeRun.diagnostics.samples.some(sample => sample.truncations?.length)"
            label="输出截断（每次调用，Token）" min-width="300"
          >
            <template #default="{ row }">
              <div v-for="(item, index) in row.truncations" :key="index">{{ truncationText(item) }}</div>
              <span v-if="!row.truncations?.length">—</span>
            </template>
          </el-table-column>
          <el-table-column label="记录 tokens">
            <template #default="{ row }">{{ row.usageSource === "UNKNOWN" && !row.totalTokens ? "—" : row.totalTokens }}</template>
          </el-table-column>
          <el-table-column label="用量来源"><template #default="{ row }">{{ llmUsageSourceText(row.usageSource) }}</template></el-table-column>
          <el-table-column label="缓存输入"><template #default="{ row }">{{ row.costSnapshot?.cachedInputTokens ?? '未知' }}</template></el-table-column>
          <el-table-column label="估算费用"><template #default="{ row }">{{ estimatedCostText(row.estimatedCost) }}</template></el-table-column>
          <el-table-column label="计价来源" min-width="240"><template #default="{ row }"><span :title="row.costSnapshot?.pricingVersion">{{ llmCostSourceText(row.costSnapshot) }}</span></template></el-table-column>
        </el-table>
        <template v-for="sample in activeRun.diagnostics.samples" :key="sample.sampleId">
          <details v-if="sample.removedCandidates?.length">
            <summary>{{ sample.sampleId }} · 复核移除明细（展示 {{ sample.removedCandidates.length }} 条，最多 10 条）</summary>
            <p>以下是复核器给出的移除依据，不计入保留发现。文件序号从 1 开始。</p>
            <ol>
              <li v-for="(item, index) in sample.removedCandidates" :key="index">{{ removalText(item) }}</li>
            </ol>
          </details>
          <details v-if="sample.findingSignals?.length">
            <summary>{{ sample.sampleId }} · 发现详情（{{ sample.findingSignals.length }} 条，最多展示前 10 条）</summary>
            <p>文件序号从 1 开始，按受控样本中的文件顺序排列。数量与详情保留原始发现。计入标注对比仅表示该候选参与样本判定，不能证明缺陷成立。单条发现需对照原始改动复核。问题与触发条件线索按关键词归类，证据行表示模型引用位置，比较判定候选表示补丁中使用该变量的比较位置，均不改变评分。</p>
            <ol>
              <li v-for="(item, index) in sample.findingSignals" :key="index">{{ findingText(item, sample) }}</li>
            </ol>
          </details>
        </template>
      </template>
      <el-button v-if="activeRun" :disabled="runLoading || lookupLoading || runCancelling" @click="beginPolling">刷新运行状态</el-button>
    </div>

    <el-alert
      v-if="errorMessage"
      class="page-alert"
      type="error"
      :title="errorMessage"
      show-icon
      :closable="false"
    />

    <el-table
      v-loading="loading"
      :data="reports"
      class="rg-table evaluation-report-table"
      size="small"
      row-key="id"
      highlight-current-row
      aria-label="LLM 评估报告列表"
      @current-change="selectReport"
    >
      <el-table-column label="报告" min-width="190">
        <template #default="{ row }">
          <div class="evaluation-report-cell">
            <strong>#{{ row.id }} · {{ row.model }}</strong>
            <span>{{ row.provider }} · {{ row.datasetId }}@{{ row.datasetVersion }}</span>
          </div>
        </template>
      </el-table-column>
      <el-table-column label="清单样本 / 分片" width="130">
        <template #default="{ row }">{{ row.sampleCount }} / {{ row.fixedRegressionSamples }}+{{ row.rollingObservationSamples }}</template>
      </el-table-column>
      <el-table-column label="精确率 / 召回率" width="180">
        <template #default="{ row }">{{ reportRate(row, 'precision') }} / {{ reportRate(row, 'recall') }}</template>
      </el-table-column>
      <el-table-column label="锚点 / 重复 / 解析失败" width="245">
        <template #default="{ row }">{{ reportRate(row, 'anchorRate') }} / {{ reportRate(row, 'duplicateRate') }} / {{ reportRate(row, 'parseFailureRate') }}</template>
      </el-table-column>
      <el-table-column label="门禁" width="110">
        <template #default="{ row }">
          <el-tag :type="reportGateType(row)">
            {{ reportGateLabel(row) }}
          </el-tag>
        </template>
      </el-table-column>
      <el-table-column label="生命周期" width="160">
        <template #default="{ row }">
          <el-tag :type="lifecycleTag(row.lifecycleStatus)">{{ row.lifecycleStatus }}</el-tag>
          <small v-if="row.expiresAt" class="evaluation-expiry">到期 {{ formatDate(row.expiresAt) }}</small>
        </template>
      </el-table-column>
      <el-table-column label="操作" width="130" fixed="right">
        <template #default="{ row }">
          <el-button size="small" type="primary" plain @click.stop="selectReport(row)">查看报告</el-button>
        </template>
      </el-table-column>
      <template #empty><el-empty description="暂无服务端评估报告" /></template>
    </el-table>

    <el-alert
      v-if="selectedReport"
      class="evaluation-report-detail"
      :type="selectedReport.status === 'PROVISIONAL' ? 'info' : selectedReport.eligible && !selectedReport.blockers.length ? 'success' : 'warning'"
      :title="reportDetailTitle(selectedReport)"
      show-icon
      :closable="false"
    >
      <template #default>
        <span>
          报告指纹：{{ selectedReport.reportKey }} · 版本提交：{{ selectedReport.codeRevision }} ·
          保留 {{ selectedReport.retentionDays }} 天
        </span>
      </template>
    </el-alert>
    <LlmEvaluationHistory v-if="selectedReport" :current="selectedReport" :reports="reports" />
    <LlmEvaluationReportMetrics v-if="selectedReport" :report="selectedReport" />
  </section>
</template>

<script setup lang="ts">
import { budgetStopText, candidateFlow, diagnosticOutcome, findingText, inputSummary, locationText, removalText, sourceSummary, sampleStatus, truncationText } from "../diagnosticOutcome";
import { blockerSummary, budgetHint, checkExport } from "../evaluationHistory";
import LlmEvaluationHistory from "./LlmEvaluationHistory.vue";
import LlmModelComparison from "./LlmModelComparison.vue";
import { reportRate } from "../evaluationRate";
import { selectedEvaluationSampleIds } from "../composables/useLlmModelReleaseCenter";
import LlmEvaluationReportMetrics from "./LlmEvaluationReportMetrics.vue";
import { estimatedCostText } from "@/utils/estimatedCost";
import { llmCostSourceText, llmUsageSourceText } from "@/features/review-detail/reviewDetailDisplayMappers";
import { onMounted, onUnmounted, ref } from "vue";
import { ElMessage } from "element-plus/es/components/message/index.mjs";
import {
  cancelLlmEvaluationRun,
  exportLlmEvaluationReport,
  fetchLlmEvaluationRun,
  fetchLlmEvaluationReports,
  startLlmEvaluationRun,
  transitionLlmEvaluationReportLifecycle
} from "@/api/config";
import type { LlmEvaluationReport, LlmEvaluationRun, LlmEvaluationRunRequest } from "@/types";
import { getErrorMessage } from "@/utils/errors";

const reports = ref<LlmEvaluationReport[]>([]);
const selectedReport = ref<LlmEvaluationReport | null>(null);
const loading = ref(false);
const errorMessage = ref("");
const runLoading = ref(false);
const runCancelling = ref(false);
const runUpdatedAt = ref("");
const lookupRunId = ref("");
const lookupLoading = ref(false);
const diagnosticMode = ref(false);
const compactPrompt = ref(false);
const extendedChunkOutput = ref(false);
const sampleIdsText = ref("");
const activeRun = ref<LlmEvaluationRun | null>(null);
const runForm = ref<LlmEvaluationRunRequest>({
  runKey: "",
  dataDirectory: "",
  maxConcurrency: 2,
  maxTokens: 100000,
  maxCost: 100,
  maxDurationSeconds: 1800
});
let pollTimer: number | undefined;
let runStateVersion = 0;
let reportStateVersion = 0;
let disposed = false;
let pollFailures = 0;
let pollController: AbortController | undefined;
let actionController: AbortController | undefined;
let reportController: AbortController | undefined;
const isRunning = (run: LlmEvaluationRun | null) => !!run && ["QUEUED", "RUNNING"].includes(run.status);
const isCurrent = (version: number, controller: AbortController) =>
  !disposed && version === runStateVersion && !controller.signal.aborted;

const loadReports = async () => {
  const version = ++reportStateVersion;
  reportController?.abort();
  const controller = new AbortController();
  reportController = controller;
  loading.value = true;
  errorMessage.value = "";
  try {
    const result = await fetchLlmEvaluationReports(50, { signal: controller.signal });
    if (disposed || version !== reportStateVersion || controller.signal.aborted) return;
    reports.value = result;
    selectedReport.value = reports.value[0] ?? null;
  } catch (error) {
    if (!disposed && version === reportStateVersion && !controller.signal.aborted) {
      errorMessage.value = getErrorMessage(error, "评估报告加载失败");
    }
  } finally {
    if (!disposed && version === reportStateVersion) loading.value = false;
  }
};

const selectReport = (report: LlmEvaluationReport | null) => {
  selectedReport.value = report;
};

const loadExistingRun = async () => {
  const runId = lookupRunId.value.trim();
  if (!runId || runId.length > 64) {
    errorMessage.value = "请输入有效的已有运行 ID";
    return;
  }
  const version = invalidateRun();
  const controller = new AbortController();
  actionController = controller;
  activeRun.value = null;
  runUpdatedAt.value = "";
  lookupLoading.value = true;
  errorMessage.value = "";
  try {
    const result = await fetchLlmEvaluationRun(runId, { signal: controller.signal });
    if (!isCurrent(version, controller)) return;
    activeRun.value = result;
    runUpdatedAt.value = new Date().toISOString();
    lookupRunId.value = result.runId;
    if (isRunning(result)) beginPolling();
  } catch (error) {
    if (isCurrent(version, controller)) errorMessage.value = getErrorMessage(error, "已有运行加载失败");
  } finally {
    if (isCurrent(version, controller)) lookupLoading.value = false;
  }
};

const startRun = async () => {
  const version = invalidateRun();
  const controller = new AbortController();
  actionController = controller;
  runLoading.value = true;
  errorMessage.value = "";
  try {
    const sampleIds = selectedEvaluationSampleIds(diagnosticMode.value, sampleIdsText.value);
    const result = await startLlmEvaluationRun({ ...runForm.value, sampleIds,
      extendedChunkOutput: diagnosticMode.value && extendedChunkOutput.value ? true : undefined,
      compactPrompt: diagnosticMode.value && compactPrompt.value ? true : undefined }, { signal: controller.signal });
    if (!isCurrent(version, controller)) return;
    activeRun.value = result;
    runUpdatedAt.value = new Date().toISOString();
    if (isRunning(result)) beginPolling();
  } catch (error) {
    if (isCurrent(version, controller)) errorMessage.value = getErrorMessage(error, "评估运行启动失败");
  } finally {
    if (isCurrent(version, controller)) runLoading.value = false;
  }
};

const refreshRun = async () => {
  if (disposed || !activeRun.value || document.hidden || (pollController && !pollController.signal.aborted)) return;
  const runId = activeRun.value.runId;
  const version = runStateVersion;
  const controller = new AbortController();
  pollController = controller;
  try {
    const result = await fetchLlmEvaluationRun(runId, { signal: controller.signal });
    if (!isCurrent(version, controller) || activeRun.value?.runId !== runId) return;
    if (!isRunning(activeRun.value) && isRunning(result)) return;
    const wasRunning = isRunning(activeRun.value);
    activeRun.value = result;
    runUpdatedAt.value = new Date().toISOString();
    pollFailures = 0;
    errorMessage.value = "";
    if (!isRunning(result)) {
      stopPolling();
      if (wasRunning && activeRun.value.status === "COMPLETE") {
        ElMessage.success(activeRun.value.diagnostics ? "诊断运行结束，请查看逐样本结果" : "评估运行完成，报告已生成");
        if (activeRun.value.reportId) await loadReports();
      }
    }
  } catch (error) {
    if (!isCurrent(version, controller) || activeRun.value?.runId !== runId) return;
    pollFailures++;
    errorMessage.value = getErrorMessage(error, "评估运行状态加载失败");
  } finally {
    if (pollController === controller) pollController = undefined;
    if (!disposed && version === runStateVersion && isRunning(activeRun.value) && !document.hidden && pollFailures < 4) {
      stopPolling();
      pollTimer = window.setTimeout(() => void refreshRun(), Math.min(30000, 2000 * 2 ** pollFailures));
    }
  }
};

const beginPolling = () => {
  stopPolling();
  pollFailures = 0;
  void refreshRun();
};

const stopPolling = () => {
  if (pollTimer !== undefined) {
    window.clearTimeout(pollTimer);
    pollTimer = undefined;
  }
};

const invalidateRun = () => {
  runStateVersion++;
  stopPolling();
  pollController?.abort();
  actionController?.abort();
  pollFailures = 0;
  runLoading.value = false;
  lookupLoading.value = false;
  runCancelling.value = false;
  return runStateVersion;
};

const handleVisibility = () => {
  if (document.hidden) {
    stopPolling();
    pollController?.abort();
  } else if (isRunning(activeRun.value)) beginPolling();
};

const cancelRun = async () => {
  if (!activeRun.value) return;
  const runId = activeRun.value.runId;
  const version = invalidateRun();
  const controller = new AbortController();
  actionController = controller;
  runCancelling.value = true;
  try {
    const result = await cancelLlmEvaluationRun(runId, { signal: controller.signal });
    if (!isCurrent(version, controller)) return;
    activeRun.value = result;
    runUpdatedAt.value = new Date().toISOString();
    if (isRunning(result)) beginPolling();
    else ElMessage.success("评估运行已结束");
  } catch (error) {
    if (!isCurrent(version, controller)) return;
    ElMessage.error(getErrorMessage(error, "评估运行取消失败"));
    if (isRunning(activeRun.value)) beginPolling();
  } finally {
    if (isCurrent(version, controller)) runCancelling.value = false;
  }
};

const runAlertType = (status: string) => {
  if (status === "COMPLETE") return "success";
  if (status === "FAILED" || status === "CANCELLED") return "warning";
  return "info";
};

const reportGateLabel = (report: LlmEvaluationReport) => {
  if (report.status === "PROVISIONAL") return "PROVISIONAL";
  return report.eligible && !report.blockers.length ? "PASS" : "BLOCKED";
};

const reportGateType = (report: LlmEvaluationReport) => {
  if (report.status === "PROVISIONAL") return "info";
  return report.eligible && !report.blockers.length ? "success" : "warning";
};

const reportDetailTitle = (report: LlmEvaluationReport) => {
  if (report.status === "PROVISIONAL") {
    const limitation = "小样本验收报告仅供观察、比较和导出，不能作为模型发布证据";
    return report.blockers.length
      ? `${limitation}；报告生成时的质量阻断：${blockerSummary(report)}`
      : limitation;
  }
  return report.blockers.length
    ? blockerSummary(report)
    : "报告满足当前质量门禁，可作为模型发布证据";
};

const exporting = ref(false);
const downloadReport = async (format: "json" | "html") => {
  const report = selectedReport.value;
  if (!report || report.lifecycleStatus === "DELETED" || exporting.value) return;
  exporting.value = true;
  try {
    const exported = await exportLlmEvaluationReport(report.id, format);
    await checkExport(exported, report.id, format);
    if (disposed || selectedReport.value !== report) return;
    const urlApi = URL;
    const url = urlApi.createObjectURL(new Blob([exported.content], { type: format === "html" ? "text/html" : "application/json" }));
    const anchor = document.createElement("a");
    anchor.href = url;
    anchor.download = `repoguard-evaluation-${exported.reportId}.${format}`;
    try {
      anchor.click();
    } finally {
      window.setTimeout(() => urlApi.revokeObjectURL(url), 1000);
    }
  } catch (error) {
    if (!disposed) ElMessage.error(getErrorMessage(error, "评估报告导出失败"));
  } finally {
    exporting.value = false;
  }
};

const transitionLifecycle = async (action: "FREEZE" | "REVOKE_AUTHORIZATION" | "DELETE") => {
  if (!selectedReport.value) return;
  const reason = window.prompt("请输入生命周期操作原因（最多 512 字）", "评估工作台治理操作")?.trim();
  if (!reason) return;
  const secondApprover = window.prompt("如需双人审批，请输入第二位管理员账号（管理员可留空）")?.trim();
  try {
    await transitionLlmEvaluationReportLifecycle(selectedReport.value.id, {
      action,
      reason,
      secondApprover: secondApprover || undefined,
      idempotencyKey: `${action.toLowerCase()}-${selectedReport.value.id}-${Date.now()}`
    });
    ElMessage.success("评估报告生命周期已更新");
    await loadReports();
  } catch (error) {
    ElMessage.error(getErrorMessage(error, "评估报告生命周期操作失败"));
  }
};

const formatDate = (value?: string) => value ? new Date(value).toLocaleString() : "";
const lifecycleTag = (status: string) => {
  if (status === "ACTIVE") return "success";
  if (status === "DELETED" || status === "AUTHORIZATION_REVOKED") return "danger";
  return "warning";
};

onMounted(() => { document.addEventListener("visibilitychange", handleVisibility); void loadReports(); });
onUnmounted(() => {
  disposed = true;
  invalidateRun();
  reportStateVersion++;
  reportController?.abort();
  document.removeEventListener("visibilitychange", handleVisibility);
});
</script>

<style scoped>
.run-limits {
  display: flex;
  flex-wrap: wrap;
  align-items: end;
  gap: 12px;
  margin-block: 12px;
}
.run-limit {
  display: grid;
  gap: 4px;
  color: var(--el-text-color-regular);
  font-size: 14px;
}
</style>
