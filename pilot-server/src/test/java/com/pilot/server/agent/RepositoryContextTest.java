package com.pilot.server.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.exec.ProcessSupport;
import com.pilot.core.message.Message;
import com.pilot.core.tool.SnapshotSink;
import com.pilot.server.config.AgentProperties;
import com.pilot.server.config.WebSearchProperties;
import com.pilot.server.tool.WorkspaceToolFactory;

import tools.jackson.databind.json.JsonMapper;

class RepositoryContextTest {
    @TempDir
    Path tempRoot;

    @Test
    void doesNotDuplicateRepositoryBriefAcrossEditsOrRestartAndRefreshesOnLintToggle() throws Exception {
        Path repoDir = Files.createDirectories(tempRoot.resolve("repo"));
        Files.writeString(repoDir.resolve("package.json"), "{\"name\":\"demo\",\"scripts\":{\"lint\":\"eslint .\"}}\n");
        git(repoDir, "init");
        git(repoDir, "config", "user.email", "test@example.com");
        git(repoDir, "config", "user.name", "Test");
        git(repoDir, "add", ".");
        git(repoDir, "commit", "-m", "init");

        Path cacheDir = Files.createDirectories(tempRoot.resolve("cache"));
        AgentProperties properties = new AgentProperties(repoDir.toString(), null, 8, 3, 5, 300, 1, 60_000, false,
            false, null, null, null, null, null, null, null, null, null, null);
        AtomicBoolean lintEnabled = new AtomicBoolean(false);
        try (WorkspaceToolFactory factory = new WorkspaceToolFactory(properties,
            new WebSearchProperties(false, "", "", ""), SnapshotSink.none(), JsonMapper.builder().build())) {
            RepositoryContext context =
                new RepositoryContext(properties, factory, new RepositoryBriefCache(cacheDir), lintEnabled::get);

            // 首轮注入 1 条仓库现状
            List<Message> turn1 = context.withRepositoryBrief(List.of(), repoDir.toString(), "ses-1");
            assertEquals(1, turn1.size());
            assertTrue(turn1.getFirst().content().startsWith("## 仓库现状"));

            // 修改工作区文件（未提交数变化）后同会话第二轮不应重复追加
            Files.writeString(repoDir.resolve("extra.js"), "console.log(1);\n");
            List<Message> turn2 = context.withRepositoryBrief(turn1, repoDir.toString(), "ses-1");
            assertEquals(1, turn2.size(), "同会话仅未提交文件数变化不应重复追加仓库现状");

            // 模拟服务重启（全新 RepositoryContext 实例，内存 sessionBriefs 为空），历史已有仓库现状则不重复追加
            RepositoryContext restarted =
                new RepositoryContext(properties, factory, new RepositoryBriefCache(cacheDir), lintEnabled::get);
            List<Message> afterRestart = restarted.withRepositoryBrief(turn2, repoDir.toString(), "ses-1");
            assertEquals(1, afterRestart.size(), "服务重启后历史已存在结构等价的仓库现状，不得重复追加");

            // 热切换规范门禁开关时，实质策略变化应刷新一次仓库现状
            lintEnabled.set(true);
            List<Message> afterLintToggle = restarted.withRepositoryBrief(afterRestart, repoDir.toString(), "ses-1");
            assertEquals(2, afterLintToggle.size(), "热开启规范门禁后应刷新仓库现状");
            assertTrue(afterLintToggle.getLast().content().contains("运行开始后命令和规则文件会被锁定"));
            assertFalse(turn1.getFirst().content().contains("# Repo Map ("), "单文件极简仓库不应注入冗长 Repo Map");
        }
    }

