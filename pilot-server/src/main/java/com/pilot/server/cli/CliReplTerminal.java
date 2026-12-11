package com.pilot.server.cli;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeoutException;

import com.pilot.core.block.AssistantBlockKind;
import com.pilot.core.event.AssistantBlockEvent;
import com.pilot.core.event.AssistantBlockPreview;
import com.pilot.core.event.SessionEvent;
import com.pilot.core.event.ToolCompleted;
import com.pilot.core.event.ToolStarted;
import com.pilot.core.exec.ProcessSupport;
import com.pilot.core.permission.PermissionMode;
import com.pilot.core.util.HostOs;
import com.pilot.server.cli.CliSessionStore.CliSessionRecord;

/**
 * 交互式 CLI 终端渲染与展示工具：跨平台 ANSI 检测、实时流式块输出、工具进度、会话列表与 git diff 展示。
 */
final class CliReplTerminal {
    static final String ANSI_CYAN = "\u001B[36m";
    static final String ANSI_DIM = "\u001B[2m";
    static final String ANSI_GREEN = "\u001B[32m";
    static final String ANSI_YELLOW = "\u001B[33m";
    static final String ANSI_RESET = "\u001B[0m";

    private static final int GIT_CAPTURE_MAX_BYTES = 64 * 1024;
    private static final Duration GIT_COMMAND_TIMEOUT = Duration.ofSeconds(10);

    private CliReplTerminal() {
    }

    record TerminalIo(BufferedReader reader, PrintStream out, PrintStream err, boolean ansi) {
        String style(String ansiCode, String text) {
            return ansi ? ansiCode + text + ANSI_RESET : text;
        }
    }

    /** 跨平台 ANSI 能力检测：遵循 NO_COLOR、TERM=dumb 与 Windows 非 ANSI 终端回落。 */
    static boolean supportsAnsi(Map<String, String> env, String osName) {
        Map<String, String> safeEnv = env == null ? Map.of() : env;
        String noColor = safeEnv.get("NO_COLOR");
        if (noColor != null && !noColor.isEmpty()) {
            return false;
        }
        String term = safeEnv.getOrDefault("TERM", "").strip();
        if ("dumb".equalsIgnoreCase(term)) {
            return false;
        }
        if (HostOs.isWindows(osName)) {
            String lowerTerm = term.toLowerCase(Locale.ROOT);
            return isNonBlank(safeEnv.get("WT_SESSION")) || isNonBlank(safeEnv.get("ANSICON"))
                || "ON".equalsIgnoreCase(safeEnv.getOrDefault("ConEmuANSI", ""))
                || isNonBlank(safeEnv.get("TERM_PROGRAM")) || lowerTerm.contains("xterm") || lowerTerm.contains("ansi");
        }
        return isNonBlank(term);
    }

    static String modeLabel(PermissionMode mode) {
        return mode == PermissionMode.AUTO ? "full_auto" : mode.name().toLowerCase(Locale.ROOT);
    }

    static void printBanner(TerminalIo io, Path workspace, CliSessionRecord session, PermissionMode mode, int maxSteps,
        boolean resumed) {
        String action = resumed ? "已恢复交互会话" : "已启动交互会话";
        io.out().println(io.style(ANSI_CYAN, "Pilot CLI REPL — " + action + "：" + session.sessionId()));
        io.out().println(io.style(ANSI_DIM, "工作区：" + workspace + " | 权限：" + modeLabel(mode) + " | 单轮步数上限：" + maxSteps
            + (resumed ? " | 已恢复 " + session.turns().size() + " 轮" : "")));
        io.out().println(io.style(ANSI_DIM, "输入 /help 查看命令，输入 /exit 或 Ctrl+D 退出并保存。"));
    }

    static void printSlashHelp(PrintStream out) {
        out.println("可用斜杠命令：");
        out.println("  /help                                      显示帮助信息");
        out.println("  /sessions                                  列出当前工作区已保存的会话");
        out.println("  /resume <id|latest>                        切换并恢复历史会话");
        out.println("  /rewind [n]                                回退最近 n 轮对话历史（默认 1）");
        out.println("  /diff                                      查看工作区 git status 与 diff 摘要");
        out.println("  /mode <read_only|ask|auto_edit|full_auto>  实时切换权限档位");
        out.println("  /effort <off|low|medium|high|max>          实时切换模型推理强度");
        out.println("  /compact                                   压缩内存中的早期历史以释放上下文窗口");
        out.println("  /clear                                     开启全新会话");
        out.println("  /exit, /quit                               保存并退出（输出 --resume 恢复命令）");
    }

