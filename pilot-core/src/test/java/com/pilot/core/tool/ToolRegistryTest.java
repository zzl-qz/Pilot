package com.pilot.core.tool;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.message.ToolNames;
import com.pilot.core.model.ModelProfile;
import com.pilot.core.model.ToolDefinition;
import com.pilot.core.permission.PermissionRuleStore;
import com.pilot.core.prompt.PromptLibrary;
import com.pilot.core.tool.agent.EnableToolsTool;

class ToolRegistryTest {
    private final ToolRegistry registry = new ToolRegistry();

    @Test
    void registersAndFindsToolsByName() {
        registry.register(tool("list_dir", "列目录"));
        registry.register(tool("read_file", "读文件"));

        assertTrue(registry.find("list_dir").isPresent());
        assertEquals("读文件", registry.find("read_file").orElseThrow().description());
        assertFalse(registry.find("search_text").isPresent());
        assertFalse(registry.find(null).isPresent());
    }

    @Test
    void rejectsDuplicateRegistration() {
        registry.register(tool("list_dir", "列目录"));
        assertThrows(IllegalArgumentException.class, () -> registry.register(tool("list_dir", "重复")));
    }

    @Test
    void declarationsRespectOnlyUnconditionalDenialsAndKeepDeferredOrder(@TempDir Path workspace) throws IOException {
        PermissionRuleStore.saveWorkspaceDenyAsk(workspace,
            List.of("Apply_Patch", "edit_file(src/private/**)", "run_command(rm:*)", "browser", "mcp_hidden"),
            List.of("read_file", "office"));
        registry.withDeclarationDenials(() -> PermissionRuleStore.load(null, workspace).denyRules());
        registry.register(tool("apply_patch", "补丁"));
        registry.register(tool("edit_file", "编辑"));
        registry.register(tool("read_file", "读文件"));
        registry.register(tool("run_command", "运行命令"));
        registry.register(tool("office", "办公"));
        registry.register(tool("browser", "浏览器"));
        registry.registerDeferred(tool("mcp_hidden", "动态扩展"));
        registry.registerDeferred(tool("mcp_visible", "其他扩展"));

        List<ToolDefinition> before = registry.definitions();
        assertEquals(List.of("edit_file", "read_file", "run_command"),
            before.stream().map(ToolDefinition::name).toList());
        assertTrue(registry.find("apply_patch").isPresent());
        assertFalse(registry.names().contains("apply_patch"));
        assertEquals(List.of("mcp_visible", "office"), registry.searchDeferred("*").stream().map(Tool::name).toList());
        var result = registry.enableDetailed(List.of("office", "browser", "apply_patch", "mcp_hidden", "mcp_visible"));
        assertEquals(Set.of("browser", "apply_patch", "mcp_hidden"), result.unavailable().keySet());
        assertEquals(List.of("office", "mcp_visible"), result.opened());
        registry.enableIfDeferred("browser");
        assertEquals(result.opened(), registry.enabledDeferredTools());
        List<ToolDefinition> expanded = registry.definitions();
        assertEquals(before, expanded.subList(0, before.size()));
        assertEquals(List.of("office", "mcp_visible"),
            expanded.stream().skip(before.size()).map(ToolDefinition::name).toList());
    }

    @Test
    void changingAnExplicitDenyAffectsOnlyTheDeclaredSurface(@TempDir Path workspace) throws IOException {
        registry.register(tool("edit_file", "编辑"));
        registry.register(tool("browser", "浏览器"));
        registry.register(tool("office", "离线", Availability.unavailable("尚未配置")));
        registry.enable(List.of("browser"));
        registry.withDeclarationDenials(() -> PermissionRuleStore.load(null, workspace).denyRules());
        List<ToolDefinition> original = registry.definitions();

        PermissionRuleStore.saveWorkspaceDenyAsk(workspace, List.of("*"), List.of());
        assertTrue(registry.definitions().isEmpty());
        assertTrue(registry.searchDeferred("*").isEmpty());
        assertTrue(registry.find("browser").isPresent());
        assertEquals(List.of("browser"), registry.enabledDeferredTools());

        PermissionRuleStore.saveWorkspaceDenyAsk(workspace, List.of("*(private/**)"), List.of("browser"));
        assertEquals(original, registry.definitions());
        assertEquals(List.of("edit_file", "browser"), original.stream().map(ToolDefinition::name).toList());
        assertTrue(registry.enable(List.of("office")).isEmpty());
    }

