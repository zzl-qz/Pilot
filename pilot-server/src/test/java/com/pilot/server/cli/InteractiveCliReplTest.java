package com.pilot.server.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.PrintStream;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.message.Message;
import com.pilot.core.message.ToolCall;
import com.pilot.core.model.ModelClient;
import com.pilot.core.model.ModelResponse;
import com.pilot.core.model.ToolDefinition;
import com.pilot.core.model.diagnostics.ModelRequestScope;
import com.pilot.core.permission.PermissionMode;
import com.pilot.server.cli.CliSessionStore.CliSessionRecord;

class InteractiveCliReplTest {
    private static final Pattern RESUME_LINE = Pattern.compile("恢复命令：pilot --resume ([A-Za-z0-9_-]+)");

    @TempDir
    Path workspace;

    @Test
    void matchesReplResumeListSessionsAndPreservesExecFlags() {
        assertTrue(HeadlessCli.matches(new String[] {"repl"}));
        assertTrue(HeadlessCli.matches(new String[] {"chat"}));
        assertTrue(HeadlessCli.matches(new String[] {"--repl"}));
        assertTrue(HeadlessCli.matches(new String[] {"--resume", "latest"}));
        assertTrue(HeadlessCli.matches(new String[] {"--resume=cli-20260101-120000-abcd1234"}));
        assertTrue(HeadlessCli.matches(new String[] {"--list-sessions", "--workspace=."}));
        assertTrue(HeadlessCli.matches(new String[] {"exec", "summarize"}));
        assertTrue(HeadlessCli.matches(new String[] {"-p", "hello"}));
        assertFalse(HeadlessCli.matches(new String[] {}));
        assertFalse(HeadlessCli.matches(new String[] {"--server.port=8080"}));
        assertFalse(InteractiveCliRepl.matches(new String[] {"exec", "hello"}));
        assertFalse(InteractiveCliRepl.matches(new String[] {"-p", "hello"}));
    }

    @Test
    void multiTurnReplPassesHistoryIntoTurnTwoAndPersistsSessionJson() throws Exception {
        Files.writeString(workspace.resolve("notes.txt"), "pilot-repl-data\n");
        List<List<Message>> capturedCalls = new ArrayList<>();
        AtomicInteger callCount = new AtomicInteger();
        ModelClient fakeClient = new ModelClient() {
            @Override
            public ModelResponse chat(List<Message> messages, List<ToolDefinition> tools) {
                return chat(messages, tools, ignored -> {
                });
            }

            @Override
            public ModelResponse chat(List<Message> messages, List<ToolDefinition> tools, Consumer<String> onDelta) {
                capturedCalls.add(List.copyOf(messages));
                int step = callCount.getAndIncrement();
                if (step == 0) {
                    return new ModelResponse("",
                        List.of(new ToolCall("tc-1", "read_file", Map.of("path", "notes.txt"))));
                }
                if (step == 1) {
                    onDelta.accept("第一轮");
                    onDelta.accept("回复完成");
                    return new ModelResponse("第一轮回复完成", List.of());
                }
                onDelta.accept("第二轮已承接上下文");
                return new ModelResponse("第二轮已承接上下文", List.of());
            }
        };

        String scriptedInput = "请读取 notes.txt\n继续总结刚才内容\n/exit\n";
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = HeadlessCli.run(new String[] {"repl", "--workspace=" + workspace, "--model=demo-model"},
            new ByteArrayInputStream(scriptedInput.getBytes(StandardCharsets.UTF_8)),
            new PrintStream(out, true, StandardCharsets.UTF_8), new PrintStream(err, true, StandardCharsets.UTF_8),
            Map.of(), opts -> {
                assertEquals(InteractiveCliRepl.DEFAULT_REPL_MAX_STEPS, opts.maxSteps());
                return fakeClient;
            });

        assertEquals(HeadlessCli.EXIT_OK, code, err.toString(StandardCharsets.UTF_8));
        String output = out.toString(StandardCharsets.UTF_8);
        assertTrue(output.contains("[工具] read_file"), output);
        assertTrue(output.contains("第一轮回复完成"), output);
        assertTrue(output.contains("第二轮已承接上下文"), output);

        String sessionId = extractSessionId(output);
        assertEquals(3, capturedCalls.size());
        List<Message> turn2Messages = capturedCalls.get(2);
        assertTrue(turn2Messages.stream().anyMatch(m -> "user".equals(m.role()) && m.content().contains("notes.txt")));
        assertTrue(
            turn2Messages.stream().anyMatch(m -> "assistant".equals(m.role()) && m.content().contains("第一轮回复完成")));

        CliSessionStore store = CliSessionStore.forWorkspace(workspace);
        Path persistedFile = store.sessionsDir().resolve(sessionId + ".json");
        assertTrue(Files.isRegularFile(persistedFile));
        CliSessionRecord saved = store.load(sessionId).orElseThrow();
        assertEquals(2, saved.turns().size());
        assertEquals("请读取 notes.txt", saved.turns().get(0).userPrompt());
        assertEquals("第一轮回复完成", saved.turns().get(0).assistantText());
        assertEquals("继续总结刚才内容", saved.turns().get(1).userPrompt());
    }