    @Test
    void injectsDeterministicCompactRepoMapForMultiModuleWorkspaceAndStaysCacheStable() throws Exception {
        Path repoDir = Files.createDirectories(tempRoot.resolve("multi-mod"));
        Files.writeString(repoDir.resolve("pom.xml"),
            "<project><modules><module>mod-api</module><module>mod-web</module></modules></project>\n");
        Path apiSrc = Files.createDirectories(repoDir.resolve("mod-api/src/main/java/demo"));
        Files.writeString(apiSrc.resolve("DemoApplication.java"),
            "@SpringBootApplication\npublic class DemoApplication {\n    public static void main(String[] args) {}\n}\n");
        Files.writeString(apiSrc.resolve("HealthController.java"),
            "@RestController\n@RequestMapping(\"/api\")\npublic class HealthController {\n"
                + "    @GetMapping(\"/health\")\n    public String health() { return \"ok\"; }\n}\n");
        Path webStatic = Files.createDirectories(repoDir.resolve("mod-web/src/main/resources/static"));
        Files.writeString(webStatic.resolve("index.html"), "<html><body>Demo</body></html>\n");
        git(repoDir, "init");
        git(repoDir, "config", "user.email", "test@example.com");
        git(repoDir, "config", "user.name", "Test");
        git(repoDir, "add", ".");
        git(repoDir, "commit", "-m", "init");

        Path cacheDir = Files.createDirectories(tempRoot.resolve("multi-cache"));
        AgentProperties properties = new AgentProperties(repoDir.toString(), null, 8, 3, 5, 300, 1, 60_000, false,
            false, null, null, null, null, null, null, null, null, null, null);
        try (WorkspaceToolFactory factory = new WorkspaceToolFactory(properties,
            new WebSearchProperties(false, "", "", ""), SnapshotSink.none(), JsonMapper.builder().build())) {
            RepositoryContext first = new RepositoryContext(properties, factory, new RepositoryBriefCache(cacheDir));
            List<Message> turn1 = first.withRepositoryBrief(List.of(), repoDir.toString(), "ses-multi-1");
            assertEquals(1, turn1.size());
            String brief = turn1.getFirst().content();
            assertTrue(brief.contains("# Repo Map ("), brief);
            assertTrue(brief.contains("Modules: mod-api, mod-web"), brief);
            assertTrue(brief.contains("DemoApplication.java"), brief);
            assertTrue(brief.contains("GET /api/health"), brief);
            assertTrue(brief.contains("index.html"), brief);
            assertTrue(brief.length() < 2_600, "紧凑 Repo Map 摘要应保持 <2600 字符以稳定 KV Cache，实际：" + brief.length());

            // 独立新实例对同一仓库必须输出字节级完全一致的仓库现状
            RepositoryContext second =
                new RepositoryContext(properties, factory, new RepositoryBriefCache(tempRoot.resolve("multi-cache-2")));
            List<Message> fresh = second.withRepositoryBrief(List.of(), repoDir.toString(), "ses-multi-2");
            assertEquals(brief, fresh.getFirst().content(), "多模块仓库摘要与 Repo Map 必须 100% 确定性字节一致");

            // 改动新增接口并模拟服务重启后，不应在同会话历史中重复追加仓库现状破坏 KV Cache
            Files.writeString(apiSrc.resolve("ExtraController.java"),
                "@RestController\npublic class ExtraController {\n"
                    + "    @GetMapping(\"/api/extra\")\n    public String extra() { return \"ok\"; }\n}\n");
            RepositoryContext restarted =
                new RepositoryContext(properties, factory, new RepositoryBriefCache(cacheDir));
            List<Message> afterRestart = restarted.withRepositoryBrief(turn1, repoDir.toString(), "ses-multi-1");
            assertEquals(1, afterRestart.size(), "运行中新增文件并重启后不得重复注入仓库现状");
        }
    }

    @Test
    void truthfullyReflectsWrapperlessMavenJdkAndCheckstyleConstraints() throws Exception {
        Path repoDir = Files.createDirectories(tempRoot.resolve("wrapperless-maven"));
        Files.writeString(repoDir.resolve("pom.xml"), """
            <project>
              <properties>
                <maven.compiler.release>17</maven.compiler.release>
              </properties>
            </project>
            """);
        Path csDir = Files.createDirectories(repoDir.resolve("config/checkstyle"));
        Files.writeString(csDir.resolve("checkstyle.xml"), """
            <module name="Checker">
              <module name="FileLength"><property name="max" value="750"/></module>
              <module name="LineLength"><property name="max" value="120"/></module>
            </module>
            """);
        git(repoDir, "init");
        git(repoDir, "config", "user.email", "test@example.com");
        git(repoDir, "config", "user.name", "Test");
        git(repoDir, "add", ".");
        git(repoDir, "commit", "-m", "init");

        Path cacheDir = Files.createDirectories(tempRoot.resolve("wrapperless-cache"));
        AgentProperties properties = new AgentProperties(repoDir.toString(), null, 8, 3, 5, 300, 1, 60_000, false,
            false, null, null, null, null, null, null, null, null, null, null);
        try (WorkspaceToolFactory factory = new WorkspaceToolFactory(properties,
            new WebSearchProperties(false, "", "", ""), SnapshotSink.none(), JsonMapper.builder().build())) {
            RepositoryContext context = new RepositoryContext(properties, factory, new RepositoryBriefCache(cacheDir));
            List<Message> turn1 = context.withRepositoryBrief(List.of(), repoDir.toString(), "ses-wrap-1");
            String brief = turn1.getFirst().content();
            assertTrue(brief.contains("工作区无 `mvnw`，直接使用系统 `mvn`"), brief);
            assertFalse(brief.contains("优先用工作区的 `mvnw`"), brief);
            assertTrue(brief.contains("JDK 17"), brief);
            assertTrue(brief.contains("750"), brief);
            assertTrue(brief.contains("120"), brief);
        }
    }