    @Test
    void nestedRegistriesShareLiveDeclarationRulesButNotToolState(@TempDir Path workspace) throws IOException {
        registry.withDeclarationDenials(() -> PermissionRuleStore.load(null, workspace).denyRules());
        registry.register(tool("read_file", "仅父表注册"));
        ToolRegistry child = new ToolRegistry(registry);
        ToolRegistry leaf = new ToolRegistry(child);
        leaf.register(tool("browser", "子代理浏览器"));
        leaf.enable(List.of("browser"));
        assertTrue(leaf.find("read_file").isEmpty());
        assertTrue(registry.enabledDeferredTools().isEmpty());
        assertTrue(child.find("browser").isEmpty());

        PermissionRuleStore.saveWorkspaceDenyAsk(workspace, List.of("browser"), List.of());
        assertTrue(leaf.definitions().isEmpty());
        assertTrue(leaf.searchDeferred("*").isEmpty());
        assertTrue(leaf.enable(List.of("browser")).isEmpty());
        assertTrue(leaf.find("browser").isPresent(), "声明过滤不改变执行层查找");
        PermissionRuleStore.saveWorkspaceDenyAsk(workspace, List.of(), List.of("browser"));
        assertEquals(Set.of("browser"), leaf.names());
    }

    @Test
    void exposesSortedDefinitions() {
        registry.register(tool("read_file", "读文件"));
        registry.register(tool("list_dir", "列目录"));

        List<String> names = registry.definitions().stream().map(definition -> definition.name()).toList();
        assertEquals(List.of("list_dir", "read_file"), names);
        assertEquals("列目录", registry.definitions().get(0).description());
    }

    @Test
    void enablingADeferredToolOnlyAppendsItAfterTheCoreTools() {
        registry.register(tool("apply_patch", "改文件"));
        registry.register(tool("browser", "浏览器"));
        registry.register(tool("edit_file", "编辑"));
        registry.register(tool("read_file", "读文件"));
        registry.register(tool("run_command", "跑命令"));
        List<ToolDefinition> core = registry.definitions();
        assertEquals(List.of("apply_patch", "edit_file", "read_file", "run_command"),
            core.stream().map(ToolDefinition::name).toList());

        registry.enable(List.of("browser"));

        List<ToolDefinition> expanded = registry.definitions();
        assertEquals(List.of("apply_patch", "edit_file", "read_file", "run_command", "browser"),
            expanded.stream().map(ToolDefinition::name).toList());
        // 开启 browser 不改动核心工具的位置与内容，前缀缓存才不会被整体作废
        assertEquals(core, expanded.subList(0, core.size()));
    }

    @Test
    void registerTailAppendsAfterCoreAlphabeticalOrderWithoutShiftingPrefix() {
        registry.register(tool("edit_file", "改文件"));
        registry.register(tool("read_file", "读文件"));
        registry.register(tool("run_command", "跑命令"));
        List<ToolDefinition> coreBefore = registry.definitions();
        assertEquals(List.of("edit_file", "read_file", "run_command"),
            coreBefore.stream().map(ToolDefinition::name).toList());

        // 字母序靠前的阶段/运行期工具通过 registerTail 注册，只能追加到核心段之后
        registry.registerTail(tool("classify_request", "请求分类"));
        registry.registerTail(tool("read_tool_output", "读取归档输出"));
        List<ToolDefinition> afterTail = registry.definitions();
        assertEquals(List.of("edit_file", "read_file", "run_command", "classify_request", "read_tool_output"),
            afterTail.stream().map(ToolDefinition::name).toList());
        assertEquals(coreBefore, afterTail.subList(0, coreBefore.size()));

        // 移除尾部工具同样不推移核心前缀
        registry.remove("classify_request");
        List<ToolDefinition> afterRemove = registry.definitions();
        assertEquals(List.of("edit_file", "read_file", "run_command", "read_tool_output"),
            afterRemove.stream().map(ToolDefinition::name).toList());
        assertEquals(coreBefore, afterRemove.subList(0, coreBefore.size()));
    }

