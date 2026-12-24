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
import com.pilot.kit.util.Checks;
import com.pilot.server.cli.CliSessionStore.CliSessionRecord;

import lombok.Getter;

/**
 * 交互式 CLI 终端渲染与展示工具：跨平台 ANSI 检测、实时流式块输出、工具进度、会话列表与 git diff 展示。
 */
final class CliReplTerminal {

    static final String ANSI_CYAN = "\u001B[36m"; // 青色提示与标题样式
    static final String ANSI_DIM = "\u001B[2m"; // 弱化辅助信息样式
    static final String ANSI_GREEN = "\u001B[32m"; // 成功状态提示样式
    static final String ANSI_YELLOW = "\u001B[33m"; // 警告或回退提示样式
    static final String ANSI_RESET = "\u001B[0m"; // ANSI 样式重置码

    private static final int GIT_CAPTURE_MAX_BYTES = 64 * 1024; // git 命令输出捕获字节上限
    private static final Duration GIT_COMMAND_TIMEOUT = Duration.ofSeconds(10); // git 命令执行超时

    private CliReplTerminal() {
    }

    /** 跨平台 ANSI 能力检测：遵循 NO_COLOR、TERM=dumb 与 Windows 非 ANSI 终端回落。 */
    static boolean supportsAnsi(Map<String, String> env, String osName) {
        Map<String, String> safeEnv = env == null ? Map.of() : env;
        String noColor = safeEnv.get("NO_COLOR");
        if (noColor != null && !noColor.isEmpty()) return false;
        String term = safeEnv.getOrDefault("TERM", "").strip();
        if ("dumb".equalsIgnoreCase(term)) return false;
        if (!HostOs.isWindows(osName)) return isNonBlank(term);
        String lowerTerm = term.toLowerCase(Locale.ROOT);
        return isNonBlank(safeEnv.get("WT_SESSION")) || isNonBlank(safeEnv.get("ANSICON"))
            || "ON".equalsIgnoreCase(safeEnv.getOrDefault("ConEmuANSI", ""))
            || isNonBlank(safeEnv.get("TERM_PROGRAM")) || lowerTerm.contains("xterm") || lowerTerm.contains("ansi");
    }

    static String modeLabel(PermissionMode mode) {
        return mode == PermissionMode.AUTO ? "full_auto" : mode.name().toLowerCase(Locale.ROOT);
    }

