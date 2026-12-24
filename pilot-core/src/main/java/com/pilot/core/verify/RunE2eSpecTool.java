package com.pilot.core.verify;

import com.pilot.core.message.ToolCall;
import com.pilot.core.message.ToolNames;
import com.pilot.core.tool.ProducesCheck;
import com.pilot.core.tool.Tool;
import com.pilot.core.tool.ToolResult;
import com.pilot.core.tool.ToolSchemas;
import com.pilot.core.tool.ToolSupport;
import com.pilot.kit.util.Checks;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 可执行 E2E 验收契约工具（对齐 ToolNames.RUN_E2E_SPEC）：支持内联运行或加载 `.pilot/e2e/<name>.json`、运行时变量覆盖、沉淀回归契约与 Markdown 报告输出
 */
public class RunE2eSpecTool implements Tool, ProducesCheck {

    public static final String TOOL_NAME = ToolNames.RUN_E2E_SPEC; // 工具注册名

    private final Path workspace; // 规范化后的工作区根目录
    private final String defaultSessionId; // 默认报告落盘会话 ID
    private final E2eSpecRunner runner; // 底层 E2E 契约运行引擎

    /** 使用默认运行引擎构造 E2E 工具 */
    public RunE2eSpecTool(Path workspace, String defaultSessionId) {
        this(workspace, defaultSessionId, new E2eSpecRunner());
    }

    /** 构造 E2E 工具，支持外部注入自定义 runner（单测或自定义执行器场景） */
    public RunE2eSpecTool(Path workspace, String defaultSessionId, E2eSpecRunner runner) {
        this.workspace = Checks.isNotNull(workspace, "workspace 不能为空").toAbsolutePath().normalize();
        this.defaultSessionId = defaultSessionId == null || defaultSessionId.isBlank()
                ? "default"
                : defaultSessionId.strip();
        this.runner = runner == null ? new E2eSpecRunner() : runner;
    }

    @Override
    public String name() {
        return TOOL_NAME;
    }

    /** 返回暴露给模型的工具说明文案 */
    @Override
    public String description() {
        return "执行结构化 E2E 验收契约（支持 http 本机回环断言、无 shell 注入 command 断言、file_persistence 落盘断言、"
                + "browser_assertion 多步浏览器交互与运行态断言，以及跨步骤 extractJsonPath/extractRegex 变量提取与 {{varName}} 插值）。"
                + "可传入内联 spec 或加载 .pilot/e2e/<name>.json，支持运行时 vars 覆盖端口/基址、saveAs 沉淀回归套件并自动生成 "
                + ".pilot/workflows/<sessionId>/e2e-report.md。";
    }

    /** 定义工具入参 JSON Schema，支持内联契约、路径加载、运行时变量和报告落盘选项 */
    @Override
    public Map<String, Object> parameters() {
        // 组装契约来源参数（spec / specJson / specPath 三选一）和运行控制参数
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("spec", Map.of(
                "type", "object",
                "description", "内联 E2E 验收契约 JSON 对象，包含 name、description、suiteTimeoutMs、vars（可选默认变量表）、"
                        + "scenarios（最多 50 条，支持 extractJsonPath/extractRegex 与 browserAssertion.actions 最多 20 步交互）"));
        properties.put("specJson", ToolSchemas.string("内联 E2E 验收契约 JSON 字符串（与 spec 二选一）"));
        properties.put("specPath", ToolSchemas.string("工作区 .pilot/e2e/ 下的契约名称或相对路径（如 smoke 或 .pilot/e2e/smoke.json）"));

        // 附加运行时变量覆盖、回归沉淀名与报告会话 ID 参数
        properties.put("vars", Map.of(
                "type", "object",
                "description", "可选：运行时模板变量键值对（如 {\"baseUrl\":\"http://127.0.0.1:54321\"}），"
                        + "与契约内置 vars 合并且运行时优先，让 .pilot/e2e/*.json 脱离写死端口复用"));
        properties.put("saveAs", ToolSchemas.string("可选：将本次内联契约持久化保存到 .pilot/e2e/<saveAs>.json 沉淀为回归套件"));
        properties.put("sessionId", ToolSchemas.string("可选：用于保存 .pilot/workflows/<sessionId>/e2e-report.md 的会话 ID"));
        return ToolSchemas.object(properties, List.of());
    }

    @Override
    public boolean readOnly() {
        return false;
    }

    @Override
    public String execute(Map<String, Object> args) {
        return executeResult(args).text();
    }

