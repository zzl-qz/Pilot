package com.pilot.core.loop;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;

import org.junit.jupiter.api.Test;

class RepeatStateTest {
    private static ToolExecutor.Outcome outcome(String result) {
        return new ToolExecutor.Outcome("read_file", result, List.of(), List.of(), ToolExecutor.OutcomeStatus.SUCCESS);
    }

    @Test
    void countsOnlyIdenticalCallAndResultPairs() {
        RepeatState state = new RepeatState();
        assertEquals(1, state.record("sig", List.of(outcome("a"))));
        assertEquals(2, state.record("sig", List.of(outcome("a"))));
        assertEquals(1, state.record("sig", List.of(outcome("b"))));
        assertEquals(1, state.record("other", List.of(outcome("b"))));

        state.reset();
        assertEquals(1, state.record("sig", List.of(outcome("a"))));
    }

    @Test
    void ignoresSelfCorrectionSuffixWhenComparingResults() {
        RepeatState state = new RepeatState();
        assertEquals(1, state.record("sig", List.of(outcome("same"))));
        assertEquals(2, state.record("sig", List.of(outcome("same\n\n[自纠偏提示] 换个工具"))));
    }
}
