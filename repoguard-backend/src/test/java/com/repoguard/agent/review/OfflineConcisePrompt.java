package com.repoguard.agent.review;

import com.repoguard.agent.entity.ReviewTask;

/** Offline candidate. Keep the production schema, evidence and verification prompt byte-for-byte. */
final class OfflineConcisePrompt extends LlmReviewPromptBuilder {
    static final String VERSION = LlmReviewVersions.PROMPT + "-concise-offline-v1";

    @Override
    String buildPrompt(ReviewTask task, PullRequestDiff diff, LlmReviewContext context) {
        String original = super.buildPrompt(task, diff, context);
        int schema = original.indexOf("只返回下列严格 JSON 对象：");
        if (schema < 0) throw new IllegalStateException("Review the candidate against the new schema");
        return """
            审查协议版本：%s
            输出 Schema 版本：%s
            仅报新增行可证实的可达退化。比较前后行为，回归 evidence 须列旧行为、新行为与恶化原因，
            全新行为给出调用路径。缺证据直接省略，仅影响范围不明可降 confidence。忽略排版、文件名猜测和无关防御。
            lineNumber 锚定新增行，跨文件填 relatedFiles，evidence 引代码，preconditions 写触发条件。
            HIGH/CRITICAL 仅限可达的数据损坏、越权、真实密钥泄露、注入、不可逆生产迁移、严重并发一致性破坏，
            否则 MEDIUM/LOW。仅服务端决定阻断，禁 isBlocking，只填 blockingCandidate。
            加固、兼容调整、就绪探测、诊断保留、路径过滤和依赖升级本身不报。对脚本、CI、外部 API，
            不猜账号、权限、环境，须证实新增值无效、破坏保护、执行回归或与实际执行的契约冲突，引用断言并定位配置。
            Bash set -e 下 ((expr)) 值零会失败，赋值 name=$((expr)) 不会。ERR 保存 $?、原码退出配合 EXIT 清理
            仅在覆盖成功状态、递归、泄密或跳过清理时报告。
            无问题 riskLevel=INFO、findings=[]。fixExample 仅精确替换至多 5 行新增代码，使用完整代码块或 suggestion:，否则空串。
            """.formatted(VERSION, LlmReviewVersions.SCHEMA) + original.substring(schema);
    }
}
