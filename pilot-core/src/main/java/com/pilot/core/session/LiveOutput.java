package com.pilot.core.session;

import java.time.Instant;
import java.util.List;

import com.pilot.core.block.AssistantBlock;
import com.pilot.kit.util.Copies;

/** 只在进程存活期间恢复的当前输出；baseSequence 是捕获时已落库的高水位。 */
public record LiveOutput(String runId, String previewId, long previewOffset, long baseSequence, long historyRevision,
    boolean complete, Instant reasoningStartedAt, Instant reasoningFinishedAt, List<AssistantBlock> blocks) {

    public LiveOutput {
        blocks = Copies.list(blocks);
    }
}