    @Test
    void resumeByIdAndLatestRestoresHistoryAndListSessionsPrintsSavedSessions() throws Exception {
        CliSessionStore store = CliSessionStore.forWorkspace(workspace);
        CliSessionRecord first = store.create(workspace, "m1", PermissionMode.AUTO_EDIT, "medium");
        first = store.appendTurn(first, "初始问题一", "初始回答一", List.of("a.java"));
        CliSessionRecord second = store.create(workspace, "m1", PermissionMode.ASK, "low");
        second = store.appendTurn(second, "最新问题二", "最新回答二", List.of());

        // --list-sessions 不需要 ModelClient
        ByteArrayOutputStream listOut = new ByteArrayOutputStream();
        ByteArrayOutputStream listErr = new ByteArrayOutputStream();
        int listCode = HeadlessCli.run(new String[] {"--list-sessions", "--workspace=" + workspace},
            InputStream.nullInputStream(), new PrintStream(listOut, true, StandardCharsets.UTF_8),
            new PrintStream(listErr, true, StandardCharsets.UTF_8), Map.of(), opts -> {
                throw new AssertionError("--list-sessions should not construct ModelClient");
            });
        assertEquals(HeadlessCli.EXIT_OK, listCode, listErr.toString(StandardCharsets.UTF_8));
        String listText = listOut.toString(StandardCharsets.UTF_8);
        assertTrue(listText.contains(first.sessionId()), listText);
        assertTrue(listText.contains(second.sessionId()), listText);

        // --resume <sessionId>
        List<Message> resumedByIdMessages = new ArrayList<>();
        ModelClient idClient = (messages, tools) -> {
            resumedByIdMessages.addAll(messages);
            return new ModelResponse("按 ID 恢复后的新回答", List.of());
        };
        ByteArrayOutputStream outById = new ByteArrayOutputStream();
        ByteArrayOutputStream errById = new ByteArrayOutputStream();
        int idCode = HeadlessCli.run(new String[] {"--resume", first.sessionId(), "--workspace=" + workspace},
            new ByteArrayInputStream("继续追问\n/exit\n".getBytes(StandardCharsets.UTF_8)),
            new PrintStream(outById, true, StandardCharsets.UTF_8),
            new PrintStream(errById, true, StandardCharsets.UTF_8), Map.of(), opts -> idClient);
        assertEquals(HeadlessCli.EXIT_OK, idCode, errById.toString(StandardCharsets.UTF_8));
        assertTrue(resumedByIdMessages.stream().anyMatch(m -> "user".equals(m.role()) && "初始问题一".equals(m.content())));
        assertTrue(
            resumedByIdMessages.stream().anyMatch(m -> "assistant".equals(m.role()) && "初始回答一".equals(m.content())));
        assertEquals(2, store.load(first.sessionId()).orElseThrow().turns().size());

        // --resume latest 应加载刚刚更新的 first 会话
        List<Message> latestMessages = new ArrayList<>();
        ModelClient latestClient = (messages, tools) -> {
            latestMessages.addAll(messages);
            return new ModelResponse("latest 续聊完成", List.of());
        };
        ByteArrayOutputStream outLatest = new ByteArrayOutputStream();
        ByteArrayOutputStream errLatest = new ByteArrayOutputStream();
        int latestCode = HeadlessCli.run(new String[] {"--resume=latest", "--workspace=" + workspace},
            new ByteArrayInputStream("再来一轮\n".getBytes(StandardCharsets.UTF_8)),
            new PrintStream(outLatest, true, StandardCharsets.UTF_8),
            new PrintStream(errLatest, true, StandardCharsets.UTF_8), Map.of(), opts -> latestClient);
        assertEquals(HeadlessCli.EXIT_OK, latestCode, errLatest.toString(StandardCharsets.UTF_8));
        assertTrue(
            latestMessages.stream().anyMatch(m -> "assistant".equals(m.role()) && "按 ID 恢复后的新回答".equals(m.content())));
        assertTrue(outLatest.toString(StandardCharsets.UTF_8).contains("恢复命令：pilot --resume " + first.sessionId()));
    }