    @Test
    void pythonBriefChecksUvAvailabilityAndListsDetectedVenvExecutablesAcrossPlatforms() throws Exception {
        Path pyRepo = Files.createDirectories(tempRoot.resolve("py-uv-venv"));
        Files.writeString(pyRepo.resolve("pyproject.toml"), "[project]\nname='click'\n");
        Files.writeString(pyRepo.resolve("uv.lock"), "version = 1\n");
        Path posixBin = Files.createDirectories(pyRepo.resolve(".venv/bin"));
        Files.writeString(posixBin.resolve("python"), "#!/bin/sh\n");
        Files.writeString(posixBin.resolve("pytest"), "#!/bin/sh\n");
        Path winBin = Files.createDirectories(pyRepo.resolve(".venv/Scripts"));
        Files.writeString(winBin.resolve("python.exe"), "exe");
        Files.writeString(winBin.resolve("pytest.exe"), "exe");

        // uv 未安装时严禁推荐 uv run pytest，应直接指向 .venv/bin/pytest
        String unixNoUv = RepositoryContext.buildHint(pyRepo, false, cmd -> false);
        assertFalse(unixNoUv.contains("uv run pytest"), unixNoUv);
        assertTrue(unixNoUv.contains("`.venv/bin/pytest`"), unixNoUv);
        assertTrue(unixNoUv.contains("`.venv/bin/python`"), unixNoUv);
        assertTrue(unixNoUv.contains("本机未安装 uv"), unixNoUv);

        // Windows 模拟：输出 .venv\Scripts\pytest.exe 与 .venv\Scripts\python.exe
        String winNoUv = RepositoryContext.buildHint(pyRepo, true, cmd -> false);
        assertFalse(winNoUv.contains("uv run pytest"), winNoUv);
        assertTrue(winNoUv.contains("`.venv\\Scripts\\pytest.exe`"), winNoUv);
        assertTrue(winNoUv.contains("`.venv\\Scripts\\python.exe`"), winNoUv);

        // uv 已安装时可正常推荐 uv run pytest，并仍列出 .venv 路径
        String unixWithUv = RepositoryContext.buildHint(pyRepo, false, "uv"::equals);
        assertTrue(unixWithUv.contains("`uv run pytest`"), unixWithUv);
        assertTrue(unixWithUv.contains("`.venv/bin/pytest`"), unixWithUv);

        // 跨平台 PATH 探测支持 uv 与 uv.exe
        Path fakeBin = Files.createDirectories(tempRoot.resolve("fake-tools"));
        Files.writeString(fakeBin.resolve("uv"), "#!/bin/sh\n");
        Files.writeString(fakeBin.resolve("uv.exe"), "exe");
        assertTrue(RepositoryContext.isCommandOnPath("uv", fakeBin.toString(), "", false));
        assertTrue(RepositoryContext.isCommandOnPath("uv", fakeBin.toString(), "", true));
        assertFalse(RepositoryContext.isCommandOnPath("nonexistent-tool-xyz", fakeBin.toString(), "", false));
    }

