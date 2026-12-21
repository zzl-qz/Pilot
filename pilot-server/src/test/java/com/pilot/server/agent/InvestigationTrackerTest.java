package com.pilot.server.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.pilot.core.loop.ToolExecutor;
import com.pilot.core.message.ToolCall;
import com.pilot.core.message.ToolNames;
import com.pilot.core.tool.code.CodeSymbolTool;

class InvestigationTrackerTest {

    @Test
    void productiveCrossModuleExplorationDoesNotTriggerFalseNudge() {
        InvestigationTracker tracker = new InvestigationTracker();
        for (int i = 1; i <= 12; i++) {
            String path = "module" + i + "/Service" + i + ".java";
            tracker.observe(new ToolCall("c" + i, ToolNames.READ_FILE, Map.of("path", path)), new ToolExecutor.Outcome(
                ToolNames.READ_FILE, "1 | class Service" + i + " {}\n… 显示第 1 到第 120 行，文件共 120 行 …", null, null));
            assertNull(tracker.nextNudge(false), "持续读取新文件不应在第 " + i + " 次误催");
        }
        assertNull(tracker.nextNudge(false));
    }

    @Test
    void detectsZeroGainWanderingWithBreakdownAndRespectsCooldown() {
        InvestigationTracker tracker = new InvestigationTracker();
        // 先有 2 次有效读取建立阶段基线
        tracker.observe(new ToolCall("r1", ToolNames.READ_FILE, Map.of("path", "A.java")),
            new ToolExecutor.Outcome(ToolNames.READ_FILE, "1 | a\n… 显示第 1 到第 100 行，文件共 200 行 …", null, null));
        tracker.observe(new ToolCall("r2", ToolNames.READ_FILE, Map.of("path", "B.java")),
            new ToolExecutor.Outcome(ToolNames.READ_FILE, "1 | b\n… 显示第 1 到第 100 行，文件共 200 行 …", null, null));
        assertNull(tracker.nextNudge(false));

        // 连续 4 次零增益：2 次空搜索 + 1 次去重命中 + 1 次仅命中已知文件
        tracker.observe(new ToolCall("s1", ToolNames.SEARCH_TEXT, Map.of("pattern", "missing1")),
            new ToolExecutor.Outcome(ToolNames.SEARCH_TEXT, "未找到匹配项: missing1", null, null));
        tracker.observe(new ToolCall("s2", ToolNames.SEARCH_TEXT, Map.of("pattern", "missing2")),
            new ToolExecutor.Outcome(ToolNames.SEARCH_TEXT, "未找到匹配项: missing2", null, null));
        tracker.observe(new ToolCall("d1", ToolNames.READ_FILE, Map.of("path", "A.java")),
            new ToolExecutor.Outcome(ToolNames.READ_FILE, "文件未变化，沿用刚才读过的 A.java", null, null));
        tracker.observe(new ToolCall("s3", ToolNames.SEARCH_TEXT, Map.of("pattern", "known")),
            new ToolExecutor.Outcome(ToolNames.SEARCH_TEXT, "A.java:10: known\nB.java:20: known", null, null));

        InvestigationTracker.Nudge nudge = tracker.nextNudge(false);
        assertNotNull(nudge, "连续 4 次零增益应触发低增益收敛提醒");
        assertTrue(nudge.lowGain());
        assertTrue(nudge.diagnostics().contains("空搜索 2 次"), nudge.diagnostics());
        assertTrue(nudge.diagnostics().contains("重复/重叠读取 1 次"), nudge.diagnostics());
        assertTrue(nudge.diagnostics().contains("仅命中已知位置 1 次"), nudge.diagnostics());
        assertTrue(nudge.summary().contains("已读完 A.java、B.java"), nudge.summary());
        assertFalse(nudge.action().contains("apply_patch"), "不得硬编码延迟工具名 apply_patch: " + nudge.action());
        assertFalse(nudge.action().contains("现在必须停止只读查询"), nudge.action());
        assertFalse(nudge.action().contains("当前为分析/只读任务"), nudge.action());
        assertTrue(nudge.action().contains("推进修改") && nudge.action().contains("明确答复"), nudge.action());

        // 冷却期内不应立刻再次刷屏
        tracker.observe(new ToolCall("s4", ToolNames.SEARCH_TEXT, Map.of("pattern", "missing3")),
            new ToolExecutor.Outcome(ToolNames.SEARCH_TEXT, "未找到匹配项: missing3", null, null));
        assertNull(tracker.nextNudge(false), "冷却期内不应重复触发");
    }

