import { effectScope } from "vue";
import { afterEach, expect, it, vi } from "vitest";
import { useRepositoryPolicy } from "./useRepositoryPolicy";

const api = vi.hoisted(() => ({
  createRepositorySuppression: vi.fn(),
  fetchRepositoryPolicyPreview: vi.fn(),
  fetchRepositorySuppressions: vi.fn(),
  activateRepositorySuppression: vi.fn(),
  revokeRepositorySuppression: vi.fn()
}));
vi.mock("@/api/config", () => api);
vi.mock("@/stores/authState", () => ({ canManage: { value: true } }));
vi.mock("element-plus", () => ({ ElMessage: { error: vi.fn(), success: vi.fn() } }));

const setup = () => {
  const scope = effectScope();
  const state = scope.run(useRepositoryPolicy)!;
  state.organization.value = "org";
  state.repository.value = "A";
  return { ...state, stop: () => scope.stop() };
};
const row = {
  organization: "org", repository: "A", status: "PROPOSED", id: 42, expiresAt: "2099-01-01T00:00:00Z"
};
afterEach(() => { vi.resetAllMocks(); });

it("rejects stale actions and ignores late list and preview responses across repository switches", async () => {
  const state = setup();
  try {
    api.fetchRepositorySuppressions.mockResolvedValueOnce([row, { ...row, id: 43, status: "ACTIVE" }]);
    await state.loadSuppressions();
    const [proposal, active] = state.suppressions.value;
    let release!: () => void;
    const pending = new Promise<void>(resolve => { release = resolve; });
    api.fetchRepositoryPolicyPreview.mockReturnValueOnce(pending.then(() => ({ rules: {} })));
    api.fetchRepositorySuppressions.mockReturnValueOnce(pending.then(() => [row]));
    const load = state.loadPolicy();
    state.repository.value = "B";
    await state.activate(proposal);
    await state.revoke(active);
    expect(api.activateRepositorySuppression).not.toHaveBeenCalled();
    expect(api.revokeRepositorySuppression).not.toHaveBeenCalled();
    release();
    await load;
    expect(state.suppressions.value).toEqual([]);
    expect(state.preview.value).toBeUndefined();
    expect(state.loading.value).toBe(false);
  } finally { state.stop(); }
});

it("submits an absolute expiry and ignores a save that finished after a switch", async () => {
  const state = setup();
  try {
    Object.assign(state.suppression, {
      ruleId: "RG-A", reason: "test", fileGlob: "src/**", expiresAt: new Date("2099-01-02T08:00:00+08:00")
    });
    const pending = state.createSuppression();
    expect(api.createRepositorySuppression).toHaveBeenCalledWith(expect.objectContaining({
      organization: "org", repository: "A", expiresAt: "2099-01-02T00:00:00.000Z"
    }));
    state.organization.value = "another";
    await pending;
    expect(api.fetchRepositorySuppressions).not.toHaveBeenCalled();
    expect(state.saving.value).toBe(false);
  } finally { state.stop(); }
});

it("allows only current, unexpired proposals and clears results when SHA changes", async () => {
  const state = setup();
  try {
    api.fetchRepositorySuppressions.mockResolvedValue([row, { ...row, id: 44, expiresAt: "2000-01-01T00:00:00Z" },
      { ...row, id: 45, repository: "B" }]);
    api.fetchRepositoryPolicyPreview.mockResolvedValue({ rules: {} });
    await state.loadPolicy();
    const [valid, expired, foreign] = state.suppressions.value;
    await state.activate(expired);
    await state.activate(foreign);
    await state.activate(valid);
    expect(api.activateRepositorySuppression).toHaveBeenCalledTimes(1);
    expect(api.activateRepositorySuppression).toHaveBeenCalledWith(42, expect.any(String));
    state.headSha.value = "changed";
    expect(state.preview.value).toBeUndefined();
    expect(state.suppressions.value).toEqual([]);
  } finally { state.stop(); }
});
