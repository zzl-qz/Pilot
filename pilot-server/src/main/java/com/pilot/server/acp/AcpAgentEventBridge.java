package com.pilot.server.acp;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

import com.pilot.core.approval.ApprovalBroker;
import com.pilot.core.block.AssistantBlockKind;
import com.pilot.core.event.AssistantBlockEvent;
import com.pilot.core.event.AssistantBlockPreview;
import com.pilot.core.event.SessionEvent;
import com.pilot.core.event.ToolCompleted;
import com.pilot.core.event.ToolStarted;
import com.pilot.core.permission.PermissionTier;
import com.pilot.core.tool.ToolResults;
import com.pilot.server.acp.AcpSessionBridge.PermissionDecision;
import com.pilot.server.acp.AcpSessionBridge.PermissionOption;
import com.pilot.server.acp.AcpSessionBridge.PermissionRequest;
import com.pilot.server.acp.AcpSessionBridge.PromptContext;
import com.pilot.server.acp.AcpSessionBridge.UpdateEmitter;

/**
 * AgentLoop 运行事件与双向权限确认到 ACP 协议消息的桥接器。
 * 负责将文本增量块、工具起止事件转为 ACP session/update 通知，并将工具审批转为 session/request_permission 回调。
 */
class AcpAgentEventBridge {

    private static final Set<String> READ_TOOLS = Set.of("read_file", "list_dir", "glob_files", "search_text",
        "read_symbol", "code_symbol", "impact_radius", "code_diagnostics", "git_status", "git_diff", "git_log",
        "read_attachment", "read_memory", "read_tool_output"); // 只读检查类工具集合
    private static final Set<String> EDIT_TOOLS = Set.of("edit_file", "create_file", "delete_file", "move_file",
        "apply_patch", "anchored_edit", "office", "remember"); // 文件修改类工具集合
    private static final Set<String> EXECUTE_TOOLS = Set.of("run_command", "git_commit", "git_branch", "git_stash",
        "prepare_runtime", "command_input", "hook_command"); // 命令执行类工具集合
    private static final Set<String> FETCH_TOOLS = Set.of("web_search", "web_fetch"); // 网络抓取类工具集合

    private final UpdateEmitter updates; // ACP 会话流式通知发射器
    private final Set<String> streamedBlocks = ConcurrentHashMap.newKeySet(); // 已流式输出过的正文块标识集合
    private final AtomicBoolean textEmitted = new AtomicBoolean(); // 本轮是否已向客户端发送过正文文本

    AcpAgentEventBridge(UpdateEmitter updates) {
        this.updates = updates;
    }

    void onEvent(SessionEvent event) {
        if (updates == null || event == null) {
            return;
        }
        if (event instanceof AssistantBlockPreview preview) {
            onPreview(preview);
        } else if (event instanceof AssistantBlockEvent block) {
            onSettledBlock(block);
        } else if (event instanceof ToolStarted started) {
            String summary = started.summary() == null ? "" : started.summary().strip();
            String title = summary.isEmpty() ? started.name() : started.name() + ": " + summary;
            Map<String, Object> rawInput = summary.isEmpty() ? Map.of() : Map.of("summary", summary);
            updates.toolCall(started.callId(), title, toolKind(started.name()), "in_progress", rawInput);
        } else if (event instanceof ToolCompleted completed) {
            String summary = completed.resultSummary() == null ? "" : completed.resultSummary();
            String status = (ToolResults.isError(summary) || ToolResults.isDenied(summary)) ? "failed" : "completed";
            updates.toolCallUpdate(completed.callId(), status, summary);
        }
    }

    boolean emittedText() {
        return textEmitted.get();
    }

    void markTextEmitted() {
        textEmitted.set(true);
    }