    @Test
    void editOrNewVerificationResetsInvestigationWindow() {
        InvestigationTracker tracker = new InvestigationTracker();
        for (int i = 1; i <= 6; i++) {
            tracker.observe(new ToolCall("s" + i, ToolNames.SEARCH_TEXT, Map.of("pattern", "miss" + i)),
                new ToolExecutor.Outcome(ToolNames.SEARCH_TEXT, "未找到匹配项: miss" + i, null, null));
        }
        assertNotNull(tracker.nextNudge(false));

        // 发生文件写入后阶段重置
        tracker.observe(new ToolCall("e1", ToolNames.EDIT_FILE, Map.of("path", "A.java")), new ToolExecutor.Outcome(
            ToolNames.EDIT_FILE, "已修改 A.java", List.of("A.java"), List.of(), ToolExecutor.OutcomeStatus.SUCCESS));
        assertNull(tracker.nextNudge(false));

        // 首次复现测试失败也算有效推进并重置
        for (int i = 1; i <= 5; i++) {
            tracker.observe(new ToolCall("s2_" + i, ToolNames.SEARCH_TEXT, Map.of("pattern", "m" + i)),
                new ToolExecutor.Outcome(ToolNames.SEARCH_TEXT, "未找到匹配项: m" + i, null, null));
        }
        tracker.observe(new ToolCall("t1", ToolNames.RUN_COMMAND, Map.of("command", "mvn test")),
            new ToolExecutor.Outcome(ToolNames.RUN_COMMAND, "AssertionError at AppTest:15", List.of(),
                List.of("mvn test → exit 1"), ToolExecutor.OutcomeStatus.PERMANENT_FAILURE));
        assertNull(tracker.nextNudge(false));
    }

    @Test
    void temporaryProbeWritesDoNotResetStallWindowButRealEditsDo() {
        InvestigationTracker tracker = new InvestigationTracker();
        for (int i = 1; i <= 6; i++) {
            tracker.observe(new ToolCall("s" + i, ToolNames.SEARCH_TEXT, Map.of("pattern", "miss" + i)),
                new ToolExecutor.Outcome(ToolNames.SEARCH_TEXT, "未找到匹配项: miss" + i, null, null));
        }
        assertNotNull(tracker.nextNudge(false));

        tracker.observe(new ToolCall("probe", ToolNames.EDIT_FILE, Map.of("path", ".analysis/inspect.py")),
            new ToolExecutor.Outcome(ToolNames.EDIT_FILE, "已修改", List.of(".analysis/inspect.py"), List.of(),
                ToolExecutor.OutcomeStatus.SUCCESS));
        assertEquals(6, tracker.phaseObservations(), "临时探针写入不能清空调查计数");

        tracker.observe(new ToolCall("real", ToolNames.EDIT_FILE, Map.of("path", "src/App.java")),
            new ToolExecutor.Outcome(ToolNames.EDIT_FILE, "已修改", List.of("src/App.java"), List.of(),
                ToolExecutor.OutcomeStatus.SUCCESS));
        assertEquals(0, tracker.phaseObservations(), "实际源码改动应开启新阶段");
        assertEquals(0, tracker.consecutiveLowGainNudges(), "实际源码改动应清除连续提醒数");
    }

    @Test
    void threeLowGainNudgesAreCountedAndResetBySteeringOrProgress() {
        InvestigationTracker tracker = new InvestigationTracker();
        for (int nudge = 1; nudge <= 3; nudge++) {
            int observations = nudge == 1 ? 6 : 4;
            for (int i = 0; i < observations; i++) {
                String id = nudge + "-" + i;
                tracker.observe(new ToolCall(id, ToolNames.SEARCH_TEXT, Map.of("pattern", "miss-" + id)),
                    new ToolExecutor.Outcome(ToolNames.SEARCH_TEXT, "未找到匹配项: " + id, null, null));
            }
            assertNotNull(tracker.nextNudge(false));
            assertEquals(nudge, tracker.consecutiveLowGainNudges());
        }

        tracker.reset();
        assertEquals(0, tracker.consecutiveLowGainNudges(), "steering 重置阶段时应清除连续提醒数");
    }