    @Test
    void nodeBriefSurfacesKeyPackageScriptsCappedAtTen() throws Exception {
        Path nodeRepo = Files.createDirectories(tempRoot.resolve("node-scripts"));
        Files.writeString(nodeRepo.resolve("pnpm-lock.yaml"), "lockfileVersion: '9.0'\n");
        Files.writeString(nodeRepo.resolve("package.json"), """
            {
              "name": "crm-web",
              "scripts": {
                "dev": "vite",
                "test": "vitest run",
                "test:unit": "vitest run unit",
                "lint": "biome lint .",
                "tsc": "tsc --noEmit",
                "typecheck": "tsc --noEmit",
                "biome:check": "biome check .",
                "check:mail": "node scripts/check-mail.cjs",
                "build": "vite build",
                "verify": "npm run lint && npm run test",
                "test:e2e": "playwright test",
                "build:prod": "vite build --mode prod",
                "check:extra": "node scripts/extra.cjs"
              }
            }
            """);

        String hint = RepositoryContext.buildHint(nodeRepo, false, cmd -> false);
        assertTrue(hint.contains("`test`") && hint.contains("`biome:check`") && hint.contains("`check:mail`"), hint);
        assertTrue(hint.contains("`tsc`") && hint.contains("`typecheck`") && hint.contains("`build`"), hint);
        assertFalse(hint.contains("`dev`"), "非验证/构建脚本不应占用关键脚本位: " + hint);
        assertEquals(10, RepositoryContext.extractKeyPackageScripts(nodeRepo.resolve("package.json")).size());
    }

    @Test
    void discoversPnpmWorkspacePackageJsonWorkspacesSubpackageScriptsAndPolyglotRepos() throws Exception {
        // 1. pnpm-workspace.yaml + apps/crm_web（含 tsc / biome:lint / check:mail / test）
        Path mono = Files.createDirectories(tempRoot.resolve("rst_frontend"));
        Files.writeString(mono.resolve("pnpm-lock.yaml"), "lockfileVersion: '9.0'\n");
        Files.writeString(mono.resolve("pnpm-workspace.yaml"), """
            packages:
              - 'apps/*'
              - "packages/*"
              - '!**/fixtures/**'
            """);
        Files.writeString(mono.resolve("package.json"),
            "{\"name\":\"root\",\"scripts\":{\"lint\":\"pnpm -r lint\"}}\n");
        Path crmWeb = Files.createDirectories(mono.resolve("apps/crm_web"));
        Files.writeString(crmWeb.resolve("package.json"), """
            {
              "name": "crm_web",
              "scripts": {
                "dev": "vite",
                "tsc": "tsc --noEmit",
                "biome:lint": "biome lint src",
                "check:mail": "node scripts/check-mail.cjs",
                "test": "vitest run"
              }
            }
            """);
        Path shared = Files.createDirectories(mono.resolve("packages/shared"));
        Files.writeString(shared.resolve("package.json"),
            "{\"name\":\"shared\",\"scripts\":{\"typecheck\":\"tsc --noEmit\"}}\n");

        String monoHint = RepositoryContext.buildHint(mono, false, cmd -> false);
        assertTrue(monoHint.contains("apps/crm_web"), monoHint);
        assertTrue(monoHint.contains("`tsc`") && monoHint.contains("`biome:lint`") && monoHint.contains("`check:mail`")
            && monoHint.contains("`test`"), monoHint);
        assertTrue(monoHint.contains("packages/shared") && monoHint.contains("`typecheck`"), monoHint);
        assertTrue(monoHint.contains("勿传文件路径参数") && monoHint.contains("--write"), monoHint);

        // 2. package.json#workspaces（对象形态 {packages: [...]}）
        Path yarnMono = Files.createDirectories(tempRoot.resolve("yarn-mono"));
        Files.writeString(yarnMono.resolve("yarn.lock"), "");
        Files.writeString(yarnMono.resolve("package.json"),
            "{\"name\":\"yarn-root\",\"workspaces\":{\"packages\":[\"services/*\"]}}\n");
        Path billing = Files.createDirectories(yarnMono.resolve("services/billing"));
        Files.writeString(billing.resolve("package.json"), "{\"name\":\"billing\",\"scripts\":{\"test\":\"jest\"}}\n");
        String yarnHint = RepositoryContext.buildHint(yarnMono, false, cmd -> false);
        assertTrue(yarnHint.contains("services/billing") && yarnHint.contains("`test`"), yarnHint);

        // 3. 多语言混排仓库（根目录 package.json + pyproject.toml + backend/go.mod）不得在第一个清单处短路隐藏其他技术栈
        Path poly = Files.createDirectories(tempRoot.resolve("polyglot"));
        Files.writeString(poly.resolve("package.json"), "{\"name\":\"poly\",\"scripts\":{\"build\":\"vite build\"}}\n");
        Files.writeString(poly.resolve("pyproject.toml"), "[project]\nname='poly-py'\n");
        Path goSub = Files.createDirectories(poly.resolve("backend"));
        Files.writeString(goSub.resolve("go.mod"), "module example.com/backend\n");
        String polyHint = RepositoryContext.buildHint(poly, false, cmd -> false);
        assertTrue(polyHint.contains("Node 项目"), polyHint);
        assertTrue(polyHint.contains("Python 项目"), polyHint);
        assertTrue(polyHint.contains("backend(Go)"), polyHint);
    }