    @Test
    void memoryToolsAreDeferredAndAppendedAtTailWhenEnabled() {
        registry.register(tool("read_file", "读文件"));
        registry.register(tool("read_memory", "读记忆"));
        registry.register(tool("remember", "写记忆"));

        List<ToolDefinition> core = registry.definitions();
        assertEquals(List.of("read_file"), core.stream().map(ToolDefinition::name).toList());

        registry.enable(List.of("remember", "read_memory"));
        assertEquals(List.of("read_file", "remember", "read_memory"),
            registry.definitions().stream().map(ToolDefinition::name).toList());
        assertEquals(core, registry.definitions().subList(0, 1));
    }

    @Test
    void codeDiagnosticsIsExposedAsCoreToolWhenAvailable() {
        registry.register(tool("read_file", "读文件"));
        registry.register(tool("code_diagnostics", "代码诊断"));
        assertEquals(List.of("code_diagnostics", "read_file"),
            registry.definitions().stream().map(ToolDefinition::name).toList());
    }

    @Test
    void enabledDeferredToolsKeepTheirActivationOrder() {
        registry.register(tool("read_file", "读文件"));
        registry.register(tool("browser", "浏览器"));
        registry.register(tool("office", "办公文档"));

        registry.enable(List.of("office", "browser"));
        assertEquals(List.of("read_file", "office", "browser"),
            registry.definitions().stream().map(ToolDefinition::name).toList());
        assertEquals(List.of("office", "browser"), registry.enabledDeferredTools());

        assertEquals(List.of("office"), registry.enable(List.of("office")), "重复启用仍要告知模型已经可用");
        assertEquals(List.of("read_file", "office", "browser"),
            registry.definitions().stream().map(ToolDefinition::name).toList());
        assertEquals(List.of("office", "browser"), registry.enabledDeferredTools(), "重复启用不能改变激活顺序");
    }

    @Test
    void exposesRegisteredNamesForPromptFiltering() {
        registry.register(tool("read_file", "读文件"));
        registry.register(tool("list_dir", "列目录"));

        assertEquals(Set.of("read_file", "list_dir"), registry.names());
    }

    @Test
    void unavailableToolsStayFindableButAreHiddenFromTheModel() {
        registry.register(tool("read_file", "读文件"));
        registry.register(tool("browser", "浏览器", Availability.unavailable("未检测到 Chrome")));

        assertTrue(registry.find("browser").isPresent());
        assertEquals(Set.of("read_file"), registry.names());
        assertEquals(List.of("read_file"), registry.definitions().stream().map(d -> d.name()).toList());
        assertEquals(Map.of("browser", "未检测到 Chrome"), registry.unavailable());
        assertEquals(List.of("read_file"), registry.availableTools().stream().map(Tool::name).toList());
    }

    @Test
    void availabilityIsReevaluatedOnEveryQuery() {
        AtomicReference<Availability> state = new AtomicReference<>(Availability.unavailable("starting"));
        registry.register(new Tool() {
            public String name() {
                return "browser";
            }

            public String description() {
                return "b";
            }

            public Map<String, Object> parameters() {
                return Map.of("type", "object");
            }

            public boolean readOnly() {
                return true;
            }

            public Availability availability() {
                return state.get();
            }

            public String execute(Map<String, Object> args) {
                return "";
            }
        });
        assertTrue(registry.names().isEmpty());

        state.set(Availability.ready());
        registry.enable(List.of("browser"));

        assertEquals(Set.of("browser"), registry.names());
        assertTrue(registry.unavailable().isEmpty());
    }

