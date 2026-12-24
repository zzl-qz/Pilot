package com.pilot.server.cli;

import java.io.IOException;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Pattern;

import com.pilot.server.cli.CliSessionStore.CliSessionRecord;
import com.pilot.server.cli.CliSessionStore.Compaction;
import com.pilot.server.tool.CoreWorkspaceTools;

/**
 * 交互式 CLI 斜杠命令分发与处理工具：支持会话切换、轮次回退、权限与推理强度调节、上下文压缩与新建会话。
 */
final class CliReplCommands {

    private static final int COMPACT_KEEP_RECENT_TURNS = 2; // 上下文压缩保留的最近完整轮数
    private static final Pattern WHITESPACE = Pattern.compile("\\s+"); // 命令与参数切分空白正则

    private CliReplCommands() {
    }

    /** 处理单条斜杠命令，返回 {@code false} 表示退出 REPL 主循环。 */
    static boolean handle(CliReplSession state, String input) {
        String[] parts = WHITESPACE.split(input, 2);
        String cmd = parts[0].toLowerCase(Locale.ROOT);
        String arg = parts.length > 1 ? parts[1].strip() : "";
        if ("/exit".equals(cmd) || "/quit".equals(cmd)) {
            return false;
        }
        switch (cmd) {
            case "/help" -> CliReplTerminal.printSlashHelp(state.getIo().getOut());
            case "/sessions" -> CliReplTerminal.printSessionList(state.getStore(), state.getOptions().getWorkspace(),
                state.getSession().sessionId(), state.getIo().getOut(), state.getIo().getErr());
            case "/resume" -> handleResume(state, arg);
            case "/rewind" -> handleRewind(state, arg);
            case "/diff" -> CliReplTerminal.printGitDiff(state.getOptions().getWorkspace(), state.getIo().getOut());
            case "/mode" -> handleMode(state, arg);
            case "/effort" -> handleEffort(state, arg);
            case "/compact" -> handleCompact(state);
            case "/clear" -> handleClear(state);
            default -> state.getIo().getOut().println("未知命令：" + cmd + "，输入 /help 查看所有可用命令。");
        }
        return true;
    }

    private static void handleResume(CliReplSession state, String arg) {
        String target = arg.isBlank() ? "latest" : arg;
        try {
            Optional<CliSessionRecord> loaded = CliReplSession.loadTargetSession(state.getStore(), target);
            if (loaded.isEmpty()) {
                state.getIo().getOut().println("未找到会话：" + target);
                return;
            }
            state.saveSilently();
            CliSessionRecord next = loaded.get();
            state.setSession(next);
            state.reloadHistoryFromSession();
            if (!next.permissionMode().isBlank()) {
                state.setPermissionMode(
                    CliReplSession.safeParsePermissionMode(next.permissionMode(), state.getPermissionMode()));
            }
            if (!next.reasoningEffort().isBlank()) {
                state.setReasoningEffort(next.reasoningEffort());
            }
            state.getBroker().clearSessionApprovals();
            state.getIo().getOut().println(state.getIo().style(CliReplTerminal.ANSI_GREEN,
                "已切换并恢复会话：" + next.sessionId() + "（历史 " + next.turns().size() + " 轮）"));
        } catch (IllegalArgumentException | IOException e) {
            state.getIo().getErr().println("恢复会话失败：" + e.getMessage());
        }
    }

    private static void handleRewind(CliReplSession state, String arg) {
        int turns = parseRewindTurns(arg);
        if (turns < 1) {
            state.getIo().getOut().println("用法：/rewind [轮数]，例如 /rewind 1");
            return;
        }
        int before = state.getSession().turns().size();
        if (before == 0) {
            state.getIo().getOut().println("当前会话暂无可回退的轮次。");
            return;
        }
        try {
            state.setSession(state.getStore().rewind(state.getSession(), turns));
            state.reloadHistoryFromSession();
            int dropped = before - state.getSession().turns().size();
            state.getIo().getOut().println(state.getIo().style(CliReplTerminal.ANSI_YELLOW,
                "已回退 " + dropped + " 轮对话，当前保留 " + state.getSession().turns().size() + " 轮。"));
        } catch (IOException e) {
            state.getIo().getErr().println("回退会话失败：" + e.getMessage());
        }
    }