    @Test
    void productiveBroadExplorationAcrossManyDistinctFilesNeverForcesPrematureEdit() {
        InvestigationTracker tracker = new InvestigationTracker();
        for (int i = 1; i <= 28; i++) {
            String path = "pkg/File" + i + ".java";
            tracker.observe(new ToolCall("r" + i, ToolNames.READ_FILE, Map.of("path", path)), new ToolExecutor.Outcome(
                ToolNames.READ_FILE, "1 | class File" + i + " {}\n… 显示第 1 到第 100 行，文件共 100 行 …", null, null));
            assertNull(tracker.nextNudge(false), "跨不同文件持续产生新信息不应在第 " + i + " 次强制催改");
            assertNull(tracker.nextNudge(true), "结构性只读模式跨多文件有效阅读不应触发提醒");
        }
    }

    @Test
    void nonOverlappingDeepPagingOfLargeFilesDoesNotTriggerFalseForcedEdit() {
        InvestigationTracker tracker = new InvestigationTracker();
        String[] files = {"loop/AgentLoop.java", "loop/ContextCompactor.java", "loop/CacheContextTest.java",
            "model/ModelProfile.java"};
        for (int i = 0; i < 16; i++) {
            String path = files[i % files.length];
            int start = (i / files.length) * 150 + 1;
            int end = start + 149;
            tracker.observe(new ToolCall("r" + i, ToolNames.READ_FILE, Map.of("path", path)), new ToolExecutor.Outcome(
                ToolNames.READ_FILE, start + " | code\n… 显示第 " + start + " 到第 " + end + " 行，文件共 1200 行 …", null, null));
        }

        assertNull(tracker.nextNudge(true));
        assertNull(tracker.nextNudge(false), "不重叠分页深读大文件属于有效信息增益，不应强行打断要求写代码");

        // 只有陷入重复重叠读取（零增益）时才触发温和中性提醒，且附带高频热点统计
        for (int i = 0; i < 4; i++) {
            tracker.observe(new ToolCall("dup" + i, ToolNames.READ_FILE, Map.of("path", "loop/AgentLoop.java")),
                new ToolExecutor.Outcome(ToolNames.READ_FILE, "1 | code\n… 显示第 1 到第 150 行，文件共 1200 行 …", null, null));
        }
        InvestigationTracker.Nudge nudge = tracker.nextNudge(false);
        assertNotNull(nudge);
        assertTrue(nudge.lowGain());
        assertTrue(nudge.summary().contains("AgentLoop.java 8次"), nudge.summary());
        assertFalse(nudge.action().contains("apply_patch"), nudge.action());
        assertFalse(nudge.action().contains("现在必须停止只读查询"), nudge.action());
    }

    @Test
    void structuralReadOnlyLowGainNudgeNeverDemandsCodeEdits() {
        InvestigationTracker tracker = new InvestigationTracker();
        tracker.observe(new ToolCall("c1", CodeSymbolTool.NAME, Map.of("path", "A.java")),
            new ToolExecutor.Outcome(CodeSymbolTool.NAME, "A.java:1: class A", null, null));
        tracker.observe(new ToolCall("c2", CodeSymbolTool.NAME, Map.of("path", "B.java")),
            new ToolExecutor.Outcome(CodeSymbolTool.NAME, "B.java:1: class B", null, null));
        for (int i = 1; i <= 4; i++) {
            tracker.observe(new ToolCall("m" + i, ToolNames.SEARCH_TEXT, Map.of("pattern", "nope" + i)),
                new ToolExecutor.Outcome(ToolNames.SEARCH_TEXT, "未找到匹配项: nope" + i, null, null));
        }

        InvestigationTracker.Nudge nudge = tracker.nextNudge(true);
        assertNotNull(nudge);
        assertTrue(nudge.action().contains("只读模式"), nudge.action());
        assertTrue(nudge.action().contains("收束结论"), nudge.action());
        assertFalse(nudge.action().contains("当前为分析/只读任务"), nudge.action());
        assertFalse(nudge.action().contains("推进修改"), nudge.action());
    }

