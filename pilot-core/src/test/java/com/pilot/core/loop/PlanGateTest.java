package com.pilot.core.loop;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class PlanGateTest {

    @Test
    void staysQuietForSmallSingleOrTwoFileEditsEvenWithManyParallelReads() {
        PlanGate gate = new PlanGate();
        // 首轮并行只读 + 编辑 2 个文件 + 运行验证 + 收尾，不该闪现补计划提醒
        for (int turn = 1; turn <= 6; turn++) {
            gate.observeModelRequest();
            assertNull(gate.takeReminder());
            gate.observeToolTurn();
            if (turn >= 2) {
                gate.observeChangedFiles(2);
            }
        }
        gate.observeModelRequest();
        assertNull(gate.takeReminder(), "1–2 文件的小改动在常规步数内不应触发瞬态补计划提醒");
    }

    @Test
    void staysQuietForQuickMultiFilePatchFinishingWithinThreeToolTurns() {
        PlanGate gate = new PlanGate();
        // Turn 1 读文件，Turn 2 一次 apply_patch 改 3 文件，Turn 3 跑测试，Turn 4 直接收尾
        for (int turn = 1; turn <= 3; turn++) {
            gate.observeModelRequest();
            assertNull(gate.takeReminder());
            gate.observeToolTurn();
            if (turn == 2) {
                gate.observeChangedFiles(3);
            }
        }
        gate.observeModelRequest();
        assertNull(gate.takeReminder(), "3 轮内即可收尾的 3 文件改动不应在收尾前闪现提醒");
    }

    @Test
    void remindsOnceWhenMultiFileEditSpansFourOrMoreToolTurns() {
        PlanGate gate = new PlanGate();
        for (int turn = 1; turn <= 4; turn++) {
            gate.observeModelRequest();
            assertNull(gate.takeReminder());
            gate.observeToolTurn();
            gate.observeChangedFiles(Math.min(3, turn));
        }
        gate.observeModelRequest();
        String reminder = gate.takeReminder();
        assertNotNull(reminder);
        assertTrue(reminder.contains("update_plan"), reminder);
        // 每个 run 至多提醒一次
        gate.observeModelRequest();
        assertNull(gate.takeReminder());
    }

    @Test
    void remindsOnceOnLongMultiStepRunAndHonorsMarkPlannedAndReset() {
        PlanGate gate = new PlanGate();
        for (int req = 1; req < PlanGate.MODEL_REQUEST_THRESHOLD; req++) {
            gate.observeModelRequest();
            assertNull(gate.takeReminder());
        }
        gate.observeModelRequest();
        assertNotNull(gate.takeReminder());
        assertNull(gate.takeReminder());

        gate.reset();
        gate.markPlanned();
        for (int req = 1; req <= PlanGate.MODEL_REQUEST_THRESHOLD + 2; req++) {
            gate.observeModelRequest();
            gate.observeToolTurn();
            gate.observeChangedFiles(5);
            assertNull(gate.takeReminder());
        }
    }

    @Test
    void observeChangedFilesDropsWhenRestoredFilesReduceNetChanges() {
        PlanGate gate = new PlanGate();
        for (int turn = 1; turn <= 3; turn++) {
            gate.observeModelRequest();
            gate.observeToolTurn();
            gate.observeChangedFiles(3);
            assertNull(gate.takeReminder());
        }
        // 文件还原后净改动数降回 1，即使再多执行一轮也不应按多文件复杂度触发
        gate.observeChangedFiles(1);
        gate.observeModelRequest();
        gate.observeToolTurn();
        gate.observeModelRequest();
        assertNull(gate.takeReminder(), "还原后净改动文件数低于阈值时不应误触补计划提醒");
    }
}
