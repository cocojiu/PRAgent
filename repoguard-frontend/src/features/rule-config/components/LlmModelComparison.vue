<template>
  <details class="comparison">
    <summary>离线对比两个模型</summary>
    <p>同时选择同一批样本的两份脱敏 JSON 报告，每份最多 1 MiB。仅在本页读取，不上传、不调用模型。</p>
    <label><input v-model="sameModel" type="checkbox" @change="clear">同模型前后对比</label>
    <p>第一份为基准组，第二份为候选组。请核对下方文件顺序和计价口径。</p>
    <input type="file" accept=".json,application/json" multiple aria-label="选择两份模型报告" @change="load">
    <button v-if="result || error || busy" type="button" @click="clear">清除</button>
    <p v-if="busy" role="status">正在读取报告…</p>
    <p v-if="error" role="alert">{{ error }}</p>
    <template v-if="result">
      <p role="status">{{ result.dataset }}</p>
      <p>基准组「{{ names[0] }}」，候选组「{{ names[1] }}」。
        <button type="button" @click="swap">交换基准组与候选组</button>
      </p>
      <p v-if="result.warning">评估配置或代码版本不同或缺失，差异可能来自模型以外的因素。</p>
      <p v-if="result.regressions.length" role="alert">候选组质量退化，{{ result.regressions.join("，") }}。</p>
      <p>相对第一份报告，Token 变化 {{ result.tokenChange }}，估算费用变化 {{ result.costChange }}。</p>
      <p v-if="!sameModel">
        {{ result.eligible ? "低风险任务可将候选模型送交人工复核。" : "低风险任务暂不建议更换模型。" }}
        高风险任务保留已批准策略和复核流程。样本未按风险分层，不能据此自动切换。
      </p>
      <table>
        <caption>本地文件中的聚合指标</caption>
        <thead><tr><th scope="col">指标</th><th v-for="(name, i) in result.models" :key="i" scope="col">{{ name }}</th></tr></thead>
        <tbody>
          <tr v-for="[metric, a, b] in result.rows" :key="metric">
            <th scope="row">{{ metric }}</th><td>{{ a }}</td><td>{{ b }}</td>
          </tr>
        </tbody>
      </table>
      <p>仅依据文件内容，无法核实来源及最新授权。费用按原报告展示，请核对计价口径。结果不参与发布审批。</p>
    </template>
  </details>
</template>

<script setup lang="ts">
import { ref } from "vue";
import { compareModels } from "../modelComparison";

const sameModel = ref(false);
const result = ref<ReturnType<typeof compareModels>>();
const reverse = ref<ReturnType<typeof compareModels>>();
const names = ref<string[]>([]);
function swap() {
  [result.value, reverse.value] = [reverse.value, result.value];
  names.value.reverse();
}

const error = ref("");
const busy = ref(false);
let generation = 0;

function clear() {
  generation++;
  result.value = undefined;
  reverse.value = undefined;
  names.value = [];
  error.value = "";
  busy.value = false;
}

async function load(event: Event) {
  clear();
  const input = event.target as HTMLInputElement;
  const files = Array.from(input.files ?? []);
  input.value = "";
  const [first, second] = files;
  if (!first || !second || files.length !== 2 || files.some(file => file.size > 1024 * 1024)) {
    error.value = "请同时选择两份不超过 1 MiB 的 JSON 文件。";
    return;
  }
  const current = generation;
  busy.value = true;
  try {
    const [a, b] = await Promise.all([first.text(), second.text()]);
    if (current !== generation) return;
    reverse.value = compareModels(b, a, sameModel.value);
    result.value = compareModels(a, b, sameModel.value);
    names.value = [first.name, second.name];
  } catch (reason) {
    if (current === generation) error.value = reason instanceof Error && !(reason instanceof DOMException)
      ? reason.message : "文件读取失败，请重新选择。";
  } finally {
    if (current === generation) busy.value = false;
  }
}
</script>

<style scoped>
.comparison { padding: 14px; margin-block: 16px; background: var(--el-fill-color-lighter); border-radius: 8px; overflow-wrap: anywhere; }
summary { cursor: pointer; font-weight: 600; }
input { max-width: 100%; }
button { cursor: pointer; padding: 4px 12px; }
table { width: 100%; table-layout: fixed; border-collapse: collapse; font-variant-numeric: tabular-nums; }
caption { text-align: left; }
td, th { text-align: right; border-bottom: 1px solid var(--el-border-color); padding: 8px 4px; }
th:first-child { width: 26%; text-align: left; }
[role="alert"] { color: var(--el-color-danger); }
</style>
