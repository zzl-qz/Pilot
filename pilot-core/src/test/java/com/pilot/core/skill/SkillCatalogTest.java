package com.pilot.core.skill;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.message.ToolNames;

class SkillCatalogTest {
    @TempDir
    Path dir;

    private Path write(Path root, String name, String frontmatter, String body) throws IOException {
        Path skill = Files.createDirectories(root.resolve(name));
        Files.writeString(skill.resolve("SKILL.md"), frontmatter + "---\n" + body);
        return skill;
    }

    private static List<SkillCatalog.Root> roots(Path project, Path user) {
        return List.of(new SkillCatalog.Root(project, SkillSource.PROJECT),
            new SkillCatalog.Root(user, SkillSource.USER));
    }

    /** 项目级根不存在时的扫描入参。 */
    private Path noProject() {
        return dir.resolve("no-project-root");
    }

    @Test
    void projectShadowsUserOnSameName() throws IOException {
        Path project = Files.createDirectories(dir.resolve("project"));
        Path user = Files.createDirectories(dir.resolve("user"));
        write(project, "shared", "---\ndescription: 项目级版本。\n", "项目正文");
        write(user, "shared", "---\ndescription: 用户级版本。\n", "用户正文");
        write(user, "personal", "---\ndescription: 个人技能。\n", "个人正文");

        var catalog = SkillCatalog.scan(roots(project, user));

        assertEquals(2, catalog.list().size());
        assertTrue(catalog.find("shared").orElseThrow().body().contains("项目正文"), "项目级应遮蔽用户级同名技能");
        assertEquals(SkillSource.PROJECT, catalog.find("shared").orElseThrow().manifest().source());
        assertEquals(SkillSource.USER, catalog.find("personal").orElseThrow().manifest().source());
    }

    @Test
    void invalidSkillIsClosedToModelAndVisibleToUser() throws IOException {
        Path root = Files.createDirectories(dir.resolve("skills"));
        write(root, "no-description", "---\nname: no-description\n", "正文");
        write(root, "name-mismatch", "---\nname: 别的名字\ndescription: x\n", "正文");
        write(root, "empty-body", "---\ndescription: x\n", "\n\n");
        write(root, "bad-directory-name!", "---\ndescription: x\n", "正文");
        Files.createDirectories(root.resolve("not-a-skill").resolve("sub"));
        write(root, "good", "---\ndescription: 正常技能。\n", "正文");

        var catalog = SkillCatalog.scan(roots(noProject(), root));

        assertEquals(1, catalog.list().size());
        assertEquals("good", catalog.list().get(0).name());
        assertEquals(4, catalog.invalid().size());
        assertTrue(catalog.find("no-description").isEmpty(), "fail-closed：无效技能不可用");
        assertTrue(catalog.find("bad-directory-name!").isEmpty());
        assertTrue(catalog.invalid().stream().anyMatch(problem -> problem.reason().contains("description")));
        assertTrue(catalog.invalid().stream().anyMatch(problem -> problem.reason().contains("不一致")));
        assertTrue(catalog.invalid().stream().anyMatch(problem -> problem.reason().contains("目录名")));
    }

    @Test
    void bodyLimitsAreEnforced() throws IOException {
        Path root = Files.createDirectories(dir.resolve("skills"));
        write(root, "too-many-lines", "---\ndescription: x\n",
            String.join("\n", IntStream.range(0, SkillCatalog.MAX_BODY_LINES + 1).mapToObj(i -> "行" + i).toList()));
        write(root, "within-limits", "---\ndescription: x\n",
            String.join("\n", IntStream.range(0, SkillCatalog.MAX_BODY_LINES).mapToObj(i -> "行" + i).toList()));

        var catalog = SkillCatalog.scan(roots(noProject(), root));

        assertEquals(1, catalog.list().size());
        assertTrue(catalog.find("within-limits").isPresent());
        assertTrue(catalog.invalid().get(0).name().equals("too-many-lines"));
    }

    @Test
    void skillCountOverflowSkipsAndReports() throws IOException {
        Path root = Files.createDirectories(dir.resolve("skills"));
        for (int i = 0; i < SkillCatalog.MAX_SKILLS + 1; i++) {
            write(root, "skill-" + i, "---\ndescription: 技能 " + i + "\n", "正文");
        }
        var catalog = SkillCatalog.scan(roots(noProject(), root));

        assertEquals(SkillCatalog.MAX_SKILLS, catalog.list().size());
        assertEquals(1, catalog.invalid().size());
        assertTrue(catalog.invalid().get(0).reason().contains("上限"));
    }

