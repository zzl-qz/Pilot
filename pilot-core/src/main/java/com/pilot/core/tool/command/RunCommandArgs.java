package com.pilot.core.tool.command;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.pilot.core.prompt.PromptLibrary;
import com.pilot.core.tool.ToolSchemas;
import com.pilot.core.util.Texts;
import com.pilot.kit.util.Checks;

import lombok.EqualsAndHashCode;
import lombok.Getter;

/**
 * run_command 工具参数对象与 Schema/描述定义：统一解析校验调用参数、超时时间及出沙箱申请理由
 */
@Getter
@EqualsAndHashCode
class RunCommandArgs {

    static final long DEFAULT_TIMEOUT_MS = 120_000L; // 前台命令默认超时（120 秒）
    static final long MAX_TIMEOUT_MS = 600_000L; // 单次命令允许设置的最大超时（600 秒）

    private final String command; // 去空白后的原始命令文本
    private final String workdir; // 可选工作目录参数
    private final Boolean unsandboxed; // 是否显式申请脱离 OS 沙箱
    private final String escalationReason; // 申请脱离沙箱时的说明文本
    private final Boolean background; // 是否后台执行
    private final Boolean interactive; // 是否保留 stdin 供交互写入
    private final Boolean pty; // 是否申请启用伪终端 PTY
    private final Object timeoutSeconds; // 原始超时秒数参数

    RunCommandArgs(String command, String workdir, Boolean unsandboxed, String escalationReason, Boolean background,
        Boolean interactive, Boolean pty, Object timeoutSeconds) {
        this.command = command;
        this.workdir = workdir;
        this.unsandboxed = unsandboxed;
        this.escalationReason = escalationReason;
        this.background = background;
        this.interactive = interactive;
        this.pty = pty;
        this.timeoutSeconds = timeoutSeconds;
    }

    /**
     * 解析并校验工具调用入参，非法类型或空 workdir 直接抛出 IllegalArgumentException
     */
    static RunCommandArgs parse(Map<String, Object> args) {
        Map<String, Object> safe = args == null ? Map.of() : args;

        // 清洗 command 与可选 workdir：空白命令归为 null，由后续准备步骤统一报缺参
        Object rawCommand = safe.get("command");
        String command = rawCommand == null ? null : rawCommand.toString().strip();
        if (command != null && command.isEmpty()) {
            command = null;
        }
        Object rawWorkdir = safe.get("workdir");
        String workdir = null;
        if (rawWorkdir != null) {
            Checks.isTrue(rawWorkdir instanceof String && !((String)rawWorkdir).isBlank(),
                "workdir 必须是工作区内的非空目录路径");
            workdir = (String)rawWorkdir;
        }

        // 强校验布尔开关和出沙箱理由的类型，避免模型误传字符串 "true" 造成静默语义偏差
        Object rawEscalation = safe.get("escalation_reason");
        Checks.isTrue(rawEscalation == null || rawEscalation instanceof String, "escalation_reason 必须是字符串");
        Boolean unsandboxed = booleanValue(safe, "unsandboxed");
        Boolean background = booleanValue(safe, "background");
        Boolean interactive = booleanValue(safe, "interactive");
        Boolean pty = booleanValue(safe, "pty");
        return new RunCommandArgs(command, workdir, unsandboxed, (String)rawEscalation, background, interactive, pty,
            safe.get("timeoutSeconds"));
    }

    /**
     * 为受管本地服务构造后台常驻运行参数
     */
    static RunCommandArgs forService(String rawCommand, String workdir) {
        Map<String, Object> raw = new LinkedHashMap<>();
        if (rawCommand != null) {
            raw.put("command", rawCommand);
        }
        if (workdir != null && !workdir.isBlank()) {
            raw.put("workdir", workdir);
        }
        raw.put("background", true);
        raw.put("timeoutSeconds", 0);
        return parse(raw);
    }

    static boolean requestedUnsandboxed(RunCommandArgs args) {
        return args != null && Boolean.TRUE.equals(args.getUnsandboxed());
    }