    @Test
    void tracksReadOnlyShellCommandsWithCheckSummariesAndTriggersLowGainNudge() {
        InvestigationTracker tracker = new InvestigationTracker();
        // 真实 RunCommandTool 会为每条已结束命令写入 "<cmd> → exit N" 并在结果中附带每次不同的任务ID/PID
        tracker.observe(new ToolCall("c1", ToolNames.RUN_COMMAND, Map.of("command", "git status")),
            new ToolExecutor.Outcome(ToolNames.RUN_COMMAND,
                "隔离：macOS Seatbelt\n任务ID: cmd_1\n状态: COMPLETED\n命令: git status\nPID: 1001\n退出码: 0\n"
                    + "日志: command_logs(taskId=\"cmd_1\", offset=0)\n输出:\n M src/App.java",
                List.of(), List.of("git status → exit 0"), ToolExecutor.OutcomeStatus.SUCCESS));
        tracker.observe(new ToolCall("c2", ToolNames.RUN_COMMAND, Map.of("command", "git diff")),
            new ToolExecutor.Outcome(ToolNames.RUN_COMMAND,
                "隔离：macOS Seatbelt\n任务ID: cmd_2\n状态: COMPLETED\n命令: git diff\nPID: 1002\n退出码: 0\n"
                    + "日志: command_logs(taskId=\"cmd_2\", offset=0)\n输出:\ndiff --git a/src/App.java b/src/App.java",
                List.of(), List.of("git diff → exit 0"), ToolExecutor.OutcomeStatus.SUCCESS));
        assertEquals(2, tracker.phaseObservations(), "带 exit 摘要的只读 shell 命令必须计入观察次数");
        assertNull(tracker.nextNudge(false));

        // 连续 4 次零增益：2 次重复同输出（但任务ID/PID不同）+ 2 次 grep 未命中失败
        tracker.observe(new ToolCall("c3", ToolNames.RUN_COMMAND, Map.of("command", "git status")),
            new ToolExecutor.Outcome(ToolNames.RUN_COMMAND,
                "隔离：macOS Seatbelt\n任务ID: cmd_3\n状态: COMPLETED\n命令: git status\nPID: 1003\n退出码: 0\n"
                    + "日志: command_logs(taskId=\"cmd_3\", offset=0)\n输出:\n M src/App.java",
                List.of(), List.of("git status → exit 0"), ToolExecutor.OutcomeStatus.SUCCESS));
        tracker.observe(new ToolCall("c4", ToolNames.RUN_COMMAND, Map.of("command", "git diff")),
            new ToolExecutor.Outcome(ToolNames.RUN_COMMAND,
                "隔离：macOS Seatbelt\n任务ID: cmd_4\n状态: COMPLETED\n命令: git diff\nPID: 1004\n退出码: 0\n"
                    + "日志: command_logs(taskId=\"cmd_4\", offset=0)\n输出:\ndiff --git a/src/App.java b/src/App.java",
                List.of(), List.of("git diff → exit 0"), ToolExecutor.OutcomeStatus.SUCCESS));
        tracker.observe(new ToolCall("c5", ToolNames.RUN_COMMAND, Map.of("command", "grep -rn missing1 src/")),
            new ToolExecutor.Outcome(ToolNames.RUN_COMMAND, "ERROR: 命令未成功完成（FAILED）\n任务ID: cmd_5\n状态: FAILED\n退出码: 1",
                List.of(), List.of("grep -rn missing1 src/ → exit 1"), ToolExecutor.OutcomeStatus.PERMANENT_FAILURE));
        tracker.observe(new ToolCall("c6", ToolNames.RUN_COMMAND, Map.of("command", "grep -rn missing2 src/")),
            new ToolExecutor.Outcome(ToolNames.RUN_COMMAND, "ERROR: 命令未成功完成（FAILED）\n任务ID: cmd_6\n状态: FAILED\n退出码: 1",
                List.of(), List.of("grep -rn missing2 src/ → exit 1"), ToolExecutor.OutcomeStatus.PERMANENT_FAILURE));

        assertEquals(6, tracker.phaseObservations());
        InvestigationTracker.Nudge nudge = tracker.nextNudge(false);
        assertNotNull(nudge, "反复运行只读 shell 探查且连续零增益时必须触发低收益收敛提醒");
        assertTrue(nudge.lowGain());
        assertTrue(nudge.diagnostics().contains("仅命中已知位置 2 次"), nudge.diagnostics());
        assertTrue(nudge.diagnostics().contains("查询失败 2 次"), nudge.diagnostics());
    }