    @Test
    void duplicateCommandsInvalidateTheLaterDirectory() throws IOException {
        Path root = Files.createDirectories(dir.resolve("skills"));
        write(root, "alpha", "---\ndescription: 甲\ncommand: /review\n", "正文");
        write(root, "beta", "---\ndescription: 乙\ncommand: /review\n", "正文");

        var catalog = SkillCatalog.scan(roots(noProject(), root));

        assertEquals(1, catalog.list().size());
        assertEquals("alpha", catalog.list().get(0).name());
        assertTrue(catalog.invalid().stream().anyMatch(problem -> problem.name().equals("beta")));
    }

    @Test
    void filesListExcludesSkillMdAndUsesSlashSeparators() throws IOException {
        Path root = Files.createDirectories(dir.resolve("skills"));
        write(root, "rich", "---\ndescription: x\n", "正文");
        Files.createDirectories(root.resolve("rich/references/nested"));
        Files.createDirectories(root.resolve("rich/scripts"));
        Files.writeString(root.resolve("rich/references/api.md"), "参考");
        Files.writeString(root.resolve("rich/references/nested/deep.md"), "深层");
        Files.writeString(root.resolve("rich/scripts/run.py"), "print(1)");

        var skill = SkillCatalog.scan(roots(noProject(), root)).find("rich").orElseThrow();

        assertEquals(List.of("references/api.md", "references/nested/deep.md", "scripts/run.py"), skill.files());
    }

    @Test
    void filesListSkipsGitMetadataFromManuallyClonedSkills() throws IOException {
        // 手动 clone 进技能目录是合法安装方式，但 .git 里的元数据不该出现在 use_skill 的清单里
        Path root = Files.createDirectories(dir.resolve("skills"));
        write(root, "cloned", "---\ndescription: x\n", "正文");
        Files.createDirectories(root.resolve("cloned/.git/refs/heads"));
        Files.createDirectories(root.resolve("cloned/references"));
        Files.writeString(root.resolve("cloned/.git/HEAD"), "ref: refs/heads/main");
        Files.writeString(root.resolve("cloned/.git/config"), "[core]");
        Files.writeString(root.resolve("cloned/references/api.md"), "参考");

        var skill = SkillCatalog.scan(roots(noProject(), root)).find("cloned").orElseThrow();

        assertEquals(List.of("references/api.md"), skill.files());
        assertFalse(skill.files().stream().anyMatch(file -> file.contains(".git")));
    }

    @Test
    void readFileEnforcesContainmentAndLineLimits() throws IOException {
        Path root = Files.createDirectories(dir.resolve("skills"));
        write(root, "demo", "---\ndescription: x\n", "正文");
        Files.writeString(root.resolve("demo/notes.md"), "第一行\n第二行");
        var skill = SkillCatalog.scan(roots(noProject(), root)).find("demo").orElseThrow();

        assertEquals("第一行\n第二行", SkillCatalog.scan(roots(noProject(), root)).readFile(skill, "notes.md"));

        var catalog = SkillCatalog.scan(roots(noProject(), root));
        assertThrows(IllegalArgumentException.class, () -> catalog.readFile(skill, "../demo/notes.md"));
        assertThrows(IllegalArgumentException.class, () -> catalog.readFile(skill, "missing.md"));
        assertThrows(IllegalArgumentException.class, () -> catalog.readFile(skill, "/etc/passwd"));

        Path longFile = root.resolve("demo/long.md");
        Files.write(longFile, IntStream.range(0, SkillCatalog.MAX_FILE_LINES + 10).mapToObj(i -> "行" + i).toList());
        String truncated = catalog.readFile(skill, "long.md");
        assertTrue(truncated.contains("已截断"));
        assertTrue(truncated.lines().count() <= SkillCatalog.MAX_FILE_LINES + 1);

        Files.write(root.resolve("demo/blob.bin"), new byte[] {1, 2, 0, 4});
        assertThrows(IllegalArgumentException.class, () -> catalog.readFile(skill, "blob.bin"));
    }

