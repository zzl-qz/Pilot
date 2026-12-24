package com.pilot.server.cli;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.PrintStream;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

import com.pilot.core.approval.ApprovalBroker;
import com.pilot.core.permission.PermissionTier;
import com.pilot.kit.util.Checks;

/**
 * 交互式 CLI 终端审批代理：在终端向用户展示工具名、操作摘要与风险等级，
 * 支持单次放行（y）、本会话同类放行（a）与默认拒绝（N / 空行 / EOF）。
 */
public class InteractiveCliApprovalBroker implements ApprovalBroker {

    static final String APPROVAL_PROMPT = "允许执行？ [y]允许 / [a]本会话同类放行 / [N]拒绝 > "; // 终端审批输入提示语
    private static final String ANSI_YELLOW = "\u001B[33m"; // 普通风险审批标题样式
    private static final String ANSI_RED = "\u001B[31m"; // 高风险不可逆审批标题样式
    private static final String ANSI_DIM = "\u001B[2m"; // 弱化提示样式
    private static final String ANSI_RESET = "\u001B[0m"; // ANSI 样式重置码

    private final BufferedReader input; // 终端标准输入读取器（可为空表示非交互）
    private final PrintStream out; // 审批卡片输出流
    private final boolean ansiEnabled; // 是否输出 ANSI 颜色控制符
    private final Object promptLock = new Object(); // 串行化终端交互问答的锁
    private final Set<String> sessionAllowedKeys = ConcurrentHashMap.newKeySet(); // 本会话已同类放行的工具键集合
    private final Map<String, String> rejectionReasons = new ConcurrentHashMap<>(); // 按 callId 暂存的拒绝原因

    public InteractiveCliApprovalBroker(BufferedReader input, PrintStream out) {
        this(input, out, false);
    }

    public InteractiveCliApprovalBroker(BufferedReader input, PrintStream out, boolean ansiEnabled) {
        this.input = input;
        this.out = Checks.isNotNull(out, "out 不能为空");
        this.ansiEnabled = ansiEnabled;
    }

    /** 多个工具同时请求审批时，终端一次只能问一个。 */
    @Override
    public CompletableFuture<Boolean> register(String callId, String toolName, String argsSummary,
        Map<String, Object> args) {
        Map<String, Object> safeArgs = args == null ? Map.of() : args;
        String safeTool = toolName == null || toolName.isBlank() ? "unknown" : toolName.strip();
        String tierRaw = stringValue(safeArgs.get("safetyTier"));
        boolean irreversible = PermissionTier.OUT_OF_SANDBOX_IRREVERSIBLE.name().equalsIgnoreCase(tierRaw);
        String key = approvalKey(safeTool);

        // 不可撤销的操作每次都要问，不能复用本会话先前的放行记录。
        if (!irreversible && sessionAllowedKeys.contains(key)) {
            out.println(style(ANSI_DIM, "  ↳ [自动放行] 工具 " + safeTool + "（本会话已同类授权）"));
            out.flush();
            return CompletableFuture.completedFuture(true);
        }

        synchronized (promptLock) {
            // 等锁时用户可能刚给同名工具选了“一直允许”，拿到锁后再看一次。
            if (!irreversible && sessionAllowedKeys.contains(key)) {
                out.println(style(ANSI_DIM, "  ↳ [自动放行] 工具 " + safeTool + "（本会话已同类授权）"));
                out.flush();
                return CompletableFuture.completedFuture(true);
            }
            printApprovalCard(safeTool, resolveSummary(argsSummary, safeArgs), tierRaw,
                stringValue(safeArgs.get("reversibilityNote")), irreversible);
            return CompletableFuture.completedFuture(readDecision(callId, key, irreversible));
        }
    }

    /** 拒绝原因按这次调用取走，同一个工具下次执行不能沿用上次的原因。 */
    @Override
    public String takeRejectionReason(String callId) {
        if (callId == null || callId.isBlank()) {
            return "";
        }
        String reason = rejectionReasons.remove(callId);
        return reason == null ? "" : reason;
    }