    @Test
    void rewindDropsLastTurnAndPersistsUpdatedHistory() throws Exception {
        List<List<Message>> calls = new ArrayList<>();
        ModelClient client = (messages, tools) -> {
            calls.add(List.copyOf(messages));
            return new ModelResponse("回答-" + calls.size(), List.of());
        };
        String script = "第一问\n第二问\n/rewind 1\n第三问\n/exit\n";
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = HeadlessCli.run(new String[] {"repl", "--workspace=" + workspace},
            new ByteArrayInputStream(script.getBytes(StandardCharsets.UTF_8)),
            new PrintStream(out, true, StandardCharsets.UTF_8), new PrintStream(err, true, StandardCharsets.UTF_8),
            Map.of(), opts -> client);

        assertEquals(HeadlessCli.EXIT_OK, code, err.toString(StandardCharsets.UTF_8));
        String output = out.toString(StandardCharsets.UTF_8);
        assertTrue(output.contains("已回退 1 轮对话，当前保留 1 轮"), output);

        // 第 3 次调用只应看到第一问/回答-1，不应再包含被回退的第二问/回答-2
        List<Message> thirdCall = calls.get(2);
        assertTrue(thirdCall.stream().anyMatch(m -> "user".equals(m.role()) && "第一问".equals(m.content())));
        assertFalse(thirdCall.stream().anyMatch(m -> m.content().contains("第二问")));
        assertFalse(thirdCall.stream().anyMatch(m -> m.content().contains("回答-2")));

        String sessionId = extractSessionId(output);
        CliSessionRecord saved = CliSessionStore.forWorkspace(workspace).load(sessionId).orElseThrow();
        assertEquals(2, saved.turns().size());
        assertEquals("第一问", saved.turns().get(0).userPrompt());
        assertEquals("第三问", saved.turns().get(1).userPrompt());
    }

    @Test
    void slashCommandsModeEffortHelpCompactClearDiffAndExitWorkCleanly() throws Exception {
        AtomicReference<String> observedEffort = new AtomicReference<>("");
        List<List<Message>> calls = new ArrayList<>();
        ModelClient client = (messages, tools) -> {
            calls.add(List.copyOf(messages));
            observedEffort.set(ModelRequestScope.current().reasoningEffort());
            return new ModelResponse("收到-" + calls.size(), List.of());
        };

        String script = String.join("\n", "/help", "/mode read_only", "/effort high", "第一轮测试", "第二轮测试", "第三轮测试",
            "/compact", "/sessions", "/diff", "/clear", "新会话首轮", "/exit") + "\n";

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = HeadlessCli.run(new String[] {"--repl", "--workspace=" + workspace},
            new ByteArrayInputStream(script.getBytes(StandardCharsets.UTF_8)),
            new PrintStream(out, true, StandardCharsets.UTF_8), new PrintStream(err, true, StandardCharsets.UTF_8),
            Map.of(), opts -> client);

        assertEquals(HeadlessCli.EXIT_OK, code, err.toString(StandardCharsets.UTF_8));
        String output = out.toString(StandardCharsets.UTF_8);
        assertTrue(output.contains("可用斜杠命令"), output);
        assertTrue(output.contains("已切换权限模式为：read_only"), output);
        assertTrue(output.contains("已切换推理强度为：high"), output);
        assertTrue(output.contains("已压缩上下文："), output);
        assertTrue(output.contains("已开启全新会话："), output);
        assertEquals("high", observedEffort.get());

        // /clear 后第 4 次模型调用不应携带旧会话历史
        List<Message> afterClear = calls.get(3);
        assertFalse(afterClear.stream().anyMatch(m -> m.content().contains("第一轮测试")));
        assertTrue(afterClear.stream().anyMatch(m -> "user".equals(m.role()) && "新会话首轮".equals(m.content())));

        List<CliSessionRecord> allSessions = CliSessionStore.forWorkspace(workspace).listSessions();
        assertEquals(2, allSessions.size());
        String finalId = extractSessionId(output);
        CliSessionRecord finalSession = CliSessionStore.forWorkspace(workspace).load(finalId).orElseThrow();
        assertEquals(PermissionMode.READ_ONLY.name(), finalSession.permissionMode());
        assertEquals("high", finalSession.reasoningEffort());
        assertEquals(1, finalSession.turns().size());
        assertNotEquals(allSessions.get(0).sessionId(), allSessions.get(1).sessionId());
    }