    @Test
    void productiveDistinctReadOnlyShellCommandsNeverForcePrematureEdit() {
        InvestigationTracker tracker = new InvestigationTracker();
        for (int i = 1; i <= 20; i++) {
            String cmd = "grep -rn symbol" + i + " src/";
            tracker.observe(new ToolCall("sh" + i, ToolNames.RUN_COMMAND, Map.of("command", cmd)),
                new ToolExecutor.Outcome(ToolNames.RUN_COMMAND, "输出:\nsrc/File" + i + ".java:10: symbol" + i, List.of(),
                    List.of(cmd + " → exit 0"), ToolExecutor.OutcomeStatus.SUCCESS));
        }

        assertEquals(20, tracker.phaseObservations());
        assertNull(tracker.nextNudge(true), "只读模式有效命令探查不应催改代码");
        assertNull(tracker.nextNudge(false), "每次都有新输出的只读探查不应在第 14/20 次强行中断要求写代码");
    }

    @Test
    void doesNotMisclassifyFormatArtifactOrWriteCommandsAsReadOnlyProbes() {
        InvestigationTracker tracker = new InvestigationTracker();

        // 格式检查与交付产物校验命令不得误算作只读 shell 探查
        tracker.observe(new ToolCall("fmt", ToolNames.RUN_COMMAND, Map.of("command", "git diff --check")),
            new ToolExecutor.Outcome(ToolNames.RUN_COMMAND, "输出:\n", List.of(), List.of("git diff --check → exit 0"),
                ToolExecutor.OutcomeStatus.SUCCESS));
        tracker.observe(new ToolCall("xml", ToolNames.RUN_COMMAND, Map.of("command", "xmllint --noout docs/arch.svg")),
            new ToolExecutor.Outcome(ToolNames.RUN_COMMAND, "输出:\n", List.of(),
                List.of("xmllint --noout docs/arch.svg → exit 0"), ToolExecutor.OutcomeStatus.SUCCESS));
        String htmlCheck = "node -e \"const fs=require('fs'); const html=fs.readFileSync('docs/canvas.html','utf8'); "
            + "if(!html.includes('</html>')) process.exit(1);\"";
        tracker.observe(new ToolCall("html", ToolNames.RUN_COMMAND, Map.of("command", htmlCheck)),
            new ToolExecutor.Outcome(ToolNames.RUN_COMMAND, "输出:\n", List.of(), List.of(htmlCheck + " → exit 0"),
                ToolExecutor.OutcomeStatus.SUCCESS));
        tracker.observe(new ToolCall("bg", ToolNames.RUN_COMMAND, Map.of("command", "git status")),
            new ToolExecutor.Outcome(ToolNames.RUN_COMMAND, "任务ID: bg1\n状态: RUNNING", List.of(), List.of(),
                ToolExecutor.OutcomeStatus.RUNNING));
        tracker.observe(new ToolCall("tmpwrite", ToolNames.RUN_COMMAND, Map.of("command", "python3 gen.py")),
            new ToolExecutor.Outcome(ToolNames.RUN_COMMAND, "输出:\nok", List.of(".pilot-tmp/out.txt"),
                List.of("python3 gen.py → exit 0"), ToolExecutor.OutcomeStatus.SUCCESS));
        assertEquals(0, tracker.phaseObservations(), "格式检查、产物校验、后台运行及写文件命令不应计入只读观察");

        // 纯读产物的 cat 仍应计为只读探查
        tracker.observe(new ToolCall("cat", ToolNames.RUN_COMMAND, Map.of("command", "cat docs/canvas.html")),
            new ToolExecutor.Outcome(ToolNames.RUN_COMMAND, "输出:\n<html></html>", List.of(),
                List.of("cat docs/canvas.html → exit 0"), ToolExecutor.OutcomeStatus.SUCCESS));
        assertEquals(1, tracker.phaseObservations());

        // 首次测试失败重置窗口；随后重复同内容的测试失败（即使任务ID/PID不同）既不再重复重置也不误算只读探查
        tracker.observe(new ToolCall("t1", ToolNames.RUN_COMMAND, Map.of("command", "mvn test")),
            new ToolExecutor.Outcome(ToolNames.RUN_COMMAND,
                "ERROR: 命令未成功完成（FAILED）\n任务ID: cmd_t1\nPID: 2001\n输出:\nAssertionError at AppTest:15", List.of(),
                List.of("mvn test → exit 1"), ToolExecutor.OutcomeStatus.PERMANENT_FAILURE));
        assertEquals(0, tracker.phaseObservations(), "首次失败复现应重置观察窗口");

        tracker.observe(new ToolCall("r1", ToolNames.READ_FILE, Map.of("path", "A.java")),
            new ToolExecutor.Outcome(ToolNames.READ_FILE, "1 | a\n… 显示第 1 到第 10 行，文件共 10 行 …", null, null));
        tracker.observe(new ToolCall("t2", ToolNames.RUN_COMMAND, Map.of("command", "mvn test")),
            new ToolExecutor.Outcome(ToolNames.RUN_COMMAND,
                "ERROR: 命令未成功完成（FAILED）\n任务ID: cmd_t2\nPID: 2002\n输出:\nAssertionError at AppTest:15", List.of(),
                List.of("mvn test → exit 1"), ToolExecutor.OutcomeStatus.PERMANENT_FAILURE));
        assertEquals(1, tracker.phaseObservations(), "相同失败复现（仅任务ID/PID不同）不应再次清空窗口，也不应被误判为只读命令");
    }