    @Test
    void symlinkEscapeIsRejectedWhenSupported() throws IOException {
        Path root = Files.createDirectories(dir.resolve("skills"));
        write(root, "demo", "---\ndescription: x\n", "正文");
        Path outside = Files.createDirectories(dir.resolve("outside"));
        Files.writeString(outside.resolve("secret.md"), "越界内容");
        Path link = root.resolve("demo/escape.md");
        try {
            Files.createSymbolicLink(link, outside.resolve("secret.md"));
        } catch (IOException | UnsupportedOperationException e) {
            // Windows 创建符号链接需要特权；跳过而非失败
            Assumptions.assumeTrue(false, "本机不支持创建符号链接");
            return;
        }
        var catalog = SkillCatalog.scan(roots(noProject(), root));
        var skill = catalog.find("demo").orElseThrow();
        assertThrows(IllegalArgumentException.class, () -> catalog.readFile(skill, "escape.md"));
    }

    @Test
    void allowsUnderscoreSkillNamesAndSymlinkedSkillDirectories() throws IOException {
        Path realStore = Files.createDirectories(dir.resolve("store"));
        Path target = write(realStore, "can_stu", "---\ndescription: 画图技能\ncommand: /can_stu\n", "画图指引");
        Files.writeString(target.resolve("guide.md"), "参考说明");

        Path root = Files.createDirectories(dir.resolve("skills"));
        Path link = root.resolve("can_stu");
        try {
            Files.createSymbolicLink(link, target);
        } catch (IOException | UnsupportedOperationException e) {
            Assumptions.assumeTrue(false, "本机不支持创建符号链接");
            return;
        }
        var catalog = SkillCatalog.scan(roots(root, dir.resolve("missing-user")));
        var skill = catalog.find("can_stu").orElseThrow();
        assertEquals("/can_stu", skill.manifest().command());
        assertEquals(List.of("guide.md"), skill.files());
        assertEquals("参考说明", catalog.readFile(skill, "guide.md"));
    }

    @Test
    void emptyAndMissingRootsYieldEmptyCatalog() {
        assertTrue(SkillCatalog.scan(List.of()).list().isEmpty());
        assertTrue(
            SkillCatalog.scan(roots(dir.resolve("missing-project"), dir.resolve("missing-user"))).list().isEmpty());
        assertTrue(SkillCatalog.EMPTY.list().isEmpty());
        assertTrue(SkillCatalog.EMPTY.find("any").isEmpty());
    }

    @Test
    void loadsBuiltinSkillsAndAllowsProjectAndCommandOverrides() throws Exception {
        SkillCatalog builtinsOnly = SkillCatalog.scan(List.of(), true);
        assertTrue(builtinsOnly.find("code-review").isPresent());
        assertTrue(builtinsOnly.find("bug-triage").isPresent());
        assertTrue(builtinsOnly.find("security-audit").isPresent());
        assertEquals(SkillSource.BUILTIN, builtinsOnly.find("code-review").orElseThrow().manifest().source());
        assertTrue(builtinsOnly.invalid().isEmpty());

        // 项目级同名覆盖内置技能，项目级同名快捷指令让内置技能安静让位而不报错
        Path project = Files.createDirectories(dir.resolve("project-override"));
        write(project, "code-review", "---\ndescription: 项目自定义审阅\n", "自定义正文");
        write(project, "my-triage", "---\ndescription: 项目排查\ncommand: /triage\n", "自定义排查");
        SkillCatalog merged = SkillCatalog.scan(List.of(new SkillCatalog.Root(project, SkillSource.PROJECT)), true);
        assertEquals(SkillSource.PROJECT, merged.find("code-review").orElseThrow().manifest().source());
        assertEquals("自定义正文", merged.find("code-review").orElseThrow().body());
        assertEquals("/triage", merged.find("my-triage").orElseThrow().manifest().command());
        assertEquals(null, merged.find("bug-triage").orElseThrow().manifest().command());
        assertTrue(merged.invalid().isEmpty(), "内置技能快捷命令冲突时不应污染 invalid 列表");
    }