    public void clearSessionApprovals() {
        sessionAllowedKeys.clear();
        rejectionReasons.clear();
    }

    private void printApprovalCard(String toolName, String summary, String tierRaw, String note, boolean irreversible) {
        String headerColor = irreversible ? ANSI_RED : ANSI_YELLOW;
        out.println();
        out.println(style(headerColor, "[审批请求] 工具：" + toolName));
        out.println("  操作：" + summary);
        out.println("  风险：" + formatTier(tierRaw, note));
        out.print(APPROVAL_PROMPT);
        out.flush();
    }

    /** 只有明确回答同意才执行，没输入、读失败和直接回车都拒绝。 */
    private boolean readDecision(String callId, String key, boolean irreversible) {
        if (input == null) {
            recordRejection(callId, "非交互输入，已自动拒绝");
            out.println("（非交互输入，自动拒绝）");
            out.flush();
            return false;
        }
        String line;
        try {
            line = input.readLine();
        } catch (IOException e) {
            recordRejection(callId, "读取终端审批输入失败：" + e.getMessage());
            out.println("（读取输入失败，自动拒绝）");
            out.flush();
            return false;
        }
        // 输入流关闭不会抛异常，读到空引用也要结束审批。
        if (line == null) {
            recordRejection(callId, "输入已结束（EOF），自动拒绝");
            out.println("（输入已结束，自动拒绝）");
            out.flush();
            return false;
        }
        String choice = line.strip().toLowerCase(Locale.ROOT);
        if ("y".equals(choice) || "yes".equals(choice)) {
            return true;
        }
        if ("a".equals(choice) || "always".equals(choice)) {
            // 不可逆操作即使输入 always 也只允许本次。
            if (!irreversible) {
                sessionAllowedKeys.add(key);
            } else {
                out.println(style(ANSI_DIM, "  提示：高风险不可逆操作仅本次放行，不记住同类免批。"));
                out.flush();
            }
            return true;
        }
        recordRejection(callId, "用户在终端拒绝执行");
        return false;
    }

    private void recordRejection(String callId, String reason) {
        if (callId != null && !callId.isBlank()) {
            rejectionReasons.put(callId, reason);
        }
    }

    private static String approvalKey(String toolName) {
        return toolName.toLowerCase(Locale.ROOT);
    }

    /** 有摘要先展示摘要，否则尽量让用户看到要执行的命令或要改的文件。 */
    private static String resolveSummary(String argsSummary, Map<String, Object> args) {
        if (argsSummary != null && !argsSummary.isBlank()) {
            return argsSummary.strip();
        }
        String command = stringValue(args.get("command"));
        if (!command.isBlank()) {
            return command;
        }
        String path = stringValue(args.get("path"));
        if (!path.isBlank()) {
            return path;
        }
        return "（无参数摘要）";
    }

    /** 风险等级只能说明大类，有具体撤销说明时一起显示给用户。 */
    private static String formatTier(String tierRaw, String note) {
        String label = switch (tierRaw.toUpperCase(Locale.ROOT)) {
            case "OUT_OF_SANDBOX_IRREVERSIBLE" -> "高风险·不可逆 (" + tierRaw + ")";
            case "OUT_OF_SANDBOX_REVERSIBLE" -> "超出沙箱·可逆 (" + tierRaw + ")";
            case "IN_SANDBOX" -> "沙箱内·可逆 (" + tierRaw + ")";
            default -> tierRaw.isBlank() ? "标准审批" : tierRaw;
        };
        if (note != null && !note.isBlank()) {
            return label + " — " + note.strip();
        }
        return label;
    }

    private static String stringValue(Object value) {
        return value == null ? "" : String.valueOf(value).strip();
    }

    private String style(String ansiCode, String text) {
        return ansiEnabled ? ansiCode + text + ANSI_RESET : text;
    }
}