    @Test
    void aThrowingAvailabilityProbeCountsAsUnavailable() {
        registry.register(new Tool() {
            public String name() {
                return "browser";
            }

            public String description() {
                return "b";
            }

            public Map<String, Object> parameters() {
                return Map.of("type", "object");
            }

            public boolean readOnly() {
                return true;
            }

            public Availability availability() {
                throw new IllegalStateException("boom");
            }

            public String execute(Map<String, Object> args) {
                return "";
            }
        });

        assertTrue(registry.names().isEmpty());
        assertTrue(registry.unavailable().get("browser").contains("boom"));
    }

    @Test
    void enableToolsChecksAvailabilitySupportsDynamicDeferredAndQueryDiscovery() {
        registry.register(tool("read_file", "读文件"));
        registry.register(tool("mcp_call", "调用 MCP 工具", Availability.unavailable("尚未配置 .mcp.json")));
        registry.registerDeferred(tool("mcp_linear_search", "搜索 Linear 工单与任务"));
        EnableToolsTool enableTool = new EnableToolsTool(registry);

        // 未启用前不暴露给模型
        assertEquals(List.of("read_file"), registry.definitions().stream().map(ToolDefinition::name).toList());

        // 关键词发现
        String found = enableTool.execute(Map.of("query", "linear"));
        assertTrue(found.contains("mcp_linear_search"), found);

        // 不可用工具绝不误报“已打开”
        String unavailableResp = enableTool.execute(Map.of("names", List.of("mcp_call")));
        assertFalse(unavailableResp.contains("已打开：mcp_call"), unavailableResp);
        assertTrue(unavailableResp.contains("当前不可用，未打开"), unavailableResp);
        assertTrue(unavailableResp.contains("尚未配置 .mcp.json"), unavailableResp);
        assertTrue(registry.enabledDeferredTools().isEmpty());

        // 打开动态延迟工具
        String okResp = enableTool.execute(Map.of("names", List.of("mcp_linear_search", "nonexistent_tool")));
        assertTrue(okResp.contains("已打开：mcp_linear_search"), okResp);
        assertTrue(okResp.contains("未找到以下工具：nonexistent_tool"), okResp);
        assertEquals(List.of("read_file", "mcp_linear_search"),
            registry.definitions().stream().map(ToolDefinition::name).toList());

        // 重复开启已打开的扩展工具：幂等、不报错、不重复登记，并明确告知此前已打开可直接调用
        String repeatResp = enableTool.execute(Map.of("names", List.of("mcp_linear_search")));
        assertFalse(repeatResp.startsWith("ERROR:"), repeatResp);
        assertFalse(repeatResp.contains("已打开：mcp_linear_search"), repeatResp);
        assertTrue(repeatResp.contains("此前已打开，可直接调用（无需重复 enable_tools）：mcp_linear_search"), repeatResp);
        assertEquals(List.of("mcp_linear_search"), registry.enabledDeferredTools());
        assertEquals(List.of("read_file", "mcp_linear_search"),
            registry.definitions().stream().map(ToolDefinition::name).toList());

        // 请求已默认就绪的内置核心工具：返回清晰友好的已就绪提示而非报错，且 query 检索核心工具也能明确告知可直接调用
        registry.register(tool("run_command", "运行命令"));
        String coreReady = enableTool.execute(Map.of("names", List.of("run_command")));
        assertFalse(coreReady.startsWith("ERROR:"), coreReady);
        assertTrue(coreReady.contains("默认已就绪") && coreReady.contains("run_command"), coreReady);
        String coreQuery = enableTool.execute(Map.of("query", "run_command"));
        assertTrue(coreQuery.contains("默认已就绪") && coreQuery.contains("run_command"), coreQuery);
        assertTrue(enableTool.description().contains("默认已就绪"), enableTool.description());
    }

