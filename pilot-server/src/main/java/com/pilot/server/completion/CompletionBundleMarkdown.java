package com.pilot.server.completion;

import java.util.List;
import java.util.Objects;

import com.pilot.core.browser.BrowserEvidenceRecord;
import com.pilot.kit.util.Checks;
import com.pilot.server.run.TaskControlService;
import com.pilot.server.validation.ValidationEvidence;
import com.pilot.server.validation.ValidationSnapshot;
import com.pilot.server.validation.VerificationPolicyService;
import com.pilot.server.workspace.ChangeService;

/**
 * 完成包 Markdown 渲染工具：将 {@link CompletionBundleService.CompletionBundle} 格式化为面向人工审阅的交付凭证。
 */
final class CompletionBundleMarkdown {

    private static final int MAX_DIFF_CHARS = 30_000; // Markdown 差异块允许的最大字符数

    private CompletionBundleMarkdown() {
    }

    /** 将完成包渲染为与 JSON 同源的 Markdown 凭证文本。 */
    static String render(CompletionBundleService.CompletionBundle bundle) {
        Checks.isNotNull(bundle, "完成包不能为空");
        StringBuilder text = new StringBuilder();

        // 拼接基本元信息、目标与约束
        text.append("# 完成凭证\n\n");
        text.append("- 生成时间：").append(bundle.generatedAt()).append('\n');
        text.append("- 会话：`").append(bundle.sessionId()).append("`\n");
        text.append("- 任务：`").append(bundle.taskId()).append("`\n");
        text.append("- 状态：").append(bundle.status()).append('\n');
        text.append("- 工作区：`").append(bundle.workspace()).append("`\n\n");
        text.append("## 目标\n\n").append(bundle.goal().isBlank() ? "（没有任务契约）" : bundle.goal()).append("\n\n");
        if (!bundle.constraints().isEmpty()) {
            text.append("## 约束\n\n");
            bundle.constraints().forEach(item -> text.append("- ").append(item).append('\n'));
            text.append('\n');
        }

        appendAcceptance(text, bundle.acceptance());
        appendEvidence(text, bundle.verification(), bundle.evidence());
        appendPolicy(text, bundle.policy());
        appendChanges(text, bundle);

        if (!bundle.nextSteps().isEmpty()) {
            text.append("## 下一步\n\n");
            bundle.nextSteps().forEach(item -> text.append("- ").append(item).append('\n'));
            text.append('\n');
        }
        appendBrowserEvidence(text, bundle.browserEvidence());

        text.append("---\n\n");
        text.append("这份凭证只汇总服务端记录，不会自动重跑命令。文件变化后请重新验证。\n");
        return text.toString();
    }

    /** 人工验收项单独列，记过证据的就紧跟在对应条目后面。 */
    private static void appendAcceptance(StringBuilder text, List<TaskControlService.Acceptance> acceptance) {
        text.append("## 验收\n\n");
        if (acceptance.isEmpty()) {
            text.append("（还没有人工验收项）\n\n");
            return;
        }
        for (TaskControlService.Acceptance item : acceptance) {
            // 只有明确勾选才画对号，旧记录里没填也算未勾选。
            text.append("- [").append(Boolean.TRUE.equals(item.checked()) ? "x" : " ").append("] ")
                .append(item.text());
            if (item.evidence() != null && !item.evidence().isBlank()) {
                text.append(" — ").append(item.evidence());
            }
            text.append('\n');
        }
        text.append('\n');
    }

    /** 先给出当前结论，再把每条历史记录对应的运行和检查列出来。 */
    private static void appendEvidence(StringBuilder text, ValidationSnapshot verification,
        List<ValidationEvidence> evidence) {
        text.append("## 证据\n\n");
        text.append("- 当前结论：").append(verification.status()).append("（").append(verification.code()).append("）");
        if (!verification.reason().isBlank()) {
            text.append("：").append(verification.reason());
        }
        text.append('\n');
        if (evidence.isEmpty()) {
            text.append("\n（还没有校验证据）\n\n");
            return;
        }
        text.append("\n| 证据 | 状态 | 运行 | 文件 | 检查 |\n| --- | --- | --- | --- | --- |\n");
        for (ValidationEvidence item : evidence) {
            // 多条检查放在同一个表格单元格里，直接换行会把行拆开。
            String checks = item.checks().isEmpty() ? "（无）" : item.checks().stream().map(check -> "`" + check + "`")
                .reduce((left, right) -> left + "<br>" + right).orElse("");
            text.append("| `").append(item.id()).append("` | ").append(item.status()).append(" | `")
                .append(item.runId()).append("` | ").append(item.files().size()).append(" 个 | ").append(checks)
                .append(" |\n");
        }
        text.append('\n');
    }