    static boolean requestedUnsandboxed(Map<String, Object> args) {
        try {
            return requestedUnsandboxed(parse(args));
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    // 合并策略自动识别的出沙箱原因与模型填写的 escalation_reason（先做单行截断与脱敏）
    static String resolveUnsandboxedReason(RunCommandArgs args, String autoDetectedReason) {
        String custom = args == null ? null : args.getEscalationReason();
        String cleanedCustom = custom == null || custom.isBlank() ? null
            : Texts.oneLine(RunCommandOutputFormatter.redact(custom.strip()), 200);
        if (autoDetectedReason != null) {
            return cleanedCustom == null ? autoDetectedReason : autoDetectedReason + "（" + cleanedCustom + "）";
        }
        if (requestedUnsandboxed(args)) {
            return cleanedCustom != null ? cleanedCustom : "模型申请临时脱离 OS 沙箱在宿主机执行该命令";
        }
        return null;
    }

    // 解析超时毫秒数：后台默认 0（不限），前台默认 120 秒，单次最高封顶 600 秒
    static long resolveTimeoutMs(Object value, boolean background) {
        long fallback = background ? 0 : DEFAULT_TIMEOUT_MS / 1000;
        long seconds = fallback;

        // 兼容 JSON 数字和数字字符串，解析失败回退默认值
        if (value instanceof Number number) {
            seconds = number.longValue();
        } else if (value != null) {
            try {
                seconds = Long.parseLong(value.toString().trim());
            } catch (NumberFormatException ignored) {
                seconds = fallback;
            }
        }
        if (seconds <= 0) {
            return background ? 0 : DEFAULT_TIMEOUT_MS;
        }
        return Math.min(seconds, MAX_TIMEOUT_MS / 1000) * 1000L;
    }

    /**
     * 渲染 run_command 的工具说明文案
     */
    static String buildDescription(boolean supportsBackground) {
        String backgroundHelp = supportsBackground
            ? "构建与测试保持 background=false（前台超 2 分钟或普通命令 60 秒静默会自动转后台并返回任务 ID）；仅常驻服务或 interactive=true 才传 background=true。"
                + RunCommandOutputFormatter.windowsFileCommandNote()
            : "本运行环境仅支持同步执行。";
        return PromptLibrary.standard().render("tools/run_command", Map.of(
            "inspection", RunCommandOutputFormatter.inspectionList(),
            "development", String.join("/", CommandPolicy.DEVELOPMENT.stream().sorted().toList()),
            "mutators", String.join("/", CommandPolicy.FILE_MUTATORS.stream().sorted().toList()),
            "gitReadonly", String.join("/", CommandPolicy.GIT_READONLY.stream().sorted().toList()),
            "gitWrite", String.join("/", CommandPolicy.GIT_WRITE.stream().sorted().toList()),
            "backgroundHelp", backgroundHelp)).strip();
    }

    /**
     * 构造 run_command 的 JSON Schema 参数定义
     */
    static Map<String, Object> buildSchema(boolean supportsBackground) {
        // 基础同步参数所有运行环境都暴露
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("command", ToolSchemas.string("完整命令，如 \"mvn -q test\""));
        properties.put("workdir", ToolSchemas.string("可选，工作区内相对目录或项目附加目录，默认根目录"));
        properties.put("timeoutSeconds",
            Map.of("type", "integer", "minimum", 0, "maximum", 600, "description", "超时秒数：前台默认 120、后台默认 0，上限 600"));
        properties.put("unsandboxed",
            Map.of("type", "boolean", "default", false, "description", "可选：确需脱离 OS 沙箱（如全局安装）时设 true，经用户确认仅本次生效"));
        properties.put("escalation_reason", ToolSchemas.string("可选：unsandboxed=true 时的简明原因"));

        // 仅接入了托管任务管理器时才暴露 background / interactive / pty 三个后台交互字段
        if (!supportsBackground) return ToolSchemas.object(properties, List.of("command"));
        properties.put("background", Map.of("type", "boolean", "default", false, "description",
            "仅常驻服务或 interactive=true 时设 true；普通测试与构建保持 false（默认 false，超时自动转后台）"));
        properties.put("interactive", Map.of("type", "boolean", "default", false, "description",
            "保留 stdin 供 command_input 写入（须配 background=true 且单条命令）"));
        properties.put("pty", Map.of("type", "boolean", "default", false, "description",
            "可选：启用 PTY（须 background=true 且 interactive=true；Windows 回退管道）"));
        return ToolSchemas.object(properties, List.of("command"));
    }

    private static Boolean booleanValue(Map<String, Object> args, String key) {
        Object value = args.get(key);
        if (value == null) {
            return null;
        }
        Checks.isTrue(value instanceof Boolean, key + " 必须是布尔值");
        return (Boolean)value;
    }
}