    static int printSessionList(CliSessionStore store, Path workspace, String activeId, PrintStream out,
        PrintStream err) {
        try {
            List<CliSessionRecord> sessions = store.listSessions();
            if (sessions.isEmpty()) {
                out.println("暂无已保存的 CLI 会话（工作区：" + workspace + "）。");
                return HeadlessCli.EXIT_OK;
            }
            out.println("已保存的 CLI 会话（共 " + sessions.size() + " 个）：");
            for (CliSessionRecord record : sessions) {
                String marker = record.sessionId().equals(activeId) ? "* " : "  ";
                String title = record.title().isBlank() ? "（无标题）" : record.title();
                out.println(marker + record.sessionId() + " | " + record.turns().size() + " 轮 | "
                    + record.permissionMode() + " | " + record.updatedAt() + " | " + title);
            }
            return HeadlessCli.EXIT_OK;
        } catch (IOException e) {
            err.println("读取会话列表失败：" + e.getMessage());
            return HeadlessCli.EXIT_ERROR;
        }
    }

    static void printGitDiff(Path workspace, PrintStream out) {
        try {
            ProcessSupport.CapturedOutput status =
                ProcessSupport.captureUtf8(new ProcessBuilder("git", "status", "-s").directory(workspace.toFile()),
                    GIT_COMMAND_TIMEOUT, GIT_CAPTURE_MAX_BYTES);
            if (status.exitCode() != 0) {
                out.println("无法获取 Git 变更：" + status.output().strip());
                return;
            }
            ProcessSupport.CapturedOutput diffStat =
                ProcessSupport.captureUtf8(new ProcessBuilder("git", "diff", "--stat").directory(workspace.toFile()),
                    GIT_COMMAND_TIMEOUT, GIT_CAPTURE_MAX_BYTES);
            String statusText = status.output().strip();
            String diffText = diffStat.output().strip();
            if (statusText.isEmpty() && diffText.isEmpty()) {
                out.println("工作区干净，暂无未提交改动。");
                return;
            }
            if (!statusText.isEmpty()) {
                out.println("[git status -s]\n" + statusText);
            }
            if (!diffText.isEmpty()) {
                out.println("[git diff --stat]\n" + diffText);
            }
        } catch (IOException | TimeoutException e) {
            out.println("执行 git diff 失败：" + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            out.println("git diff 已中断。");
        }
    }

    private static boolean isNonBlank(String value) {
        return value != null && !value.isBlank();
    }

    /** 单轮事件流式渲染器：增量输出助手文本块，并避免定稿事件重复打印。 */
    static final class TurnRenderer {
        private final TerminalIo io;
        private final Set<String> streamedBlocks = new HashSet<>();
        private boolean atLineStart = true;
        private boolean emittedText;

        TurnRenderer(TerminalIo io) {
            this.io = io;
        }

        void onEvent(SessionEvent event) {
            if (event instanceof AssistantBlockPreview preview) {
                onPreview(preview);
            } else if (event instanceof AssistantBlockEvent block) {
                onSettledBlock(block);
            } else if (event instanceof ToolStarted started) {
                onToolStarted(started);
            } else if (event instanceof ToolCompleted completed) {
                onToolCompleted(completed);
            }
        }

        void finishLine() {
            if (!atLineStart) {
                io.out().println();
                io.out().flush();
                atLineStart = true;
            }
        }

        void finishWithFallback(String finalText) {
            if (!emittedText && finalText != null && !finalText.isBlank()) {
                ensureLineStart();
                io.out().println(finalText);
                io.out().flush();
                atLineStart = true;
                return;
            }
            finishLine();
        }

        private void onPreview(AssistantBlockPreview preview) {
            if (preview.kind() != AssistantBlockKind.TEXT || preview.isReset() || preview.delta() == null
                || preview.delta().isEmpty()) {
                return;
            }
            io.out().print(preview.delta());
            io.out().flush();
            streamedBlocks.add(preview.blockId());
            atLineStart = preview.delta().endsWith("\n");
            emittedText = true;
        }

        private void onSettledBlock(AssistantBlockEvent block) {
            if (!block.settled() || block.isAborted() || block.kind() != AssistantBlockKind.TEXT) {
                return;
            }
            if (!streamedBlocks.contains(block.blockId()) && block.text() != null && !block.text().isEmpty()) {
                ensureLineStart();
                io.out().println(block.text());
                io.out().flush();
                atLineStart = true;
                emittedText = true;
            } else {
                finishLine();
            }
        }

        private void onToolStarted(ToolStarted started) {
            ensureLineStart();
            String suffix = started.summary() == null || started.summary().isBlank() ? "" : " " + started.summary();
            io.out().println(io.style(ANSI_DIM, "  [工具] " + started.name() + suffix));
            io.out().flush();
        }

        private void onToolCompleted(ToolCompleted completed) {
            ensureLineStart();
            String summary = completed.resultSummary() == null ? "完成" : completed.resultSummary().strip();
            io.out().println(io.style(ANSI_DIM, "  [完成] " + summary + " (" + completed.latencyMs() + "ms)"));
            io.out().flush();
        }

        private void ensureLineStart() {
            if (!atLineStart) {
                io.out().println();
                atLineStart = true;
            }
        }
    }
}