    /** 恢复会话时同时打印已载入的轮数，方便核对打开的是哪次对话。 */
    static void printBanner(TerminalIo io, Path workspace, CliSessionRecord session, PermissionMode mode, int maxSteps,
        boolean resumed) {
        String action = resumed ? "已恢复交互会话" : "已启动交互会话";
        io.getOut().println(io.style(ANSI_CYAN, "Pilot CLI REPL — " + action + "：" + session.sessionId()));
        io.getOut().println(io.style(ANSI_DIM, "工作区：" + workspace + " | 权限：" + modeLabel(mode) + " | 单轮步数上限："
            + maxSteps + (resumed ? " | 已恢复 " + session.turns().size() + " 轮" : "")));
        io.getOut().println(io.style(ANSI_DIM, "输入 /help 查看命令，输入 /exit 或 Ctrl+D 退出并保存。"));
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

    /** 命令行和会话内共用这份列表，只有后者知道哪一项正在使用。 */
    static int printSessionList(CliSessionStore store, Path workspace, String activeId, PrintStream out,
        PrintStream err) {
        try {
            List<CliSessionRecord> sessions = store.listSessions();
            // 首次使用通常没有记录，空列表也算查询成功。
            if (sessions.isEmpty()) {
                out.println("暂无已保存的 CLI 会话（工作区：" + workspace + "）。");
                return HeadlessCli.EXIT_OK;
            }
            out.println("已保存的 CLI 会话（共 " + sessions.size() + " 个）：");
            for (CliSessionRecord record : sessions) {
                // 星号跟着当前会话走，不能假定最近修改的就是当前这一条。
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

    /** 在用户选中的工作区里查改动，终端启动目录可能在别处。 */
    static void printGitDiff(Path workspace, PrintStream out) {
        try {
            ProcessSupport.CapturedOutput status =
                ProcessSupport.captureUtf8(new ProcessBuilder("git", "status", "-s").directory(workspace.toFile()),
                    GIT_COMMAND_TIMEOUT, GIT_CAPTURE_MAX_BYTES);
            if (status.exitCode() != 0) {
                out.println("无法获取 Git 变更：" + status.output().strip());
                return;
            }
            // 状态里能看到未跟踪的文件，改动量还得单独问 Git。
            ProcessSupport.CapturedOutput diffStat =
                ProcessSupport.captureUtf8(new ProcessBuilder("git", "diff", "--stat").directory(workspace.toFile()),
                    GIT_COMMAND_TIMEOUT, GIT_CAPTURE_MAX_BYTES);
            String statusText = status.output().strip();
            String diffText = diffStat.output().strip();
            // 单看 diff 为空不能说明工作区干净。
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

    /** 终端输入输出流与 ANSI 着色能力封装。 */
    @Getter
    static class TerminalIo {

        private final BufferedReader reader; // 终端标准输入读取器
        private final PrintStream out; // 标准输出流
        private final PrintStream err; // 标准错误输出流
        private final boolean ansi; // 当前终端是否启用 ANSI 样式

        TerminalIo(BufferedReader reader, PrintStream out, PrintStream err, boolean ansi) {
            this.reader = reader;
            this.out = Checks.isNotNull(out, "out 不能为空");
            this.err = Checks.isNotNull(err, "err 不能为空");
            this.ansi = ansi;
        }

        String style(String ansiCode, String text) {
            return ansi ? ansiCode + text + ANSI_RESET : text;
        }
    }

    /** 单轮事件流式渲染器：增量输出助手文本块，并避免定稿事件重复打印。 */
    static class TurnRenderer {

        private final TerminalIo io; // 终端输出句柄
        private final Set<String> streamedBlocks = new HashSet<>(); // 已通过流式增量输出的文本块 ID
        private boolean atLineStart = true; // 光标当前是否位于行首
        private boolean emittedText; // 本轮是否已向终端输出助手文本

        TurnRenderer(TerminalIo io) {
            this.io = Checks.isNotNull(io, "io 不能为空");
        }

        /** 把模型正文和工具进度写到同一个终端，正文可能分很多次到达。 */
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

        /** 只有当前行还有没换行的正文时才补换行。 */
        void finishLine() {
            if (!atLineStart) {
                io.getOut().println();
                io.getOut().flush();
                atLineStart = true;
            }
        }

        /** 没有逐段收到答案时才补打最终文本，避免同一条回复出现两遍。 */
        void finishWithFallback(String finalText) {
            if (!emittedText && finalText != null && !finalText.isBlank()) {
                ensureLineStart();
                io.getOut().println(finalText);
                io.getOut().flush();
                atLineStart = true;
                return;
            }
            finishLine();
        }

        /** 收到增量就显示，并记下这一块是否以换行结尾。 */
        private void onPreview(AssistantBlockPreview preview) {
            if (preview.kind() != AssistantBlockKind.TEXT || preview.isReset() || preview.delta() == null
                || preview.delta().isEmpty()) {
                return;
            }
            io.getOut().print(preview.delta());
            io.getOut().flush();
            streamedBlocks.add(preview.blockId());
            atLineStart = preview.delta().endsWith("\n");
            emittedText = true;
        }

        /** 收齐整段后，已经边收边打印过的块只需要收尾换行。 */
        private void onSettledBlock(AssistantBlockEvent block) {
            if (!block.settled() || block.isAborted() || block.kind() != AssistantBlockKind.TEXT) {
                return;
            }
            if (!streamedBlocks.contains(block.blockId()) && block.text() != null && !block.text().isEmpty()) {
                ensureLineStart();
                io.getOut().println(block.text());
                io.getOut().flush();
                atLineStart = true;
                emittedText = true;
            } else {
                finishLine();
            }
        }

        /** 工具提示要另起一行，不能接在模型刚输出的半句话后面。 */
        private void onToolStarted(ToolStarted started) {
            ensureLineStart();
            String suffix = started.summary() == null || started.summary().isBlank() ? "" : " " + started.summary();
            io.getOut().println(io.style(ANSI_DIM, "  [工具] " + started.name() + suffix));
            io.getOut().flush();
        }

        private void onToolCompleted(ToolCompleted completed) {
            ensureLineStart();
            String summary = completed.resultSummary() == null ? "完成" : completed.resultSummary().strip();
            io.getOut().println(io.style(ANSI_DIM, "  [完成] " + summary + " (" + completed.latencyMs() + "ms)"));
            io.getOut().flush();
        }

        private void ensureLineStart() {
            if (!atLineStart) {
                io.getOut().println();
                atLineStart = true;
            }
        }
    }
}