    @Test
    void webFetchIsSessionDeferredAndDirectRegistrationLeavesItCoreForScopedSubagents() {
        assertTrue(ToolRegistry.SESSION_DEFERRED.contains(ToolNames.WEB_SEARCH));
        assertTrue(ToolRegistry.SESSION_DEFERRED.contains(ToolNames.WEB_FETCH));

        registry.register(tool("read_file", "读文件"));
        registry.register(tool(ToolNames.WEB_FETCH, "抓取网页"));

        // 裸注册表直接 register 时 SESSION_DEFERRED 不延迟（保障窄白名单子代理与 review 模式直接暴露）
        assertEquals(List.of("read_file", ToolNames.WEB_FETCH),
            registry.definitions().stream().map(ToolDefinition::name).toList());

        // 主会话装配通过 registerDeferred 登记后，首轮隐藏、直调时尾部追加且不改核心顺序
        ToolRegistry session = new ToolRegistry();
        session.register(tool("read_file", "读文件"));
        session.registerDeferred(tool(ToolNames.WEB_FETCH, "抓取网页"));
        List<ToolDefinition> core = session.definitions();
        assertEquals(List.of("read_file"), core.stream().map(ToolDefinition::name).toList());
        assertTrue(session.isDeferred(ToolNames.WEB_FETCH));

        session.enableIfDeferred(ToolNames.WEB_FETCH);
        List<ToolDefinition> expanded = session.definitions();
        assertEquals(List.of("read_file", ToolNames.WEB_FETCH), expanded.stream().map(ToolDefinition::name).toList());
        assertEquals(core, expanded.subList(0, core.size()));
    }

