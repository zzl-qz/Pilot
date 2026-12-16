package com.pilot.core.verify;

import java.io.IOException;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import com.pilot.core.message.ToolCall;
import com.pilot.core.message.ToolNames;
import com.pilot.core.tool.ProducesCheck;
import com.pilot.core.tool.Tool;
import com.pilot.core.tool.ToolResult;
import com.pilot.core.tool.ToolSchemas;
import com.pilot.core.tool.ToolSupport;

/**
 * 可执行 E2E 验收契约工具（工具名对齐 {@link ToolNames#RUN_E2E_SPEC}）：
 * 支持内联运行或加载 {@code .pilot/e2e/<name>.json}，可选落盘为回归契约，并输出可追溯的 Markdown 证据报告。
 */
public final class RunE2eSpecTool implements Tool, ProducesCheck {
    public static final String TOOL_NAME = ToolNames.RUN_E2E_SPEC;

    private final Path workspace;
    private final String defaultSessionId;
    private final E2eSpecRunner runner;

    public RunE2eSpecTool(Path workspace, String defaultSessionId) {
        this(workspace, defaultSessionId, new E2eSpecRunner());
    }

    public RunE2eSpecTool(Path workspace, String defaultSessionId, E2eSpecRunner runner) {
        this.workspace = Objects.requireNonNull(workspace, "workspace must not be null").toAbsolutePath().normalize();
        this.defaultSessionId =
            defaultSessionId == null || defaultSessionId.isBlank() ? "default" : defaultSessionId.strip();
        this.runner = runner == null ? new E2eSpecRunner() : runner;
    }

    @Override
    public String name() {
        return TOOL_NAME;
    }

    @Override
    public String description() {
        return "执行结构化 E2E 验收契约（支持 http 本机回环断言、无 shell 注入 command 断言、file_persistence 落盘断言、browser_assertion 浏览器运行态断言）。"
            + "可传入内联 spec 或加载 .pilot/e2e/<name>.json，支持 saveAs 沉淀回归套件并自动生成 .pilot/workflows/<sessionId>/e2e-report.md。";
    }

    @Override
    public Map<String, Object> parameters() {
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("spec", Map.of("type", "object", "description",
            "内联 E2E 验收契约 JSON 对象，包含 name、description、suiteTimeoutMs、scenarios（最多 50 条）"));
        properties.put("specJson", ToolSchemas.string("内联 E2E 验收契约 JSON 字符串（与 spec 二选一）"));
        properties.put("specPath", ToolSchemas.string("工作区 .pilot/e2e/ 下的契约名称或相对路径（如 smoke 或 .pilot/e2e/smoke.json）"));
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

    @Override
    @SuppressWarnings("unchecked")
    public ToolResult executeResult(Map<String, Object> args) {
        try {
            E2eAcceptanceSpec spec = resolveSpec(args);
            String saveAs = ToolSupport.stringArg(args, "saveAs");
            String savedSpecPath = "";
            if (saveAs != null) {
                savedSpecPath = E2eSpecRunner.saveSpec(workspace, saveAs, spec);
            }
            String sessionId = ToolSupport.stringArg(args, "sessionId");
            String effectiveSession = sessionId == null ? defaultSessionId : sessionId;
            E2eSpecReport report = runner.run(workspace, spec, effectiveSession);

            StringBuilder text = new StringBuilder();
            if (!savedSpecPath.isBlank()) {
                text.append("契约已沉淀至：").append(savedSpecPath).append('\n');
            }
            text.append(report.toSummaryText());

            String checkLine = buildCheckLine(spec.name(), report);
            List<String> changed = savedSpecPath.isBlank() ? List.of() : List.of(savedSpecPath);
            return new ToolResult(text.toString(), changed, checkLine == null ? List.of() : List.of(checkLine));
        } catch (IOException | RuntimeException e) {
            return ToolResult
                .text("ERROR: " + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
        }
    }

    @Override
    public String checkSummary(ToolCall call, String result) {
        if (result == null || result.isBlank() || result.startsWith("ERROR:")) {
            return null;
        }
        String firstLine = result.lines().filter(l -> l.startsWith("E2E 验收结果 [")).findFirst().orElse("");
        if (firstLine.isBlank()) {
            return null;
        }
        int start = firstLine.indexOf('[');
        int end = firstLine.indexOf(']', start + 1);
        String name = start >= 0 && end > start ? firstLine.substring(start + 1, end) : "suite";
        if (firstLine.contains(": PASS（")) {
            return TOOL_NAME + " " + name + " → exit 0";
        }
        if (firstLine.contains(": FAIL")) {
            return TOOL_NAME + " " + name + " → exit 1";
        }
        return TOOL_NAME + " " + name + " → UNAVAILABLE";
    }

    @SuppressWarnings("unchecked")
    private E2eAcceptanceSpec resolveSpec(Map<String, Object> args) throws IOException {
        if (args == null || args.isEmpty()) {
            throw new IllegalArgumentException("必须提供 spec、specJson 或 specPath 参数之一");
        }
        Object specObj = args.get("spec");
        if (specObj instanceof Map<?, ?> map) {
            return E2eAcceptanceSpec.fromMap((Map<String, Object>)map);
        }
        if (specObj instanceof String inline && !inline.isBlank()) {
            return E2eAcceptanceSpec.parse(inline);
        }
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