    @Test
    void interactiveApprovalBrokerHandlesYesAlwaysDenyBlankAndEof() {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        PrintStream ps = new PrintStream(out, true, StandardCharsets.UTF_8);
        BufferedReader reader = new BufferedReader(new StringReader("y\nn\n\na\n"));
        InteractiveCliApprovalBroker broker = new InteractiveCliApprovalBroker(reader, ps);

        // 1. y -> 单次放行
        assertTrue(broker.register("c1", "edit_file", "edit a.java", Map.of("safetyTier", "IN_SANDBOX")).join());
        // 2. n -> 拒绝
        assertFalse(broker.register("c2", "edit_file", "edit b.java", Map.of("safetyTier", "IN_SANDBOX")).join());
        assertFalse(broker.takeRejectionReason("c2").isBlank());
        // 3. 空行 -> 默认拒绝
        assertFalse(broker.register("c3", "edit_file", "edit c.java", Map.of("safetyTier", "IN_SANDBOX")).join());
        // 4. a -> 放行并记住本会话同类工具
        assertTrue(broker.register("c4", "run_command", "mvn test", Map.of("command", "mvn test")).join());
        // 5. 同工具再次请求无需再读 stdin，自动放行
        assertTrue(broker.register("c5", "run_command", "git status", Map.of("command", "git status")).join());
        // 6. 不同工具且 stdin 已到 EOF -> fail-closed 拒绝
        assertFalse(broker.register("c6", "delete_file", "rm old.txt", Map.of("path", "old.txt")).join());
        assertTrue(broker.takeRejectionReason("c6").contains("EOF"));

        String rendered = out.toString(StandardCharsets.UTF_8);
        assertTrue(rendered.contains(InteractiveCliApprovalBroker.APPROVAL_PROMPT), rendered);
        assertTrue(rendered.contains("[自动放行]"), rendered);
    }

    @Test
    void replApprovesWriteToolInteractivelyWhenUserEntersY() throws Exception {
        AtomicInteger step = new AtomicInteger();
        ModelClient writerClient = (messages, tools) -> {
            if (step.getAndIncrement() == 0) {
                return new ModelResponse("",
                    List.of(new ToolCall("w1", "create_file", Map.of("path", "hello.txt", "content", "hello-repl\n"))));
            }
            return new ModelResponse("已创建 hello.txt", List.of());
        };
        String script = "帮我创建 hello.txt\ny\n/exit\n";
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = HeadlessCli.run(new String[] {"repl", "--workspace=" + workspace, "--permission-mode=ask"},
            new ByteArrayInputStream(script.getBytes(StandardCharsets.UTF_8)),
            new PrintStream(out, true, StandardCharsets.UTF_8), new PrintStream(err, true, StandardCharsets.UTF_8),
            Map.of(), opts -> writerClient);

        assertEquals(HeadlessCli.EXIT_OK, code, err.toString(StandardCharsets.UTF_8));
        assertTrue(Files.isRegularFile(workspace.resolve("hello.txt")));
        assertEquals("hello-repl\n", Files.readString(workspace.resolve("hello.txt"), StandardCharsets.UTF_8));
        assertTrue(out.toString(StandardCharsets.UTF_8).contains(InteractiveCliApprovalBroker.APPROVAL_PROMPT));
    }

    @Test
    void sessionStoreSanitizesIdsAndAnsiDetectionHonorsPlatformAndNoColor() {
        assertThrows(IllegalArgumentException.class, () -> CliSessionStore.sanitizeSessionId("../escape"));
        assertThrows(IllegalArgumentException.class, () -> CliSessionStore.sanitizeSessionId("bad/id"));
        assertThrows(IllegalArgumentException.class, () -> CliSessionStore.sanitizeSessionId(" "));
        assertEquals("cli_session-1", CliSessionStore.sanitizeSessionId("cli_session-1"));

        assertFalse(InteractiveCliRepl.supportsAnsi(Map.of("NO_COLOR", "1", "TERM", "xterm-256color"), "Linux"));
        assertFalse(InteractiveCliRepl.supportsAnsi(Map.of("TERM", "dumb"), "Mac OS X"));
        assertFalse(InteractiveCliRepl.supportsAnsi(Map.of(), "Windows 11"));
        assertTrue(InteractiveCliRepl.supportsAnsi(Map.of("WT_SESSION", "1234"), "Windows 11"));
        assertTrue(InteractiveCliRepl.supportsAnsi(Map.of("TERM", "xterm-256color"), "Linux"));
    }