    @Test
    void coreToolExposureKeepsManageServiceAndEverydayCodingToolsCoreWhileDeferringSpecializedTools() {
        assertFalse(
            CoreToolExposure.isSessionDeferred(ToolNames.MANAGE_SERVICE, CoreToolExposure.EditMode.EDIT_AND_CREATE));
        assertFalse(CoreToolExposure.isSessionDeferred(ToolNames.MANAGE_SERVICE, CoreToolExposure.EditMode.PATCH_ONLY));
        assertFalse(registry.isDeferred(ToolNames.MANAGE_SERVICE));
        assertFalse(registry.isDeferred(ToolNames.COMMAND_STATUS));
        assertFalse(registry.isDeferred(ToolNames.COMMAND_LOGS));
        assertFalse(registry.isDeferred(ToolNames.STOP_COMMAND));
        assertTrue(registry.isDeferred(ToolNames.RUN_E2E_SPEC));
        assertTrue(registry.isDeferred(ToolNames.PROMOTE_GOAL));
        assertTrue(registry.isDeferred("command_tasks"));
        assertTrue(registry.isDeferred(ToolNames.COMMAND_INPUT));

        // 默认模式：日常高频编码原语与 spawn_agent 首轮直接暴露（消除中途 enable_tools 导致的 KV Cache 失效）
        for (String coreTool : List.of(ToolNames.EDIT_FILE, ToolNames.CREATE_FILE, ToolNames.WRITE_FILE,
            ToolNames.DELETE_FILE, ToolNames.MOVE_FILE, ToolNames.LIST_DIR, ToolNames.COMMAND_LOGS,
            ToolNames.STOP_COMMAND, "code_diagnostics", "git_status", "git_diff", ToolNames.SPAWN_AGENT)) {
            assertFalse(CoreToolExposure.isSessionDeferred(coreTool, CoreToolExposure.EditMode.EDIT_AND_CREATE),
                "日常高频工具首轮不应延迟：" + coreTool);
            assertFalse(registry.isDeferred(coreTool), "日常高频工具不应在全局 DEFERRED 中：" + coreTool);
        }
        assertFalse(CoreToolExposure.isSessionDeferred(ToolNames.SPAWN_AGENT, CoreToolExposure.EditMode.PATCH_ONLY));

        // 重叠编辑工具与低频/专精工具仍保持延迟加载
        for (String deferredTool : List.of(ToolNames.APPLY_PATCH, ToolNames.ANCHORED_EDIT, "code_symbol",
            ToolNames.READ_SYMBOL, ToolNames.IMPACT_RADIUS, "git_log", ToolNames.GIT_BRANCH, ToolNames.GIT_COMMIT,
            ToolNames.GIT_STASH, ToolNames.WEB_SEARCH, ToolNames.WEB_FETCH)) {
            assertTrue(CoreToolExposure.isSessionDeferred(deferredTool, CoreToolExposure.EditMode.EDIT_AND_CREATE),
                "低频或重叠工具首轮应保持延迟：" + deferredTool);
        }

        // 补丁优先模式：互斥切换为 apply_patch 核心，edit_file + create_file + write_file 延迟
        assertFalse(CoreToolExposure.isSessionDeferred(ToolNames.APPLY_PATCH, CoreToolExposure.EditMode.PATCH_ONLY));
        assertTrue(CoreToolExposure.isSessionDeferred(ToolNames.EDIT_FILE, CoreToolExposure.EditMode.PATCH_ONLY));
        assertTrue(CoreToolExposure.isSessionDeferred(ToolNames.CREATE_FILE, CoreToolExposure.EditMode.PATCH_ONLY));
        assertTrue(CoreToolExposure.isSessionDeferred(ToolNames.WRITE_FILE, CoreToolExposure.EditMode.PATCH_ONLY));

        ToolRegistry session = new ToolRegistry();
        session.register(tool(ToolNames.MANAGE_SERVICE, "管理本地服务"));
        session.registerDeferred(tool(ToolNames.BROWSER_AGENT, "委派浏览器子代理完成 UI 点击验收与截图"));
        session.registerDeferred(tool(ToolNames.APPLY_PATCH, "应用跨文件补丁"));
        session.registerDeferred(tool(ToolNames.WEB_FETCH, "抓取网页内容"));
        session.register(tool(ToolNames.RUN_E2E_SPEC, "运行端到端验收契约"));
        String catalog = new EnableToolsTool(session).execute(Map.of("query", "*"));
        assertTrue(catalog.contains("- browser_agent："), catalog);
        assertTrue(catalog.contains("- apply_patch："), catalog);
        assertTrue(catalog.contains("- web_fetch："), catalog);
        assertTrue(catalog.contains("- run_e2e_spec："), catalog);
        assertFalse(new EnableToolsTool(session).description().contains("apply_patch"),
            "enable_tools 核心描述不应主动诱导模型从 edit_file 切到 apply_patch");
        String applyPatchDoc = PromptLibrary.classpathOnly().get("tools/apply_patch");
        assertFalse(applyPatchDoc.contains("已有 edit_file 时通常无需启用"), applyPatchDoc);
        assertFalse(applyPatchDoc.contains("改用聚焦的 `edit_file`"), applyPatchDoc);
        assertFalse(applyPatchDoc.contains("必须位于已读区间"), applyPatchDoc);
        assertFalse(applyPatchDoc.contains("同一文件只出现一次"), applyPatchDoc);

        // 编辑模式解析：无画像/通用模型 auto 保持 EDIT_AND_CREATE，GPT-5/6/Codex 自动 PATCH_ONLY，显式配置始终优先生效
        assertEquals(CoreToolExposure.EditMode.EDIT_AND_CREATE, CoreToolExposure.resolveEditMode(null, null));
        assertEquals(CoreToolExposure.EditMode.EDIT_AND_CREATE, CoreToolExposure.resolveEditMode(null, "auto"));
        assertEquals(CoreToolExposure.EditMode.EDIT_AND_CREATE, CoreToolExposure.resolveEditMode(null, "edit"));
        assertEquals(CoreToolExposure.EditMode.PATCH_ONLY, CoreToolExposure.resolveEditMode(null, "patch"));
        assertEquals(CoreToolExposure.EditMode.PATCH_ONLY, CoreToolExposure.resolveEditMode(null, "PATCH_ONLY"));
        var invalid =
            assertThrows(IllegalArgumentException.class, () -> CoreToolExposure.resolveEditMode(null, "unknown-mode"));
        assertTrue(invalid.getMessage().contains("unknown-mode"), invalid.getMessage());
    }

