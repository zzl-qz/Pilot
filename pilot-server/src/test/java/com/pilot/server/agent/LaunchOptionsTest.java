package com.pilot.server.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;

import org.junit.jupiter.api.Test;

class LaunchOptionsTest {
    @Test
    void beginHasNoModeBits() {
        AgentRunService.LaunchOptions begin = AgentRunService.LaunchOptions.begin();

        assertFalse(begin.continuation());
        assertFalse(begin.regenerate());
        assertFalse(begin.planMode());
        assertFalse(begin.collaborative());
        assertNull(begin.skill());
        assertNull(begin.journalGroupId());
        assertNull(begin.previousCheckpointAt());
    }

    @Test
    void chainedSettersKeepTheOtherFlags() {
        AgentRunService.LaunchOptions options =
            AgentRunService.LaunchOptions.begin().skill(" review ").planMode(true).collaborative(true);

        assertEquals(" review ", options.skill());
        assertTrue(options.planMode());
        assertTrue(options.collaborative());
        assertFalse(options.continuation());
        assertFalse(options.regenerate());
    }

    @Test
    void regenerationClearsContinuationButKeepsTheModeBits() {
        AgentRunService.LaunchOptions options =
            AgentRunService.LaunchOptions.begin().skill("review").planMode(true).regeneration();

        assertTrue(options.regenerate());
        assertFalse(options.continuation());
        assertEquals("review", options.skill());
        assertTrue(options.planMode());
    }

    @Test
    void continuationCopiesTheHandleStateAndStampsTheCheckpointTime() {
        RunHandle handle = new RunHandle("s", " skill ", true, true, "jg", Instant.EPOCH);
        AgentRunService.LaunchOptions options = AgentRunService.LaunchOptions.continuation(handle);

        assertTrue(options.continuation());
        assertFalse(options.regenerate());
        assertEquals("skill", options.skill());
        assertTrue(options.planMode());
        assertTrue(options.collaborative());
        assertEquals("jg", options.journalGroupId());
        assertNotNull(options.previousCheckpointAt());
    }

    @Test
    void resumeCarriesTheCheckpointModeAndTime() {
        AgentRunService.LaunchOptions options =
            AgentRunService.LaunchOptions.resume("skill", true, "jg", Instant.EPOCH);

        assertTrue(options.continuation());
        assertFalse(options.regenerate());
        assertEquals("skill", options.skill());
        assertTrue(options.planMode());
        assertEquals("jg", options.journalGroupId());
        assertEquals(Instant.EPOCH, options.previousCheckpointAt());
    }
}
