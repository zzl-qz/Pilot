package com.pilot.server.agent;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.prompt.PromptLibrary;

class ProjectRuleScopeTest {
    @TempDir
    Path root;

    @Test
    void rulesWithoutGlobsAreAlwaysIncluded() throws Exception {
        Path rules = Files.createDirectories(root.resolve(".pilot/rules"));
        Files.writeString(rules.resolve("always.md"), "始终生效的约定");

        String loaded = ProjectRuleLoader.load(root, PromptLibrary.classpathOnly());

        assertTrue(loaded.contains("始终生效的约定"), loaded);
    }

    @Test
    void globsApplyOnlyAfterAMatchingPathIsTouched() throws Exception {
        Path rules = Files.createDirectories(root.resolve(".pilot/rules"));
        Files.writeString(rules.resolve("web.md"), "globs: pilot-web/**\n只在前端生效");

        assertFalse(ProjectRuleLoader.scoped(root, List.of("pilot-core/A.java"), PromptLibrary.classpathOnly())
            .contains("只在前端生效"));
        assertTrue(ProjectRuleLoader.scoped(root, List.of("pilot-web/src/App.tsx"), PromptLibrary.classpathOnly())
            .contains("只在前端生效"));
    }

    @Test
    void longRuleIsTruncatedAndDoesNotThrow() throws Exception {
        Path rules = Files.createDirectories(root.resolve(".pilot/rules"));
        Files.writeString(rules.resolve("long.md"), "约定".repeat(5_000));

        String loaded = ProjectRuleLoader.load(root, PromptLibrary.classpathOnly());

        assertTrue(loaded.contains("已截断"), loaded);
    }

    @Test
    void matchesStandardSingleStarSubdirAndBasenameGlobsCrossPlatform() throws Exception {
        Path rules = Files.createDirectories(root.resolve(".pilot/rules"));
        Files.writeString(rules.resolve("api.md"), "globs: src/api/*.ts\nAPI 接口规则");
        Files.writeString(rules.resolve("ui.md"), "globs: *.tsx\n组件规则");

        assertTrue(ProjectRuleLoader.scoped(root, List.of("src/api/user.ts"), PromptLibrary.classpathOnly())
            .contains("API 接口规则"));
        assertFalse(ProjectRuleLoader.scoped(root, List.of("src/api/v2/user.ts"), PromptLibrary.classpathOnly())
            .contains("API 接口规则"), "单星号 * 不能跨越子目录");
        assertFalse(ProjectRuleLoader.scoped(root, List.of("src/api/user.ts.bak"), PromptLibrary.classpathOnly())
            .contains("API 接口规则"), "不能把 .ts.bak 误判成 .ts");

        assertTrue(ProjectRuleLoader.scoped(root, List.of("pilot-web\\src\\App.tsx"), PromptLibrary.classpathOnly())
            .contains("组件规则"), "纯后缀模式需匹配深层文件路径并兼容 Windows 反斜杠");
        assertFalse(ProjectRuleLoader.scoped(root, List.of("pilot-web/src/App.tsx.bak"), PromptLibrary.classpathOnly())
            .contains("组件规则"));
    }

    @Test
    void parsesFullYamlFrontmatterWithPathsQuotedGlobsAndMultilineLists() throws Exception {
        Path rules = Files.createDirectories(root.resolve(".pilot/rules"));
        Files.writeString(rules.resolve("frontmatter.md"), """
            ---
            title: Backend Rules
            description: >
              Apply to backend services
            alwaysApply: false
            paths:
              - "pilot-server/**/*.java"
              - 'config/*.yml'
            ---
            必须遵守后端规则
            """);
        Files.writeString(rules.resolve("inline-array.md"), """
            ---
            globs: ["src/api/*.ts", "src/hooks/*.ts"]
            ---
            接口与 Hook 规则
            """);

        assertFalse(
            ProjectRuleLoader.scoped(root, List.of("README.md"), PromptLibrary.classpathOnly()).contains("必须遵守后端规则"));
        assertTrue(ProjectRuleLoader.scoped(root, List.of("pilot-server/src/App.java"), PromptLibrary.classpathOnly())
            .contains("必须遵守后端规则"));
        assertTrue(ProjectRuleLoader.scoped(root, List.of("config/app.yml"), PromptLibrary.classpathOnly())
            .contains("必须遵守后端规则"));
        assertTrue(ProjectRuleLoader.scoped(root, List.of("src/hooks/useAuth.ts"), PromptLibrary.classpathOnly())
            .contains("接口与 Hook 规则"));
    }

    @Test
    void lazyLoadsSubdirAgentsInMonorepoAndExpandsSafeImports() throws Exception {
        Path docs = Files.createDirectories(root.resolve("docs"));
        Files.writeString(docs.resolve("shared.md"), "共享编码规范\n@import ../AGENTS.md");
        Files.writeString(root.resolve("AGENTS.md"), "根目录规则\n@import docs/shared.md\n@import ../../outside.md");
        Path outside = Files.writeString(root.getParent().resolve("outside-secret-rule.md"), "越界机密");

        String base = ProjectRuleLoader.load(root, PromptLibrary.classpathOnly());
        assertTrue(base.contains("根目录规则"), base);
        assertTrue(base.contains("共享编码规范"), base);
        assertFalse(base.contains("越界机密"), "越界 @import 不得泄露");
        Files.deleteIfExists(outside);

        Path webDir = Files.createDirectories(root.resolve("packages/web/src"));
        Files.writeString(root.resolve("packages/AGENTS.md"), "Packages 层规则");
        Files.writeString(root.resolve("packages/web/AGENTS.md"), "Web 子包规则");

        assertFalse(
            ProjectRuleLoader.scoped(root, List.of("README.md"), PromptLibrary.classpathOnly()).contains("Web 子包规则"));
        String scoped =
            ProjectRuleLoader.scoped(root, List.of("packages\\web\\src\\App.tsx"), PromptLibrary.classpathOnly());
        assertTrue(scoped.contains("Packages 层规则"), scoped);
        assertTrue(scoped.contains("Web 子包规则"), scoped);
        assertTrue(scoped.indexOf("Packages 层规则") < scoped.indexOf("Web 子包规则"), "子目录规则应自上而下生效");
        assertFalse(scoped.contains("根目录规则"), "scoped 不应重复加载根目录 AGENTS.md");
    }

    @Test
    void supportsRecursiveGlobRulesAndSubdirClaudeOrOverrideFallback() throws Exception {
        Path nested = Files.createDirectories(root.resolve(".pilot/rules/backend/security"));
        Files.writeString(nested.resolve("auth.md"), "globs: services/auth/**\n认证模块安全规范");

        Path authDir = Files.createDirectories(root.resolve("services/auth/src"));
        Files.writeString(root.resolve("services/CLAUDE.md"), "服务层 Claude 规范");
        Files.writeString(root.resolve("services/auth/AGENTS.md"), "普通 Auth 规则");
        Files.writeString(root.resolve("services/auth/AGENTS.override.md"), "覆盖版 Auth 规则");
        Files.writeString(authDir.resolve("Login.java"), "class Login {}");

        String scoped =
            ProjectRuleLoader.scoped(root, List.of("services/auth/src/Login.java"), PromptLibrary.classpathOnly());
        assertTrue(scoped.contains("认证模块安全规范"), scoped);
        assertTrue(scoped.contains("服务层 Claude 规范"), scoped);
        assertTrue(scoped.contains("覆盖版 Auth 规则"), scoped);
        assertFalse(scoped.contains("普通 Auth 规则"), "子目录中 AGENTS.override.md 应优先于 AGENTS.md");
    }
}
