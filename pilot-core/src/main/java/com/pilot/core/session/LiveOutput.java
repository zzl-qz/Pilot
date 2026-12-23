package com.pilot.core.session;

import com.pilot.core.block.AssistantBlock;
import com.pilot.kit.util.Copies;

import java.time.Instant;
import java.util.List;

/**
 * 进程存活期间用于断线恢复的实时输出快照；baseSequence 为捕获时已落库的高水位序号
 */
public record LiveOutput(
        String runId,
        String previewId,
        long previewOffset,
        long baseSequence,
        long historyRevision,
        boolean complete,
        Instant reasoningStartedAt,
        Instant reasoningFinishedAt,
        List<AssistantBlock> blocks) {

    public LiveOutput {
        blocks = Copies.list(blocks);
    }
}