    @Test
    void monorepoSubpackagePrioritizesHighSignalScriptsAndRaisesCapToTen() throws Exception {
        Path mono = Files.createDirectories(tempRoot.resolve("rst_frontend_cap"));
        Files.writeString(mono.resolve("pnpm-lock.yaml"), "lockfileVersion: '9.0'\n");
        Files.writeString(mono.resolve("pnpm-workspace.yaml"), "packages:\n  - 'apps/*'\n  - 'packages/*'\n");
        Files.writeString(mono.resolve("package.json"), "{\"name\":\"root\"}\n");

        Path crmWeb = Files.createDirectories(mono.resolve("apps/crm_web"));
        Files.writeString(crmWeb.resolve("package.json"), """
            {
              "name": "crm_web",
              "scripts": {
                "dev": "vite",
                "build": "vite build",
                "build:prod": "vite build --mode prod",
                "test": "vitest run",
                "test:e2e": "playwright test",
                "lint": "eslint .",
                "biome:lint": "biome lint src",
                "check:a": "node scripts/a.cjs",
                "check:b": "node scripts/b.cjs",
                "check:c": "node scripts/c.cjs",
                "check:d": "node scripts/d.cjs",
                "tsc": "tsc --noEmit",
                "check:mail": "node scripts/check-mail.cjs"
              }
            }
            """);

        Path uiPkg = Files.createDirectories(mono.resolve("packages/ui"));
        Files.writeString(uiPkg.resolve("package.json"), """
            {
              "name": "ui",
              "scripts": {
                "check:runtime": "node scripts/runtime.cjs",
                "build": "vite build",
                "jest": "jest",
                "vitest": "vitest run",
                "eslint": "eslint src",
                "vue-tsc": "vue-tsc --noEmit",
                "check-types": "tsc --noEmit"
              }
            }
            """);

        String hint = RepositoryContext.buildHint(mono, false, cmd -> false);
        assertTrue(hint.contains("apps/crm_web"), hint);
        assertTrue(hint.contains("`tsc`"), "高信号类型检查脚本 tsc 不得被截断: " + hint);
        assertTrue(hint.contains("`check:mail`"), "领域校验脚本 check:mail 在上限提升至 10 且优先排序后必须保留: " + hint);
        assertTrue(hint.contains("`lint`") && hint.contains("`biome:lint`") && hint.contains("`test`")
            && hint.contains("`build`"), hint);

        // 验证排序优先级：typecheck > lint > test > build > domain check:*
        List<String> crmScripts = RepositoryContext.extractKeyPackageScripts(crmWeb.resolve("package.json"));
        assertEquals(10, crmScripts.size());
        assertEquals(List.of("tsc", "lint", "biome:lint", "test", "build", "check:a", "check:b", "check:c", "check:d",
            "check:mail"), crmScripts);

        List<String> uiScripts = RepositoryContext.extractKeyPackageScripts(uiPkg.resolve("package.json"));
        assertEquals(List.of("vue-tsc", "check-types", "eslint", "jest", "vitest", "build", "check:runtime"),
            uiScripts);
        assertTrue(hint.contains("`vue-tsc`") && hint.contains("`check-types`") && hint.contains("`eslint`")
            && hint.contains("`vitest`"), hint);
    }

    private static void git(Path dir, String... args) throws Exception {
        String[] cmd = new String[args.length + 1];
        cmd[0] = "git";
        System.arraycopy(args, 0, cmd, 1, args.length);
        var res = ProcessSupport.captureUtf8(new ProcessBuilder(cmd).directory(dir.toFile()), Duration.ofSeconds(10),
            64 * 1024);
        assertEquals(0, res.exitCode(), res.output());
    }
}
