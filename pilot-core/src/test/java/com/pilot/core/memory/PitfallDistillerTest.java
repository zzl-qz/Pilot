package com.pilot.core.memory;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.event.RunSteered;
import com.pilot.core.event.SessionEvent;
import com.pilot.core.event.ToolCompleted;
import com.pilot.core.event.ToolStarted;
import com.pilot.core.memory.PitfallCandidate.Category;
import com.pilot.core.memory.PitfallDistiller.RunSignal;

class PitfallDistillerTest {

    @Test
    void distillsFailureRecoverySteeringAndEnvConstraintsWithDeduplication() {
        List<RunSignal> signals = List.of(
            RunSignal.toolFailure("run_command", "sh mvnw test", "ERROR: Compilation failure in Foo.java:42"),
            RunSignal.toolSuccess("edit_file", "src/Foo.java", "已修改 3 行"),
            RunSignal.toolSuccess("run_command", "sh mvnw test", "退出码: 0"),
            RunSignal.toolFailure("run_command", "sh mvnw test", "ERROR: Compilation failure in Foo.java:88"),
            RunSignal.toolSuccess("edit_file", "src/Foo.java", "已修改 2 行"),
            RunSignal.toolSuccess("run_command", "sh mvnw test", "退出码: 0"),
            RunSignal.runSteered("不要改动公共 API 签名，保持向后兼容"), RunSignal.runSteered("继续"), RunSignal.runSteered("这样可以吗？"),
            RunSignal.envConstraint("run_command", "[ENV_CONSTRAINT] 沙箱禁止访问外网 Maven 仓库，必须加 -o 离线参数"),
            RunSignal.envConstraint("run_command", "[ENV_CONSTRAINT] 沙箱禁止访问外网 Maven 仓库，必须加 -o 离线参数"),
            RunSignal.envConstraint("run_command", "[ENV_CONSTRAINT] 沙箱禁止访问外网 Maven 仓库，必须加 -o 离线参数"));

        List<PitfallCandidate> candidates = PitfallDistiller.distillSignals(signals);
        assertEquals(3, candidates.size());

        // 按证据计数倒序排列
        assertEquals(Category.ENV_CONSTRAINT, candidates.get(0).category());
        assertEquals(3, candidates.get(0).evidenceCount());
        assertTrue(candidates.get(0).suggestedRule().contains("-o 离线参数"));

        assertEquals(Category.FAILURE_RECOVERY, candidates.get(1).category());
        assertEquals(2, candidates.get(1).evidenceCount());
        assertTrue(candidates.get(1).suggestedRule().contains("src/Foo.java"));

        assertEquals(Category.USER_STEERING, candidates.get(2).category());
        assertEquals(1, candidates.get(2).evidenceCount());
        assertTrue(candidates.get(2).suggestedRule().contains("不要改动公共 API 签名"));

        assertTrue(candidates.get(0).formatRuleBullet().contains("证据 x3"));
        assertTrue(candidates.get(1).formatMemoryLine().startsWith("- [pitfall/failure_recovery] "));
    }

    @Test
    void distillsDirectlyFromSessionEventsAndScrubsSecretsWithoutTouchingDisk(@TempDir Path workspace)
        throws Exception {
        List<SessionEvent> events = List.of(new ToolStarted("c1", "edit_file", "src/Auth.java"),
            new ToolCompleted("c1", "ERROR: old_string 未找到匹配（Bearer secret_tok_987654321）", 12L),
            new ToolStarted("c2", "edit_file", "src/Auth.java"), new ToolCompleted("c2", "已修改 1 处", 15L),
            new RunSteered("请使用 sk-testsecret123456 对应的环境变量而非硬编码密钥"), new ToolStarted("c3", "run_command", "pnpm tsc"),
            new ToolCompleted("c3", "ERROR: [ENV_CONSTRAINT] tsconfig.tsbuildinfo 不可写，请加 --incremental false", 40L));

        List<PitfallCandidate> candidates = PitfallDistiller.distillEvents(events);
        assertEquals(3, candidates.size());
        for (PitfallCandidate candidate : candidates) {
            assertFalse(candidate.triggerCondition().contains("secret_tok_987654321"), candidate.triggerCondition());
            assertFalse(candidate.suggestedRule().contains("sk-testsecret123456"), candidate.suggestedRule());
        }
        // 纯函数绝不自动创建 .pilot/rules 或 MEMORY.md
        assertFalse(Files.exists(workspace.resolve(".pilot")));
        assertFalse(Files.exists(workspace.resolve("MEMORY.md")));
    }

    @Test
    void returnsDeterministicOutputAndEmptyOnNullOrUnresolvedFailure() {
        assertEquals(List.of(), PitfallDistiller.distillEvents(null));
        assertEquals(List.of(), PitfallDistiller.distillSignals(List.of()));

        List<RunSignal> unresolved = List.of(RunSignal.toolFailure("run_command", "mvn test", "ERROR: test failed"));
        assertEquals(List.of(), PitfallDistiller.distillSignals(unresolved));
    }
}