    /** 没配置策略和配了但没通过，要让读凭证的人一眼分清。 */
    private static void appendPolicy(StringBuilder text, VerificationPolicyService.PolicyReport policy) {
        text.append("## 验证策略\n\n");
        if (!policy.configured()) {
            text.append("未配置 `pilot.policy.yaml`。\n\n");
            return;
        }
        text.append("- 来源：`").append(policy.source()).append("`\n");
        text.append("- 要求：").append(policy.requirement()).append('\n');
        text.append("- 结果：").append(policy.passed() ? "通过" : "未通过").append('\n');
        if (!policy.required().isEmpty()) {
            text.append("- 必跑：").append(String.join("、", policy.required())).append('\n');
        }
        // 把还差哪些检查单列出来，免得拿着完整清单逐项比对。
        if (!policy.missing().isEmpty()) {
            text.append("- 缺失：").append(String.join("、", policy.missing())).append('\n');
        }
        if (!policy.error().isBlank()) {
            text.append("- 策略错误：").append(policy.error()).append('\n');
        }
        text.append('\n');
    }

    /** 先按文件列改动量，再附上能放得下的差异正文。 */
    private static void appendChanges(StringBuilder text, CompletionBundleService.CompletionBundle bundle) {
        text.append("## 改动\n\n");
        if (bundle.changes().isEmpty()) {
            text.append(bundle.changesError().isBlank() ? "（没有可展示的逐文件差异）" : "（" + bundle.changesError() + "）")
                .append("\n\n");
            return;
        }
        text.append("| 文件 | 状态 | + | - |\n| --- | --- | --- | --- |\n");
        bundle.changes().forEach(change -> text.append("| `").append(change.path()).append("` | ")
            .append(change.status()).append(" | ").append(lines(change, true)).append(" | ")
            .append(lines(change, false)).append(" |\n"));
        // 有文件算不出行数时，不要把已知的部分误报成总量。
        boolean hasUnknown = bundle.changes().stream().anyMatch(change -> Boolean.FALSE.equals(change.countsKnown()));
        text.append("\n合计：").append(hasUnknown ? "部分文件行数未知" : "+" + bundle.added() + " / -" + bundle.removed())
            .append("\n\n");

        // 只截短下面展示的差异，不影响前面统计的文件和行数。
        String diff = bundle.changes().stream().map(ChangeService.RunFileChange::diff).filter(Objects::nonNull)
            .reduce("", (left, right) -> left + right);
        if (!diff.isBlank()) {
            text.append("```diff\n").append(diff, 0, Math.min(diff.length(), MAX_DIFF_CHARS))
                .append(diff.length() > MAX_DIFF_CHARS ? "\n… diff 已截断 …\n" : "\n").append("```\n\n");
        }
    }

    /** 有实际浏览器操作记录才附加这一节。 */
    private static void appendBrowserEvidence(StringBuilder text, List<BrowserEvidenceRecord> records) {
        if (records.isEmpty()) {
            return;
        }
        text.append("## 浏览器验证证据\n\n");
        text.append("| 时间 | 动作 | 状态 | URL | 控制台错误 | 失败请求 | 摘要 |\n");
        text.append("| --- | --- | --- | --- | --- | --- | --- |\n");
        for (BrowserEvidenceRecord item : records) {
            // 摘要里的换行和竖线会把表格拆成多行多列，写入时换掉。
            text.append("| ").append(item.timestamp()).append(" | `").append(item.action()).append("` | ")
                .append(item.status()).append(" | `").append(item.url()).append("` | ").append(item.consoleErrors())
                .append(" | ").append(item.failedRequests()).append(" | ")
                .append(item.summary().replace('\n', ' ').replace('|', '/')).append(" |\n");
        }
        text.append('\n');
    }

    // 表格里的行数：算不出来时写「未知」，不拿 0 冒充
    private static String lines(ChangeService.RunFileChange change, boolean added) {
        if (Boolean.FALSE.equals(change.countsKnown())) {
            return "未知";
        }
        return String.valueOf(added ? change.added() : change.removed());
    }
}