    /** 执行 E2E 验收契约，把落盘路径、报告摘要和完成门检查行一并封装成 ToolResult */
    @Override
    public ToolResult executeResult(Map<String, Object> args) {
        try {
            // 1. 解析契约与运行时覆盖变量，落盘前先校验合并后的变量表合法性
            E2eAcceptanceSpec spec = resolveSpec(args);
            Map<String, String> runtimeVars = resolveRuntimeVars(args);
            E2eTemplateVars.initialContext(spec.vars(), runtimeVars);

            // 2. 按需将契约沉淀到 .pilot/e2e/，并执行验收生成报告
            String saveAs = ToolSupport.stringArg(args, "saveAs");
            String savedSpecPath = saveAs != null ? E2eSpecRunner.saveSpec(workspace, saveAs, spec) : "";
            String sessionId = ToolSupport.stringArg(args, "sessionId");
            String effectiveSession = sessionId == null ? defaultSessionId : sessionId;
            E2eSpecReport report = runner.run(workspace, spec, effectiveSession, runtimeVars);

            // 3. 拼装工具摘要文本与验收检查行
            StringBuilder text = new StringBuilder();
            if (!savedSpecPath.isBlank()) {
                text.append("契约已沉淀至：").append(savedSpecPath).append('\n');
            }
            text.append(report.toSummaryText());

            String checkLine = buildCheckLine(spec.name(), report);
            List<String> changed = savedSpecPath.isBlank() ? List.of() : List.of(savedSpecPath);
            return new ToolResult(text.toString(), changed, checkLine == null ? List.of() : List.of(checkLine));
        } catch (IOException | RuntimeException e) {
            return ToolResult.text(
                    "ERROR: " + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
        }
    }

    /** 从历史工具输出文本反推完成门检查行，用于进程重启或续跑时还原验收记录 */
    @Override
    public String checkSummary(ToolCall call, String result) {
        if (result == null || result.isBlank() || result.startsWith("ERROR:")) {
            return null;
        }

        // 找到报告首行并抠出方括号里的套件名，找不到说明不是有效 E2E 输出
        String firstLine = result.lines().filter(l -> l.startsWith("E2E 验收结果 [")).findFirst().orElse("");
        if (firstLine.isBlank()) {
            return null;
        }
        int start = firstLine.indexOf('[');
        int end = firstLine.indexOf(']', start + 1);
        String name = start >= 0 && end > start ? firstLine.substring(start + 1, end) : "suite";

        // 按 PASS / FAIL / 其余不可用映射成统一检查行格式
        if (firstLine.contains(": PASS（")) {
            return TOOL_NAME + " " + name + " → exit 0";
        }
        if (firstLine.contains(": FAIL")) {
            return TOOL_NAME + " " + name + " → exit 1";
        }
        return TOOL_NAME + " " + name + " → UNAVAILABLE";
    }

    /** 按 spec 对象 -> spec 内联串 -> specJson -> specPath 的优先级解析验收契约 */
    @SuppressWarnings("unchecked")
    private E2eAcceptanceSpec resolveSpec(Map<String, Object> args) throws IOException {
        if (args == null || args.isEmpty()) {
            throw new IllegalArgumentException("必须提供 spec、specJson 或 specPath 参数之一");
        }

        // 优先吃直接传进来的 spec 对象或 JSON 字符串
        Object specObj = args.get("spec");
        if (specObj instanceof Map<?, ?> map) {
            return E2eAcceptanceSpec.fromMap((Map<String, Object>) map);
        }
        if (specObj instanceof String inline && !inline.isBlank()) {
            return E2eAcceptanceSpec.parse(inline);
        }

        // 其次吃 specJson 字符串，最后按 specPath 从 .pilot/e2e/ 加载
        String specJson = ToolSupport.stringArg(args, "specJson");
        if (specJson != null) {
            return E2eAcceptanceSpec.parse(specJson);
        }
        String specPath = ToolSupport.stringArg(args, "specPath");
        if (specPath != null) {
            return E2eSpecRunner.loadSpec(workspace, specPath);
        }
        throw new IllegalArgumentException("必须提供 spec、specJson 或 specPath 参数之一");
    }

    /** 解析并校验调用方传入的运行时模板变量表，只允许字符串/数字/布尔等标量值 */
    private static Map<String, String> resolveRuntimeVars(Map<String, Object> args) {
        if (args == null || !args.containsKey("vars") || args.get("vars") == null) {
            return Map.of();
        }

        // 先确认 vars 本身是 Map 对象，空 Map 直接返回
        Object raw = args.get("vars");
        Checks.isTrue(raw instanceof Map<?, ?>, "vars 必须是字符串键值对对象");
        Map<?, ?> rawMap = (Map<?, ?>) raw;
        if (rawMap.isEmpty()) {
            return Map.of();
        }

        // 逐个键值对校验键必须是字符串、值必须是标量，挡掉嵌套对象或数组
        Map<String, String> resolved = new LinkedHashMap<>(rawMap.size());
        for (Map.Entry<?, ?> entry : rawMap.entrySet()) {
            Checks.isTrue(entry.getKey() instanceof String, "vars 变量名必须为字符串");
            String key = (String) entry.getKey();
            Object value = entry.getValue();
            Checks.isTrue(value instanceof String || value instanceof Number || value instanceof Boolean,
                    "vars 中变量 " + key + " 的值必须为标量（字符串/数字/布尔）");
            resolved.put(key, String.valueOf(value));
        }
        return Collections.unmodifiableMap(resolved);
    }

    /** 把当次 E2E 报告折算成一条完成门能识别的检查摘要行（exit 0 / exit 1 / UNAVAILABLE） */
    private static String buildCheckLine(String specName, E2eSpecReport report) {
        String safe = specName == null || specName.isBlank() ? "suite" : specName;
        if (report.allPassed()) {
            return TOOL_NAME + " " + safe + " → exit 0";
        }
        if (report.hasFailures()) {
            return TOOL_NAME + " " + safe + " → exit 1";
        }
        return TOOL_NAME + " " + safe + " → UNAVAILABLE";
    }
}