    @Test
    void slashResumeSwitchesSessionErrorsOnMissingOrInvalidResumeAndRunsGitDiff() throws Exception {
        CliSessionStore store = CliSessionStore.forWorkspace(workspace);
        CliSessionRecord saved = store.create(workspace, "m1", PermissionMode.ASK, "low");
        saved = store.appendTurn(saved, "历史问题A", "历史回答A", List.of());

        // 初始化临时 git 仓库验证 /diff 正常输出
        Process init =
            new ProcessBuilder("git", "init").directory(workspace.toFile()).redirectErrorStream(true).start();
        assertEquals(0, init.waitFor());
        Files.writeString(workspace.resolve("diff-demo.txt"), "hello git\n");

        List<List<Message>> calls = new ArrayList<>();
        ModelClient client = (messages, tools) -> {
            calls.add(List.copyOf(messages));
            return new ModelResponse("已恢复并继续", List.of());
        };
        String script = "/resume " + saved.sessionId() + "\n/diff\n基于历史继续\n/exit\n";
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int ok = HeadlessCli.run(new String[] {"repl", "--workspace=" + workspace},
            new ByteArrayInputStream(script.getBytes(StandardCharsets.UTF_8)),
            new PrintStream(out, true, StandardCharsets.UTF_8), new PrintStream(err, true, StandardCharsets.UTF_8),
            Map.of(), opts -> client);
        assertEquals(HeadlessCli.EXIT_OK, ok, err.toString(StandardCharsets.UTF_8));
        String rendered = out.toString(StandardCharsets.UTF_8);
        assertTrue(rendered.contains("已切换并恢复会话：" + saved.sessionId()), rendered);
        assertTrue(rendered.contains("diff-demo.txt"), rendered);
        assertTrue(calls.getFirst().stream().anyMatch(m -> "历史回答A".equals(m.content())));

        // 不存在的 sessionId -> EXIT_ERROR；非法路径穿越 ID -> EXIT_INVALID_ARGS
        ByteArrayOutputStream errMissing = new ByteArrayOutputStream();
        int missingCode = HeadlessCli.run(new String[] {"--resume=nonexistent-id", "--workspace=" + workspace},
            InputStream.nullInputStream(), new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
            new PrintStream(errMissing, true, StandardCharsets.UTF_8), Map.of(), opts -> client);
        assertEquals(HeadlessCli.EXIT_ERROR, missingCode);

        ByteArrayOutputStream errBad = new ByteArrayOutputStream();
        int badCode = HeadlessCli.run(new String[] {"--resume=../escape", "--workspace=" + workspace},
            InputStream.nullInputStream(), new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
            new PrintStream(errBad, true, StandardCharsets.UTF_8), Map.of(), opts -> client);
        assertEquals(HeadlessCli.EXIT_INVALID_ARGS, badCode);

        // 不可逆高风险操作即使输入 a 也不应跨调用静默放行
        ByteArrayOutputStream approvalOut = new ByteArrayOutputStream();
        InteractiveCliApprovalBroker broker = new InteractiveCliApprovalBroker(
            new BufferedReader(new StringReader("a\nn\n")), new PrintStream(approvalOut, true, StandardCharsets.UTF_8));
        Map<String, Object> dangerArgs = Map.of("safetyTier", "OUT_OF_SANDBOX_IRREVERSIBLE");
        assertTrue(broker.register("d1", "run_command", "rm -rf /tmp/x", dangerArgs).join());
        assertFalse(broker.register("d2", "run_command", "rm -rf /tmp/y", dangerArgs).join());
    }

    private static String extractSessionId(String output) {
        Matcher matcher = RESUME_LINE.matcher(output);
        String last = null;
        while (matcher.find()) {
            last = matcher.group(1);
        }
        assertTrue(last != null && !last.isBlank(), "未找到恢复命令输出：\n" + output);
        return last;
    }
}