    @Test
    void loadsAllGeneralistBuiltinSkillsWithCompactDescriptionsAndUniqueCommands() {
        SkillCatalog builtins = SkillCatalog.scan(List.of(), true);
        assertTrue(builtins.invalid().isEmpty(), "内置技能不应有解析或校验错误：" + builtins.invalid());

        List<String> expected = List.of("code-review", "bug-triage", "refactor-check", "security-audit", "test-design",
            "frontend-craft", "data-analysis", "document-studio", "deep-research", "repo-architect",
            "interactive-canvas", "architect-mentor", "plan-interview", "deep-boost", "parallel-teamwork",
            "lesson-learn", "git-workflow", "api-design", "perf-profile", "a11y-polish", "release-readiness",
            "human-craft", "pair-mentor", "swarm", "ego-browser");
        assertEquals(25, expected.size());
        assertEquals(expected.size(), builtins.list().size(), "应加载全部 25 个内置技能");

        Set<String> reservedCommands = Set.of("/test", "/fix", "/run", "/review", "/browser", "/explain", "/goal",
            "/plan", "/compact", "/schedule");
        Set<String> validTools = Set.of("read_file", "list_dir", "glob_files", "search_text", "edit_file",
            "create_file", "delete_file", "move_file", "apply_patch", "code_symbol", "code_diagnostics", "lsp",
            "git_status", "git_diff", "git_log", "run_command", "command_status", "command_logs", "command_input",
            "stop_command", "command_tasks", "prepare_runtime", "web_search", "web_fetch", "browser", "browser_agent",
            "office", "publish_artifact", "update_plan", "ask_user", "use_skill", "enable_tools", "remember",
            "read_memory", "propose_skill", "install_skill", "spawn_agent", "send_agent_message", "wait_agents",
            "close_agent", "merge_agent_worktree", "coordinate_session", "swarm_board", ToolNames.RECORD_HYPOTHESIS);
        Set<String> expandedSkills = Set.of("architect-mentor", "plan-interview", "deep-boost", "parallel-teamwork",
            "lesson-learn", "git-workflow", "api-design", "perf-profile", "a11y-polish", "release-readiness");

        Set<String> commands = new HashSet<>();
        for (String name : expected) {
            Skill skill = builtins.find(name).orElseThrow(() -> new AssertionError("缺少内置技能：" + name));
            SkillManifest manifest = skill.manifest();
            assertEquals(SkillSource.BUILTIN, manifest.source(), name);
            assertEquals(name, manifest.name(), name);
            assertFalse(manifest.description().isBlank(), name + " description 不能为空");
            assertTrue(manifest.description().length() <= 80,
                name + " description 超过 80 字（" + manifest.description().length() + "）：" + manifest.description());
            assertTrue(manifest.command() != null && manifest.command().startsWith("/"), name + " 应声明合法快捷命令");
            assertTrue(commands.add(manifest.command()), "内置技能快捷命令重复：" + manifest.command());
            assertFalse(reservedCommands.contains(manifest.command()), name + " 快捷命令与内置系统命令冲突：" + manifest.command());
            assertTrue(manifest.argumentHint() != null && !manifest.argumentHint().isBlank(),
                name + " 应声明 argument-hint");
            assertFalse(manifest.allowedTools().isEmpty(), name + " 应声明真实 allowed-tools");
            for (String tool : manifest.allowedTools()) {
                assertTrue(validTools.contains(tool), name + " 声明了未知工具：" + tool);
            }
            assertFalse(skill.body().isBlank(), name + " 正文不能为空");
            long bodyLines = skill.body().lines().count();
            assertTrue(bodyLines <= 200, name + " 正文应保持高密度精炼");
            if (expandedSkills.contains(name)) {
                assertTrue(bodyLines >= 30 && bodyLines <= 55, name + " 正文行数应在 30-55 行范围内（当前 " + bodyLines + " 行）");
            }
        }

        // 核心实战闭环约束抽检，防止内置指南退化为空洞套话
        assertTrue(builtins.find("frontend-craft").orElseThrow().body().contains("layout=true"));
        assertTrue(builtins.find("document-studio").orElseThrow().body().contains("render_pdf"));
        assertTrue(builtins.find("deep-research").orElseThrow().body().contains("提示词注入"));
        Skill interactiveCanvas = builtins.find("interactive-canvas").orElseThrow();
        assertTrue(interactiveCanvas.body().contains("prefers-color-scheme"));
        assertTrue(interactiveCanvas.manifest().allowedTools().contains("publish_artifact"));
        assertFalse(interactiveCanvas.manifest().allowedTools().contains("browser"));
        assertFalse(interactiveCanvas.body().toLowerCase(Locale.ROOT).contains("http.server"),
            "interactive-canvas 不得诱导启动阻塞式静态文件服务");
        assertFalse(interactiveCanvas.body().toLowerCase(Locale.ROOT).contains("simplehttpserver"),
            "interactive-canvas 不得诱导启动阻塞式静态文件服务");
        assertFalse(interactiveCanvas.body().contains("起本机预览"), "interactive-canvas 不得要求起本机预览服务");
        assertTrue(interactiveCanvas.body().contains("publish_artifact"),
            "interactive-canvas 应引导用 publish_artifact 交付");

        // 新增高频实战技能的关键动作与护栏抽检
        assertEquals("/mentor", builtins.find("architect-mentor").orElseThrow().manifest().command());
        assertTrue(builtins.find("architect-mentor").orElseThrow().body().contains("remember"));
        assertEquals("/grill-me", builtins.find("plan-interview").orElseThrow().manifest().command());
        assertTrue(builtins.find("plan-interview").orElseThrow().body().contains("ask_user"));
        assertEquals("/boost", builtins.find("deep-boost").orElseThrow().manifest().command());
        assertTrue(
            builtins.find("deep-boost").orElseThrow().manifest().allowedTools().contains(ToolNames.RECORD_HYPOTHESIS));
        assertTrue(builtins.find("deep-boost").orElseThrow().body().contains("对抗"));
        assertEquals("/teamwork", builtins.find("parallel-teamwork").orElseThrow().manifest().command());
        assertTrue(builtins.find("parallel-teamwork").orElseThrow().body().contains("merge_agent_worktree"));
        assertEquals("/swarm", builtins.find("swarm").orElseThrow().manifest().command());
        assertTrue(builtins.find("swarm").orElseThrow().body().contains("swarm_board"));
        Skill egoBrowser = builtins.find("ego-browser").orElseThrow();
        assertEquals("/ego-browser", egoBrowser.manifest().command());
        assertTrue(egoBrowser.manifest().allowedTools().contains("browser_agent"));
        assertTrue(egoBrowser.body().contains("Ego Lite"));
        assertTrue(egoBrowser.body().contains("handoff"));
        assertEquals("/learn", builtins.find("lesson-learn").orElseThrow().manifest().command());
        assertTrue(builtins.find("lesson-learn").orElseThrow().body().contains("propose_skill"));
        assertEquals("/git", builtins.find("git-workflow").orElseThrow().manifest().command());
        assertTrue(builtins.find("git-workflow").orElseThrow().body().contains("git_diff"));
        assertEquals("/api", builtins.find("api-design").orElseThrow().manifest().command());
        assertTrue(builtins.find("api-design").orElseThrow().body().contains("SSE"));
        assertEquals("/perf", builtins.find("perf-profile").orElseThrow().manifest().command());
        assertTrue(builtins.find("perf-profile").orElseThrow().body().contains("基线"));
        assertEquals("/a11y", builtins.find("a11y-polish").orElseThrow().manifest().command());
        assertTrue(builtins.find("a11y-polish").orElseThrow().body().contains("isComposing"));
        assertEquals("/ship", builtins.find("release-readiness").orElseThrow().manifest().command());
        assertTrue(builtins.find("release-readiness").orElseThrow().body().contains("Windows"));
        Skill humanCraft = builtins.find("human-craft").orElseThrow();
        assertEquals("/craft", humanCraft.manifest().command());
        assertFalse(humanCraft.manifest().defaultEager(), "human-craft 应默认按需加载，避免首轮抢占常规编码任务");
        assertFalse(builtins.find("code-review").orElseThrow().manifest().defaultEager(), "其他内置技能默认按需发现");
        assertTrue(humanCraft.manifest().allowedTools().contains("git_diff"));
        assertTrue(humanCraft.manifest().allowedTools().contains("remember"));
        assertTrue(humanCraft.body().lines().count() <= 50, "human-craft 主正文应保持精炼防上下文膨胀");
        assertTrue(humanCraft.body().contains("[禁止]"));
        assertTrue(humanCraft.body().contains("Review 导读"));
        assertEquals(List.of("references/data-concurrency.md", "references/java.md", "references/python-go.md",
            "references/typescript.md"), humanCraft.files());
        String javaRef = builtins.readFile(humanCraft, "references/java.md");
        assertTrue(javaRef.contains("System.out.println"));
        assertTrue(javaRef.contains("InterruptedException"));
        assertTrue(javaRef.contains("AutoCloseable"));
        assertTrue(builtins.readFile(humanCraft, "references/typescript.md").contains("AbortSignal"));
        assertTrue(builtins.readFile(humanCraft, "references/python-go.md").contains("context.Context"));
        assertTrue(builtins.readFile(humanCraft, "references/data-concurrency.md").contains("SELECT *"));

        Skill pairMentor = builtins.find("pair-mentor").orElseThrow();
        assertEquals("/pair", pairMentor.manifest().command());
        assertTrue(pairMentor.manifest().allowedTools().contains("code_symbol"));
        assertTrue(pairMentor.manifest().allowedTools().contains("git_diff"));
        assertTrue(pairMentor.manifest().allowedTools().contains("read_memory"));
        assertTrue(pairMentor.manifest().allowedTools().contains("remember"));
        assertTrue(pairMentor.body().contains("mode=\"references\""));
        assertTrue(pairMentor.body().contains("P0"));
        assertTrue(pairMentor.body().contains("P1"));
        assertTrue(pairMentor.body().contains("P2"));
        assertTrue(pairMentor.body().contains("让我自己改（你来把关）"));
    }

