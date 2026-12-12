package com.pilot.server.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.pilot.server.workspace.RunSnapshotService;

import tools.jackson.databind.json.JsonMapper;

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
    void manualResumeOnlyRestoresThisSessionsExplicitSelection() {
        var resume = AgentRunService.LaunchOptions.resume("review", true, "group", Instant.EPOCH);
        var saved = new RunSnapshotService.ConversationCheckpoint(List.of(), List.of(), "plan", "review",
            new RunSnapshotService.RunSelection("s1", "max", "relay-one", true));

        var restored = resume.restoreSelection("s1", saved);
        assertEquals("max", restored.reasoningEffort());
        assertEquals("relay-one", restored.modelProfileId());
        assertTrue(restored.boost());
        assertTrue(restored.continuation());
        assertTrue(restored.planMode());
        assertEquals("review", restored.skill());
        assertEquals("group", restored.journalGroupId());
        assertEquals(Instant.EPOCH, restored.previousCheckpointAt());
        assertEquals(resume, resume.restoreSelection("s2", saved));
    }

    @Test
    void manualResumeAcceptsMissingAndLegacyConversationCheckpoints() {
        var resume = AgentRunService.LaunchOptions.resume(null, false, "group", Instant.EPOCH);
        var legacy = JsonMapper.builder().build().readValue("""
            {"messages":[],"plan":[],"mode":"act","skill":null}
            """, RunSnapshotService.ConversationCheckpoint.class);

        assertEquals(resume, resume.restoreSelection("s1", legacy));
        assertEquals(resume, resume.restoreSelection("s1", null));
        assertNull(resume.reasoningEffort());
        assertNull(resume.modelProfileId());
        assertFalse(resume.boost());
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
