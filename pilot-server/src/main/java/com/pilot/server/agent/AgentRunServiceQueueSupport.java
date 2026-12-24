package com.pilot.server.agent;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

import com.pilot.core.message.Attachment;
import com.pilot.server.run.RunStarter;

/**
 * {@link RunStarter} 收到的队列和工作区请求从这里转给 {@link AgentRunServiceQueueCoordinator}。
 * 想看消息何时开始执行，直接看后者的 {@code drainQueue}。
 */
abstract class AgentRunServiceQueueSupport implements RunStarter {

    abstract AgentRunServiceQueueCoordinator queueCoordinator();

    @Override
    public boolean steer(String sessionId, String text) {
        return queueCoordinator().steer(sessionId, text);
    }

    @Override
    public boolean steer(String sessionId, String expectedRunId, String text) {
        return queueCoordinator().steer(sessionId, expectedRunId, text);
    }

    @Override
    public void discardSteering(String sessionId) {
        queueCoordinator().discardSteering(sessionId);
    }

    @Override
    public boolean steerQueued(String sessionId, String expectedRunId, int index, String revision) {
        return queueCoordinator().steerQueued(sessionId, expectedRunId, index, revision);
    }

    @Override
    public boolean followup(String sessionId, String text) {
        return followup(sessionId, text, List.of(), List.of());
    }

    @Override
    public boolean followup(String sessionId, String text, List<Attachment> attachments, List<Integer> imagePositions) {
        return followup(sessionId, text, attachments, imagePositions, null);
    }

    @Override
    public boolean followup(String sessionId, String text, List<Attachment> attachments, List<Integer> imagePositions,
        QueueRequirements requirements) {
        return followup(sessionId, text, attachments, imagePositions, requirements, null);
    }

    @Override
    public boolean followup(String sessionId, String text, List<Attachment> attachments, List<Integer> imagePositions,
        QueueRequirements requirements, String mode) {
        return followup(sessionId, text, attachments, imagePositions, requirements, mode, null);
    }

    @Override
    public boolean followup(String sessionId, String text, List<Attachment> attachments, List<Integer> imagePositions,
        QueueRequirements requirements, String mode, String skill) {
        return followup(sessionId, new QueuedMessage(text, attachments, imagePositions, requirements, mode, skill));
    }

    @Override
    public boolean followup(String sessionId, QueuedMessage message) {
        return queueCoordinator().followup(sessionId, message);
    }

    @Override
    public List<String> queued(String sessionId) {
        return queueCoordinator().queued(sessionId);
    }

    @Override
    public List<QueuedMessage> queuedMessages(String sessionId) {
        return queueCoordinator().queuedMessages(sessionId);
    }

    @Override
    public boolean editQueued(String sessionId, int index, String text, String revision) {
        return editQueued(sessionId, index, text, null, revision);
    }

    @Override
    public boolean editQueued(String sessionId, int index, String text, QueueRequirements requirements,
        String revision) {
        return queueCoordinator().editQueued(sessionId, index, text, requirements, revision);
    }

    @Override
    public boolean moveQueued(String sessionId, int from, int to, String revision) {
        return queueCoordinator().moveQueued(sessionId, from, to, revision);
    }

    @Override
    public boolean removeQueued(String sessionId, int index, String revision) {
        return queueCoordinator().removeQueued(sessionId, index, revision);
    }

    @Override
    public boolean editQueued(String sessionId, int index, String text) {
        return editQueued(sessionId, index, text, null);
    }

    @Override
    public boolean moveQueuedUp(String sessionId, int index) {
        return moveQueued(sessionId, index, index - 1, null);
    }

    @Override
    public boolean moveQueued(String sessionId, int from, int to) {
        return moveQueued(sessionId, from, to, null);
    }

    @Override
    public boolean removeQueued(String sessionId, int index) {
        return removeQueued(sessionId, index, null);
    }

    @Override
    public Optional<String> claimRun(String sessionId) {
        return claimRun(sessionId, "act");
    }

    @Override
    public Optional<String> claimRun(String sessionId, String mode) {
        return claimRun(sessionId, mode, false);
    }

    @Override
    public Optional<String> claimRun(String sessionId, String mode, boolean collaborative) {
        return queueCoordinator().claimRun(sessionId, mode, collaborative);
    }

    @Override
    public Optional<WorkspaceConflict> workspaceWriteConflict(String sessionId) {
        return queueCoordinator().workspaceWriteConflict(sessionId);
    }

    @Override
    public boolean enqueueWaitingForWorkspace(String sessionId, String text, List<Attachment> attachments,
        List<Integer> imagePositions, QueueRequirements requirements, String mode, String skill) {
        return enqueueWaitingForWorkspace(sessionId,
            new QueuedMessage(text, attachments, imagePositions, requirements, mode, skill));
    }

    @Override
    public boolean enqueueWaitingForWorkspace(String sessionId, QueuedMessage message) {
        return queueCoordinator().enqueueWaitingForWorkspace(sessionId, message);
    }

    @Override
    public boolean lockWorkspace(String operationId, Path workspace) {
        return queueCoordinator().lockWorkspace(operationId, workspace);
    }

    @Override
    public Optional<String> workspaceOccupant(Path workspace) {
        return queueCoordinator().workspaceOccupant(workspace);
    }

    @Override
    public void abandon(String runId) {
        queueCoordinator().abandon(runId);
    }

    @Override
    public boolean queueHeld(String sessionId) {
        return queueCoordinator().queueHeld(sessionId);
    }

    @Override
    public boolean setQueueHeld(String sessionId, boolean held) {
        return queueCoordinator().setQueueHeld(sessionId, held);
    }

    @Override
    public String queueWaitingReason(String sessionId) {
        return queueCoordinator().queueWaitingReason(sessionId);
    }

    @Override
    public void requirementsUpdated(String sessionId) {
        queueCoordinator().requirementsUpdated(sessionId);
    }
}