    @Test
    void concurrentScansAreSafe() throws Exception {
        Path root = Files.createDirectories(dir.resolve("skills"));
        write(root, "one", "---\ndescription: 唯一\n", "正文");

        var failure = new AtomicReference<RuntimeException>();
        var ready = new CountDownLatch(32);
        var done = new CountDownLatch(32);
        IntStream.range(0, 32).forEach(ignored -> Thread.ofVirtual().start(() -> {
            ready.countDown();
            try {
                assertEquals(1, SkillCatalog.scan(roots(noProject(), root)).list().size());
            } catch (RuntimeException e) {
                failure.compareAndSet(null, e);
            } finally {
                done.countDown();
            }
        }));
        ready.await();
        done.await();
        if (failure.get() != null) {
            throw failure.get();
        }
    }

    @Test
    void progressiveLazyLoadingDefersBodyAndFilesAndProtectsBuiltinQuota() throws Exception {
        Path root = Files.createDirectories(dir.resolve("lazy-skills"));
        Path skillDir = write(root, "deploy-helper", "---\ndescription: 部署助手：需要自动化发布与回滚校验时使用。\n", "执行发布步骤");
        Files.createDirectories(skillDir.resolve("scripts"));
        Files.writeString(skillDir.resolve("scripts/check.mjs"), "console.log('ok');");

        SkillCatalog catalog = SkillCatalog.scan(roots(noProject(), root), true);
        Skill skill = catalog.find("deploy-helper").orElseThrow();
        assertFalse(skill.isBodyLoaded(), "目录扫描阶段应仅索引元数据，不提前加载正文");
        assertFalse(skill.isFilesLoaded(), "目录扫描阶段应仅索引元数据，不提前遍历 scripts/ 子树");

        assertTrue(skill.body().contains("执行发布步骤"));
        assertTrue(skill.isBodyLoaded());
        assertEquals(List.of("scripts/check.mjs"), skill.files());
        assertTrue(skill.isFilesLoaded());

        Path resolved = catalog.resolveScriptPath(skill, "scripts/check.mjs");
        assertTrue(Files.isRegularFile(resolved));
        assertThrows(IllegalArgumentException.class, () -> catalog.resolveScriptPath(skill, "SKILL.md"));
        assertThrows(IllegalArgumentException.class, () -> catalog.resolveScriptPath(skill, "scripts/../SKILL.md"));

        // 内置技能独立配额：外部技能填满 MAX_SKILLS 时也不应挤掉内置技能
        Path fullRoot = Files.createDirectories(dir.resolve("full-skills"));
        for (int i = 0; i < SkillCatalog.MAX_SKILLS; i++) {
            write(fullRoot, "ext-" + i, "---\ndescription: 外部技能 " + i + "\n", "正文");
        }
        SkillCatalog withBuiltins = SkillCatalog.scan(roots(fullRoot, dir.resolve("missing")), true);
        assertTrue(withBuiltins.find("code-review").isPresent(), "内置技能应拥有独立配额，不被外部技能数量上限挤掉");
    }