    private static int parseRewindTurns(String arg) {
        if (arg.isBlank()) return 1;
        try {
            int turns = Integer.parseInt(arg);
            return turns >= 1 ? turns : -1;
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static void handleMode(CliReplSession state, String arg) {
        if (arg.isBlank()) {
            state.getIo().getOut().println("当前权限模式：" + CliReplTerminal.modeLabel(state.getPermissionMode())
                + "（可选：read_only | ask | auto_edit | full_auto）");
            return;
        }
        try {
            state.setPermissionMode(CliOptionParser.parsePermissionMode(arg));
            state.setSession(state.getStore()
                .save(state.getSession().withSettings(state.getPermissionMode(), state.getReasoningEffort())));
            state.getIo().getOut().println(state.getIo().style(CliReplTerminal.ANSI_GREEN,
                "已切换权限模式为：" + CliReplTerminal.modeLabel(state.getPermissionMode())));
        } catch (IllegalArgumentException | IOException e) {
            state.getIo().getOut().println("切换模式失败：" + e.getMessage());
        }
    }

    private static void handleEffort(CliReplSession state, String arg) {
        if (arg.isBlank()) {
            String shown = state.getReasoningEffort().isBlank() ? "默认" : state.getReasoningEffort();
            state.getIo().getOut().println("当前推理强度：" + shown + "（可选：off | low | medium | high | max）");
            return;
        }
        String normalized = arg.toLowerCase(Locale.ROOT);
        if (!CliReplSession.isValidEffort(normalized)) {
            state.getIo().getOut().println("无效的推理强度：" + arg + "（可选：off | low | medium | high | max）");
            return;
        }
        state.setReasoningEffort(normalized);
        try {
            state.setSession(state.getStore()
                .save(state.getSession().withSettings(state.getPermissionMode(), state.getReasoningEffort())));
            state.getIo().getOut().println(state.getIo().style(CliReplTerminal.ANSI_GREEN, "已切换推理强度为：" + normalized));
        } catch (IOException e) {
            state.getIo().getErr().println("保存推理强度失败：" + e.getMessage());
        }
    }

    private static void handleCompact(CliReplSession state) {
        Compaction result = CliSessionStore.compactConversation(state.getHistory(), COMPACT_KEEP_RECENT_TURNS);
        if (!result.compacted()) {
            state.getIo().getOut().println("当前上下文较精简，无需压缩（共 " + result.beforeCount() + " 条消息）。");
            return;
        }
        state.replaceHistory(result.messages());
        state.getIo().getOut().println(state.getIo().style(CliReplTerminal.ANSI_GREEN, "已压缩上下文："
            + result.beforeCount() + " -> " + result.afterCount() + " 条消息（约 " + result.beforeChars() + " -> "
            + result.afterChars() + " 字符）。"));
    }

    private static void handleClear(CliReplSession state) {
        state.saveSilently();
        try {
            state.setSession(state.getStore().create(state.getOptions().getWorkspace(), state.getOptions().getModel(),
                state.getPermissionMode(), state.getReasoningEffort()));
            state.getHistory().clear();
            state.getBroker().clearSessionApprovals();
            state.setTools(CoreWorkspaceTools.headless(state.getOptions().getWorkspace()));
            state.getIo().getOut().println(
                state.getIo().style(CliReplTerminal.ANSI_GREEN, "已开启全新会话：" + state.getSession().sessionId()));
        } catch (IOException e) {
            state.getIo().getErr().println("创建新会话失败：" + e.getMessage());
        }
    }
}
