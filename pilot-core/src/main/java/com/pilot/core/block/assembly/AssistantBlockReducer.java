package com.pilot.core.block.assembly;

import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.pilot.core.block.AssistantBlock;
import com.pilot.core.block.AssistantBlockKind;
import com.pilot.core.block.AssistantBlockPhase;
import com.pilot.core.block.AssistantBlockToolCall;
import com.pilot.core.event.AssistantBlockEvent;
import com.pilot.core.event.AssistantBlockPreview;
import com.pilot.core.event.EventEnvelope;
import com.pilot.core.event.SessionEvent;

/**
 * 幂等块归约器：消费持久化块事件、实时预览块与重连快照。
 * 任意分片、重复投递或重连对齐下，按 {@code (blockId, revision)} 幂等收敛到同一块序列。
 */
public final class AssistantBlockReducer {
    private static final class Entry {
        final String blockId;
        final int ordinal;
        final AssistantBlockKind kind;
        int revision;
        boolean settled;
        boolean aborted;
        AssistantBlockPhase phase;
        final StringBuilder text = new StringBuilder();
        AssistantBlockToolCall toolCall;
        String provenance = AssistantBlock.PROVENANCE_STREAMED;

        Entry(String blockId, int ordinal, AssistantBlockKind kind) {
            this.blockId = blockId;
            this.ordinal = ordinal;
            this.kind = kind;
        }

        AssistantBlock snapshot() {
            return new AssistantBlock(blockId, ordinal, kind, revision, settled, aborted ? Boolean.TRUE : null, phase,
                kind == AssistantBlockKind.TOOL ? null : text.toString(), toolCall, provenance);
        }
    }

    private final Map<String, Entry> entries = new LinkedHashMap<>();
    private final Set<String> abortedIds = new HashSet<>();

    public void apply(SessionEvent event) {
        if (event instanceof AssistantBlockEvent block) {
            applyBlock(block);
        } else if (event instanceof AssistantBlockPreview preview) {
            applyPreview(preview);
        }
    }

    public void applyBlock(AssistantBlockEvent event) {
        if (event == null || event.blockId() == null || event.blockId().isBlank() || event.kind() == null) {
            return;
        }
        if (abortedIds.contains(event.blockId())) {
            return;
        }
        Entry current = entries.get(event.blockId());
        if (current != null && current.revision >= event.revision()) {
            return;
        }
        if (current != null && current.settled && !event.settled() && !event.isAborted()) {
            return;
        }
        Entry target = current == null ? new Entry(event.blockId(), event.ordinal(), event.kind()) : current;
        target.revision = event.revision();
        if (event.phase() != null) {
            target.phase = event.phase();
        }
        if (event.isAborted()) {
            target.aborted = true;
            target.settled = false;
            abortedIds.add(event.blockId());
            entries.put(event.blockId(), target);
            return;
        }
        if (event.kind() == AssistantBlockKind.TOOL) {
            target.toolCall = event.toolCall();
        } else if (event.settled() || event.text() != null) {
            target.text.setLength(0);
            target.text.append(event.text() == null ? "" : event.text());
        } else if (event.delta() != null) {
            target.text.append(event.delta());
        }
        target.settled = event.settled();
        entries.put(event.blockId(), target);
    }

    public void applyPreview(AssistantBlockPreview preview) {
        if (preview == null || preview.blockId() == null || preview.blockId().isBlank() || preview.kind() == null
            || abortedIds.contains(preview.blockId())) {
            return;
        }
        Entry current = entries.get(preview.blockId());
        if (current != null && (current.settled || current.revision >= preview.revision())) {
            return;
        }
        if (preview.isReset()) {
            if (current != null) {
                current.revision = preview.revision();
                current.text.setLength(0);
                current.toolCall = null;
            }
            return;
        }
        Entry target = current == null ? new Entry(preview.blockId(), preview.ordinal(), preview.kind()) : current;
        target.revision = preview.revision();
        if (preview.phase() != null) {
            target.phase = preview.phase();
        }
        if (preview.kind() == AssistantBlockKind.TOOL) {
            target.toolCall = preview.toolCall();
        } else if (preview.delta() != null) {
            target.text.append(preview.delta());
        }
        entries.put(preview.blockId(), target);
    }

    public void applySnapshot(List<AssistantBlock> snapshot) {
        if (snapshot == null || snapshot.isEmpty()) {
            return;
        }
        for (AssistantBlock block : snapshot) {
            if (block == null || block.isAborted() || abortedIds.contains(block.blockId())) {
                continue;
            }
            Entry current = entries.get(block.blockId());
            if (current != null && (current.settled || current.revision >= block.revision())) {
                continue;
            }
            Entry target = current == null ? new Entry(block.blockId(), block.ordinal(), block.kind()) : current;
            target.revision = block.revision();
            target.settled = block.settled();
            target.phase = block.phase();
            target.provenance = block.provenance() == null ? AssistantBlock.PROVENANCE_STREAMED : block.provenance();
            if (block.kind() == AssistantBlockKind.TOOL) {
                target.toolCall = block.toolCall();
            } else {
                target.text.setLength(0);
                target.text.append(block.text() == null ? "" : block.text());
            }
            entries.put(block.blockId(), target);
        }
    }

    /** 返回未作废的活跃块，按 {@code (ordinal, blockId)} 升序排列。 */
    public List<AssistantBlock> activeBlocks() {
        return entries.values().stream().filter(entry -> !entry.aborted)
            .filter(entry -> entry.kind == AssistantBlockKind.TOOL ? entry.toolCall != null
                : entry.settled || !entry.text.isEmpty())
            .sorted(Comparator.comparingInt((Entry e) -> e.ordinal).thenComparing(e -> e.blockId)).map(Entry::snapshot)
            .toList();
    }

    /** 返回所有最终正文块按序拼接结果。 */
    public String finalText() {
        StringBuilder builder = new StringBuilder();
        for (AssistantBlock block : activeBlocks()) {
            if (block.isFinalText() && block.text() != null) {
                builder.append(block.text());
            }
        }
        return builder.toString();
    }

    /** 返回所有正文块（含中间过程说明）按序拼接结果。 */
    public String allText() {
        StringBuilder builder = new StringBuilder();
        for (AssistantBlock block : activeBlocks()) {
            if (block.kind() == AssistantBlockKind.TEXT && block.text() != null) {
                builder.append(block.text());
            }
        }
        return builder.toString();
    }

    /** 从事件流中按块归约得到活跃块列表。 */
    public static List<AssistantBlock> reconstructFromEvents(String runId, List<EventEnvelope> runEvents) {
        if (runEvents == null || runEvents.isEmpty()) {
            return List.of();
        }
        AssistantBlockReducer reducer = new AssistantBlockReducer();
        for (EventEnvelope envelope : runEvents) {
            reducer.apply(envelope.payload());
        }
        return reducer.activeBlocks();
    }
}