    @Test
    void scanParsesSkillMdOnceAndReusesParsedBodyLazily() throws Exception {
        Path root = Files.createDirectories(dir.resolve("single-parse"));
        Path skillDir = write(root, "once-skill", "---\ndescription: 单次解析验证。\n", "已解析正文内容");

        SkillCatalog catalog = SkillCatalog.scan(roots(noProject(), root));
        Skill skill = catalog.find("once-skill").orElseThrow();
        assertFalse(skill.isBodyLoaded());

        // 扫描完成后移除磁盘文件，验证 body() 复用扫描阶段已解析正文而非二次读盘/重解析
        Files.delete(skillDir.resolve("SKILL.md"));
        assertEquals("已解析正文内容", skill.body());
        assertTrue(skill.isBodyLoaded());
    }

    @Test
    void resolveScriptPathNormalizesDotDotAndRejectsTraversalAndSymlinkEscapes() throws Exception {
        Path root = Files.createDirectories(dir.resolve("script-sec"));
        Path skillDir = write(root, "runner", "---\ndescription: 脚本安全测试。\n", "运行脚本");
        Files.createDirectories(skillDir.resolve("scripts/sub"));
        Path script = skillDir.resolve("scripts/check.mjs");
        Files.writeString(script, "console.log('safe');");
        Path outside = Files.createDirectories(dir.resolve("outside-scripts"));
        Path outsideScript = outside.resolve("evil.sh");
        Files.writeString(outsideScript, "echo evil");

        SkillCatalog catalog = SkillCatalog.scan(roots(noProject(), root));
        Skill skill = catalog.find("runner").orElseThrow();

        assertEquals(script.toRealPath(), catalog.resolveScriptPath(skill, "scripts/sub/../check.mjs"));
        assertEquals(script.toRealPath(), catalog.resolveScriptPath(skill, "scripts/./check.mjs"));
        assertThrows(IllegalArgumentException.class, () -> catalog.resolveScriptPath(skill, "scripts/.."));
        assertThrows(IllegalArgumentException.class, () -> catalog.resolveScriptPath(skill, "scripts/sub/.."));
        assertThrows(IllegalArgumentException.class, () -> catalog.resolveScriptPath(skill, "scripts/../SKILL.md"));
        assertThrows(IllegalArgumentException.class,
            () -> catalog.resolveScriptPath(skill, "scripts/sub/../../SKILL.md"));
        assertThrows(IllegalArgumentException.class,
            () -> catalog.resolveScriptPath(skill, "scripts/sub/../../../outside-scripts/evil.sh"));
        assertThrows(IllegalArgumentException.class, () -> catalog.resolveScriptPath(skill, "/etc/passwd"));
        assertThrows(IllegalArgumentException.class, () -> catalog.resolveScriptPath(skill, "C:/scripts/check.mjs"));
        assertThrows(IllegalArgumentException.class, () -> catalog.resolveScriptPath(skill, "scripts/check.mjs/"));

        Path escapeOut = skillDir.resolve("scripts/escape-out.sh");
        Path escapeSkillMd = skillDir.resolve("scripts/escape-skillmd.sh");
        try {
            Files.createSymbolicLink(escapeOut, outsideScript);
            Files.createSymbolicLink(escapeSkillMd, skillDir.resolve("SKILL.md"));
        } catch (IOException | UnsupportedOperationException e) {
            Assumptions.assumeTrue(false, "本机不支持创建符号链接");
            return;
        }
        SkillCatalog rescanned = SkillCatalog.scan(roots(noProject(), root));
        Skill rescannedSkill = rescanned.find("runner").orElseThrow();
        assertThrows(IllegalArgumentException.class,
            () -> rescanned.resolveScriptPath(rescannedSkill, "scripts/escape-out.sh"));
        assertThrows(IllegalArgumentException.class,
            () -> rescanned.resolveScriptPath(rescannedSkill, "scripts/escape-skillmd.sh"));
        assertFalse(rescannedSkill.files().contains("scripts/escape-out.sh"), "越出技能目录的符号链接不应出现在资源清单中");
    }
}