    static ApprovalBroker createApprovalBroker(PromptContext context, Set<String> sessionAllowed,
        AtomicBoolean permissionCancelled) {
        Map<String, String> rejectionReasons = new ConcurrentHashMap<>();
        return new ApprovalBroker() {
            @Override
            public CompletableFuture<Boolean> register(String callId, String toolName, String argsSummary,
                Map<String, Object> args) {
                if ((context.cancelled() != null && context.cancelled().getAsBoolean()) || permissionCancelled.get()) {
                    return CompletableFuture.completedFuture(false);
                }
                Map<String, Object> safeArgs = args == null ? Map.of() : args;
                String safeTool = toolName == null || toolName.isBlank() ? "unknown" : toolName.strip();
                boolean irreversible = PermissionTier.OUT_OF_SANDBOX_IRREVERSIBLE.name()
                    .equalsIgnoreCase(String.valueOf(safeArgs.getOrDefault("safetyTier", "")));
                if (!irreversible && sessionAllowed.contains(safeTool)) {
                    return CompletableFuture.completedFuture(true);
                }
                if (context.permissions() == null) {
                    rejectionReasons.put(callId, "ACP 客户端未提供权限确认通道");
                    return CompletableFuture.completedFuture(false);
                }
                String title =
                    (argsSummary == null || argsSummary.isBlank()) ? safeTool : safeTool + ": " + argsSummary;
                PermissionRequest request =
                    new PermissionRequest(callId, title, toolKind(safeTool), buildPermissionOptions(irreversible));
                return CompletableFuture.supplyAsync(() -> {
                    PermissionDecision decision = context.permissions().request(request);
                    return applyDecision(callId, safeTool, irreversible, decision, sessionAllowed, rejectionReasons,
                        permissionCancelled);
                }, task -> Thread.ofVirtual().name("pilot-acp-perm-" + callId).start(task));
            }

            @Override
            public String takeRejectionReason(String callId) {
                if (callId == null || callId.isBlank()) {
                    return "";
                }
                String reason = rejectionReasons.remove(callId);
                return reason == null ? "" : reason;
            }
        };
    }

    static String toolKind(String toolName) {
        String name = toolName == null ? "" : toolName.strip().toLowerCase(Locale.ROOT);
        if (READ_TOOLS.contains(name)) {
            return "read";
        }
        if (EDIT_TOOLS.contains(name)) {
            return "edit";
        }
        if (EXECUTE_TOOLS.contains(name)) {
            return "execute";
        }
        if (FETCH_TOOLS.contains(name)) {
            return "fetch";
        }
        return "other";
    }

    private void onPreview(AssistantBlockPreview preview) {
        if (preview.kind() != AssistantBlockKind.TEXT || preview.isReset() || preview.delta() == null
            || preview.delta().isEmpty()) {
            return;
        }
        updates.messageChunk(preview.delta());
        streamedBlocks.add(preview.blockId());
        textEmitted.set(true);
    }

    private void onSettledBlock(AssistantBlockEvent block) {
        if (!block.settled() || block.isAborted() || block.kind() != AssistantBlockKind.TEXT) {
            return;
        }
        if (!streamedBlocks.contains(block.blockId()) && block.text() != null && !block.text().isEmpty()) {
            updates.messageChunk(block.text());
            textEmitted.set(true);
        }
    }

    private static List<PermissionOption> buildPermissionOptions(boolean irreversible) {
        PermissionOption allowOnce = new PermissionOption("allow_once", "Allow once", "allow_once");
        PermissionOption rejectOnce = new PermissionOption("reject_once", "Reject", "reject_once");
        if (irreversible) {
            return List.of(allowOnce, rejectOnce);
        }
        PermissionOption allowAlways =
            new PermissionOption("allow_always", "Always allow for session", "allow_always");
        return List.of(allowOnce, allowAlways, rejectOnce);
    }

    private static boolean applyDecision(String callId, String toolName, boolean irreversible,
        PermissionDecision decision, Set<String> sessionAllowed, Map<String, String> rejectionReasons,
        AtomicBoolean permissionCancelled) {
        if (decision == null || decision.cancelled()) {
            permissionCancelled.set(true);
            rejectionReasons.put(callId, "客户端已取消权限确认");
            return false;
        }
        if (decision.approved()) {
            String optionId = decision.optionId() == null ? "" : decision.optionId().strip().toLowerCase(Locale.ROOT);
            if (!irreversible && ("allow_always".equals(optionId) || optionId.contains("always"))) {
                sessionAllowed.add(toolName);
            }
            return true;
        }
        rejectionReasons.put(callId, "客户端拒绝执行 " + toolName);
        return false;
    }
}