    @Test
    void serviceOpsModeNeverDemandsCodeEditsAndResetsOnServiceStart() {
        InvestigationTracker tracker = new InvestigationTracker();
        tracker.observe(new ToolCall("d1", ToolNames.MANAGE_SERVICE, Map.of("action", "detect")),
            new ToolExecutor.Outcome(ToolNames.MANAGE_SERVICE, "检测到 5 个可启动服务", List.of(), List.of(),
                ToolExecutor.OutcomeStatus.SUCCESS));

        for (int i = 1; i <= 16; i++) {
            String path = "config/file" + i + ".yml";
            tracker.observe(new ToolCall("r" + i, ToolNames.READ_FILE, Map.of("path", path)), new ToolExecutor.Outcome(
                ToolNames.READ_FILE, "1 | port: 8080\n… 显示第 1 到第 10 行，文件共 10 行 …", null, null));
        }
        assertNull(tracker.nextNudge(false, true), "服务启动/运维任务有效读取配置文件不应触发催改代码检查点");

        // 连续 4 次空搜索时应给出运维导向收敛提示，而不是催调用 edit_file/apply_patch
        for (int i = 1; i <= 4; i++) {
            tracker.observe(new ToolCall("g" + i, ToolNames.GLOB_FILES, Map.of("pattern", "**/missing-" + i)),
                new ToolExecutor.Outcome(ToolNames.GLOB_FILES, "没有匹配的文件: **/missing-" + i, null, null));
        }
        InvestigationTracker.Nudge opsNudge = tracker.nextNudge(false, true);
        assertNotNull(opsNudge);
        assertTrue(opsNudge.lowGain());
        assertTrue(opsNudge.action().contains("manage_service"), opsNudge.action());
        assertFalse(opsNudge.action().contains("apply_patch"), opsNudge.action());

        // 成功启动受管服务后应重置调查停滞窗口
        tracker.observe(new ToolCall("st1", ToolNames.MANAGE_SERVICE, Map.of("action", "start", "name", "gateway")),
            new ToolExecutor.Outcome(ToolNames.MANAGE_SERVICE, "服务 \"gateway\" 已就绪", List.of(), List.of(),
                ToolExecutor.OutcomeStatus.SUCCESS));
        assertEquals(0, tracker.phaseObservations(), "成功启动受管服务属于有效推进，应重置调查观察计数");
    }

    @Test
    void tracksExtendedPureObservationToolsAndDetectsRedundantLoops() {
        InvestigationTracker tracker = new InvestigationTracker();
        String[] tools =
            {ToolNames.READ_SYMBOL, ToolNames.IMPACT_RADIUS, "git_diff", "git_log", "git_status", "code_diagnostics"};
        for (int i = 0; i < tools.length; i++) {
            tracker.observe(new ToolCall("o" + i, tools[i], Map.of("path", "src/App.java")),
                new ToolExecutor.Outcome(tools[i], "unique output " + i, null, null));
        }
        assertEquals(6, tracker.phaseObservations());
        assertNull(tracker.nextNudge(false), "不同只读观测产生新结果时不应误报低增益");

        for (int i = 0; i < 4; i++) {
            tracker.observe(new ToolCall("dup-" + i, tools[i], Map.of("path", "src/App.java")),
                new ToolExecutor.Outcome(tools[i], "unique output " + i, null, null));
        }
        InvestigationTracker.Nudge nudge = tracker.nextNudge(false);
        assertNotNull(nudge, "重复执行相同只读观测工具连续 4 次零增益应触发收敛提醒");
        assertTrue(nudge.lowGain());
    }
}
