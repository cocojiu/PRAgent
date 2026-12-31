<template>
  <details class="dashboard-card quality-report">
    <summary>人工反馈与标注质量对比</summary>
    <p>选择同一范围、等长两期的脱敏 JSON 汇总。仅在当前页面计算，格式见 README。</p>
    <input aria-label="选择质量报告" type="file" accept=".json" @change="loadReport" />
    <button v-if="rows.length" type="button" @click="rows = []">清除报告</button>
    <p v-if="error" role="alert">{{ error }}</p>
    <template v-if="rows.length">
      <p>覆盖率含忽略。有效率、误报率只统计明确判定，采纳按有效中已确认修复计算。漏报只看人工标注的真实问题。</p>
      <p>少于 30 条判定请谨慎解读。缺少标注、费用或分母为零时显示 —。</p>
      <el-table :data="rows" max-height="420" class="rg-table" aria-label="两期质量对比">
        <el-table-column prop="key" label="分组" min-width="180" />
        <el-table-column prop="period" label="周期" width="65" />
        <el-table-column prop="findings" label="发现" />
        <el-table-column prop="coverage" label="反馈覆盖" min-width="95" />
        <el-table-column prop="judged" label="判定数" />
        <el-table-column prop="valid" label="有效率" />
        <el-table-column prop="falsePositive" label="误报率" />
        <el-table-column prop="adoption" label="采纳率" />
        <el-table-column prop="miss" label="漏报率" />
        <el-table-column prop="cost" label="元/有效发现" min-width="120" />
      </el-table>
    </template>
  </details>
</template>

<script setup lang="ts">
import { ref } from "vue";
import { compareQuality } from "../compareQuality";

const rows = ref<ReturnType<typeof compareQuality>>([]);
const error = ref("");
let revision = 0;
async function loadReport(event: Event) {
  const input = event.target as HTMLInputElement;
  const file = input.files?.[0];
  if (!file) return;
  input.value = "";
  const current = ++revision;
  rows.value = [];
  error.value = "";
  try {
    if (file.size > 1024 * 1024) throw new Error();
    const content = await file.text();
    if (current === revision) rows.value = compareQuality(JSON.parse(content));
  } catch {
    if (current === revision) error.value = "无法读取报告，请检查 1 MiB 限制、维度、重复分组与计数。";
  }
}
</script>

<style scoped>
.quality-report {
  grid-column: 1 / -1;
  min-width: 0;
}
summary { cursor: pointer; font-weight: 600; }
p { line-height: 1.6; font-size: 14px; }
</style>