    @Test
    void modelProfilePrefersPatchEditRoutesGpt56CodexRelaySafeAndRespectsExplicitOverrides() {
        for (String model : List.of("gpt-5", "gpt-5.1", "gpt-5.4", "gpt-5-mini", "gpt-6-sol", "openai/gpt-5.4",
            "openrouter/openai/gpt-5-codex", "codex", "codex-mini-latest", "o3-codex", "GPT-5.2-CODEX")) {
            // 中转网关常见 provider="generic"，仍必须按模型名正确识别并切至 PATCH_ONLY
            ModelProfile relayProfile =
                ModelProfile.resolve(null, model, ModelProfile.PROVIDER_GENERIC, null, null, null, null, null, null);
            assertTrue(relayProfile.prefersPatchEdit(), "模型应偏好补丁编辑（中转安全）: " + model);
            assertEquals(CoreToolExposure.EditMode.PATCH_ONLY, CoreToolExposure.resolveEditMode(relayProfile, "auto"),
                model);
            assertEquals(CoreToolExposure.EditMode.PATCH_ONLY, CoreToolExposure.resolveEditMode(relayProfile, ""),
                model);
            assertEquals(CoreToolExposure.EditMode.PATCH_ONLY, CoreToolExposure.resolveEditMode(relayProfile, null),
                model);
            assertEquals(CoreToolExposure.EditMode.EDIT_AND_CREATE,
                CoreToolExposure.resolveEditMode(relayProfile, "edit"), "显式 edit 覆盖必须生效: " + model);
        }

        for (String model : List.of("claude-sonnet-4-6", "anthropic/claude-opus-4-6", "deepseek-chat",
            "deepseek-reasoner", "gemini-2.5-pro", "google/gemini-3-pro", "qwen3-coder", "glm-4.7", "minimax-m2",
            "gpt-4o", "gpt-4.1", "")) {
            ModelProfile profile =
                ModelProfile.resolve(null, model, ModelProfile.PROVIDER_GENERIC, null, null, null, null, null, null);
            assertFalse(profile.prefersPatchEdit(), "非 GPT-5/6/Codex 模型不应默认切 PATCH_ONLY: " + model);
            assertEquals(CoreToolExposure.EditMode.EDIT_AND_CREATE, CoreToolExposure.resolveEditMode(profile, "auto"),
                model);
            assertEquals(CoreToolExposure.EditMode.PATCH_ONLY, CoreToolExposure.resolveEditMode(profile, "patch"),
                "显式 patch 覆盖必须生效: " + model);
        }
    }

    private static Tool tool(String name, String description, Availability availability) {
        return new Tool() {
            public String name() {
                return name;
            }

            public String description() {
                return description;
            }

            public Map<String, Object> parameters() {
                return Map.of("type", "object");
            }

            public boolean readOnly() {
                return true;
            }

            public Availability availability() {
                return availability;
            }

            public String execute(Map<String, Object> args) {
                return "";
            }
        };
    }

    private static Tool tool(String name, String description) {
        return new Tool() {
            @Override
            public String name() {
                return name;
            }

            @Override
            public String description() {
                return description;
            }

            @Override
            public Map<String, Object> parameters() {
                return Map.of("type", "object");
            }

            @Override
            public boolean readOnly() {
                return true;
            }

            @Override
            public String execute(Map<String, Object> args) {
                return "";
            }
        };
    }
}
