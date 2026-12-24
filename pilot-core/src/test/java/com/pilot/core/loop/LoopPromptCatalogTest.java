package com.pilot.core.loop;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Map;

import org.junit.jupiter.api.Test;

class LoopPromptCatalogTest {
    @Test
    void rendersLoopTemplateAndDefaultSystemPrompt() {
        assertFalse(LoopPromptCatalog.defaultSystemPrompt().isBlank());
        assertFalse(LoopPromptCatalog.render("loop/budget-approaching", Map.of()).isBlank());
    }

    @Test
    void rendersMigratedLoopAndCompletionTemplatesCleanly() {
        assertTrue(LoopPromptCatalog.render("loop/withdrawn-draft", Map.of()).contains("[草稿已撤回]"));
        assertFalse(LoopPromptCatalog.render("loop/resume-continuation", Map.of()).isBlank());
        assertFalse(LoopPromptCatalog.render("loop/output-limit-continuation", Map.of()).isBlank());

        String failureSummary = LoopPromptCatalog.render("loop/failure-summary",
            Map.of("code", "MAX_STEPS", "reason", "达到步数上限"));
        assertTrue(failureSummary.startsWith("[系统收尾要求]") && !failureSummary.contains("{{"));

        String diagnostic = LoopPromptCatalog.render("loop/verify-diagnostic-nudge",
            Map.of("streak", "2", "totalFailures", "3", "waitSec", "5", "narrowHint", "单个失败用例", "worktreeHint", ""));
        assertTrue(diagnostic.contains("<system-update>") && diagnostic.contains("[调试收敛提示]")
            && !diagnostic.contains("{{"));

        String worktree = LoopPromptCatalog.render("loop/verify-worktree-hypothesis",
            Map.of("signature", "sig-1", "sameSignatureStreak", "2"));
        assertTrue(worktree.contains("[Worktree 分支猜想建议]") && !worktree.contains("{{"));

        String churn = LoopPromptCatalog.render("loop/same-file-churn", Map.of("count", "5", "path", "Foo.java"));
        assertTrue(churn.contains("<system-update>") && churn.contains("Foo.java") && !churn.contains("{{"));

        String reset = LoopPromptCatalog.render("loop/verify-strategy-reset",
            Map.of("totalFailures", "4", "context", "含刚修改后的复测", "worktreeHint", ""));
        assertTrue(reset.contains("<system-update>") && reset.contains("[策略重置要求]") && !reset.contains("{{"));

        String syntax = LoopPromptCatalog.render("completion/syntax-errors", Map.of("detail", "A.java:1 语法错误"));
        assertTrue(syntax.contains("[交付门禁：存在未修复语法错误]") && !syntax.contains("{{"));

        String assertion = LoopPromptCatalog.render("completion/assertion-weakening", Map.of("summary", "ATest.java"));
        assertTrue(assertion.contains("[交付门禁：检测到测试断言被删除或放宽]") && !assertion.contains("{{"));

        String dups = LoopPromptCatalog.render("completion/reconcile-duplicates", Map.of("dupSection", "\n\n重复块"));
        assertTrue(dups.contains("[交付前跨文件重复逻辑收敛建议]") && !dups.contains("{{"));

        String multi = LoopPromptCatalog.render("completion/reconcile-multi-item",
            Map.of("goal", "1. 修复 A\n2. 修复 B", "dupSection", ""));
        assertTrue(multi.contains("[交付前多诉求全量上下文核对]") && !multi.contains("{{"));

        String diff = LoopPromptCatalog.render("completion/reconcile-diff",
            Map.of("missing", "- 尚未查看 git_diff", "goal", "修复 A", "dupSection", ""));
        assertTrue(diff.contains("[交付前需求与 Diff 逐项核对]") && !diff.contains("{{"));

        String missingTests = LoopPromptCatalog.render("completion/independent-verify-missing-tests",
            Map.of("attempt", "1", "maxRetries", "2", "detail", "无单测", "ecosystem", "maven"));
        assertTrue(missingTests.contains("项目尚无有效测试") && !missingTests.contains("{{"));

        String retry = LoopPromptCatalog.render("completion/independent-verify-retry",
            Map.of("attempt", "1", "maxRetries", "3", "checkLine", "mvn test → exit 1", "fingerprint", "fp1",
                "sections", ""));
        assertTrue(retry.contains("独立验证门禁拦截") && !retry.contains("{{"));
    }
}
