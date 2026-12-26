import { computed, onScopeDispose, reactive, ref, watch } from "vue";
import { ElMessage } from "element-plus";
import {
  activateRepositorySuppression,
  createRepositorySuppression,
  fetchRepositoryPolicyPreview,
  fetchRepositorySuppressions,
  revokeRepositorySuppression
} from "@/api/config";
import { canManage } from "@/stores/authState";
import type {
  RepositoryPolicyPreviewResponse,
  RepositorySuppressionResponse
} from "@/types";

export function useRepositoryPolicy() {
  const organization = ref("");
  const repository = ref("");
  const headSha = ref("");
  const preview = ref<RepositoryPolicyPreviewResponse>();
  const suppressions = ref<RepositorySuppressionResponse[]>([]);
  const loading = ref(false);
  const saving = ref(false);
  const errorMessage = ref("");
  const suppression = reactive({
    ruleId: "",
    fileGlob: "",
    symbol: "",
    reason: "",
    expiresAt: new Date(Date.now() + 90 * 24 * 60 * 60 * 1000)
  });

  const ruleRows = computed(() => preview.value ? Object.values(preview.value.rules) : []);

  let scope = 0;
  let previewRequest = 0;
  let listRequest = 0;
  const now = ref(Date.now());
  const timer = setInterval(() => { now.value = Date.now(); }, 1000);
  onScopeDispose(() => {
    clearInterval(timer);
    scope++;
    previewRequest++;
    listRequest++;
  });

  watch([organization, repository, headSha], () => {
    scope++;
    previewRequest++;
    listRequest++;
    preview.value = undefined;
    suppressions.value = [];
    errorMessage.value = "";
    loading.value = false;
    saving.value = false;
  }, { flush: "sync" });

  const loadSuppressions = async () => {
    if (!organization.value || !repository.value) return;
    const request = ++listRequest;
    try {
      const rows = await fetchRepositorySuppressions(organization.value, repository.value);
      if (request === listRequest) suppressions.value = rows;
    } catch (error) {
      if (request === listRequest) ElMessage.error(error instanceof Error ? error.message : "加载提案失败");
    }
  };

  const loadPolicy = async () => {
    if (!organization.value || !repository.value) {
      errorMessage.value = "请先填写组织和仓库";
      return;
    }
    const request = ++previewRequest;
    loading.value = true;
    errorMessage.value = "";
    void loadSuppressions();
    try {
      const policy = await fetchRepositoryPolicyPreview(organization.value, repository.value, headSha.value || undefined);
      if (request === previewRequest) preview.value = policy;
    } catch (error) {
      if (request === previewRequest) errorMessage.value = error instanceof Error ? error.message : "策略预览失败";
    } finally {
      if (request === previewRequest) loading.value = false;
    }
  };

  const save = async (action: () => Promise<unknown>, success: string) => {
    if (saving.value || !canManage.value) return;
    const current = scope;
    saving.value = true;
    try {
      await action();
      if (current !== scope) return;
      ElMessage.success(success);
      await loadSuppressions();
    } catch (error) {
      if (current === scope) ElMessage.error(error instanceof Error ? error.message : "操作失败");
    } finally {
      if (current === scope) saving.value = false;
    }
  };

  const createSuppression = async () => {
    if (!organization.value || !repository.value) return;
    if (!suppression.ruleId || !suppression.reason || !suppression.expiresAt) {
      ElMessage.warning("请填写规则、原因和到期时间");
      return;
    }
    await save(() => createRepositorySuppression({
      organization: organization.value,
      repository: repository.value,
      ruleId: suppression.ruleId,
      fileGlob: suppression.fileGlob || undefined,
      symbol: suppression.symbol || undefined,
      reason: suppression.reason,
      expiresAt: suppression.expiresAt.toISOString()
    }), "抑制提案已提交");
  };

  const isCurrent = (row: RepositorySuppressionResponse) =>
    suppressions.value.includes(row)
    && row.organization.toLowerCase() === organization.value.trim().toLowerCase()
    && row.repository.toLowerCase() === repository.value.trim().toLowerCase();

  const expired = (row: RepositorySuppressionResponse) => !(Date.parse(row.expiresAt) > now.value);

  const activate = async (row: RepositorySuppressionResponse) => {
    now.value = Date.now();
    if (row.status !== "PROPOSED" || !isCurrent(row) || expired(row)) return;
    await save(() => activateRepositorySuppression(row.id, "仓库策略审查后激活"), "提案已激活");
  };

  const revoke = async (row: RepositorySuppressionResponse) => {
    if (row.status !== "ACTIVE" || !isCurrent(row)) return;
    await save(() => revokeRepositorySuppression(row.id, "仓库策略审查后撤销"), "提案已撤销");
  };

  return {
    organization, repository, headSha, preview, suppressions, loading, saving, errorMessage, suppression,
    ruleRows, loadPolicy, loadSuppressions, createSuppression, activate, revoke, expired, canManage
  };
}
