package com.pilot.core.block.assembly;

import com.pilot.core.block.AssistantBlock;
import com.pilot.core.block.AssistantBlockKind;
import com.pilot.core.block.AssistantBlockPhase;
import com.pilot.core.block.AssistantBlockToolCall;
import com.pilot.core.event.AssistantBlockEvent;
import com.pilot.core.event.AssistantBlockPreview;
import com.pilot.core.event.EventEnvelope;
import com.pilot.core.event.SessionEvent;
import com.pilot.kit.util.Copies;

import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 幂等块归约器：消费持久化块事件、实时预览块与重连快照
 * <p>
 * 任意分片、重复投递或重连对齐下，均按 {@code (blockId, revision)} 幂等收敛到同一块序列。
 */
public class AssistantBlockReducer {

    private final Map<String, Entry> entries = new LinkedHashMap<>(); // 按 blockId 索引的当前归约状态表
    private final Set<String> abortedIds = new HashSet<>(); // 已进入终态作废黑名单的 blockId 集合

    /**
     * 单个助手块在归约过程中的可变聚合状态
     */
    private static class Entry {

        private final String blockId; // 块唯一标识
        private final int ordinal; // 块顺序号
        private final AssistantBlockKind kind; // 块类型
        private final StringBuilder text = new StringBuilder(); // 累计正文或推理文本
        private int revision; // 已接受的最大修订号
        private boolean settled; // 是否已定稿
        private boolean aborted; // 是否已作废
        private AssistantBlockPhase phase; // 正文阶段（过程说明或最终结论）
        private AssistantBlockToolCall toolCall; // 工具调用块载荷
        private String provenance = AssistantBlock.PROVENANCE_STREAMED; // 块来源标记

        // 初始化单个块的归约条目
        Entry(String blockId, int ordinal, AssistantBlockKind kind) {
            this.blockId = blockId;
            this.ordinal = ordinal;
            this.kind = kind;
        }

        // 导出当前条目的不可变块快照（工具块不携带 text 字段）
        AssistantBlock snapshot() {
            return new AssistantBlock(blockId, ordinal, kind, revision, settled, aborted ? Boolean.TRUE : null, phase,
                    kind == AssistantBlockKind.TOOL ? null : text.toString(), toolCall, provenance);
        }
    }

    /**
     * 分发单条会话事件到块事件或预览归约入口
     */
    public void apply(SessionEvent event) {
        if (event instanceof AssistantBlockEvent block) {
            applyBlock(block);
        } else if (event instanceof AssistantBlockPreview preview) {
            applyPreview(preview);
        }
    }

    /**
     * 归约持久化块事件（含定稿与作废）
     */
    public void applyBlock(AssistantBlockEvent event) {
        // 忽略缺字段的脏事件，以及已经进入作废黑名单的旧 blockId
        if (event == null || event.blockId() == null || event.blockId().isBlank() || event.kind() == null) {
            return;
        }
        if (abortedIds.contains(event.blockId())) {
            return;
        }

        // 幂等防倒退：版本号不够新，或者已定稿后又来了非定稿旧事件，直接丢弃
        Entry current = entries.get(event.blockId());
        if (current != null && current.revision >= event.revision()) {
            return;
        }
        if (current != null && current.settled && !event.settled() && !event.isAborted()) {
            return;
        }

        // 创建或更新条目头部版本与阶段
        Entry target = current == null ? new Entry(event.blockId(), event.ordinal(), event.kind()) : current;
        target.revision = event.revision();
        if (event.phase() != null) {
            target.phase = event.phase();
        }

        // 作废事件一锤定音：打上作废标记并拉入黑名单，后续该 blockId 的迟到事件全拒收
        if (event.isAborted()) {
            target.aborted = true;
            target.settled = false;
            abortedIds.add(event.blockId());
            entries.put(event.blockId(), target);
            return;
        }

        // 按块类型合并内容：定稿或全量文本直接覆盖，否则按增量追加
        if (event.kind() == AssistantBlockKind.TOOL) {
            target.toolCall = event.toolCall();
        } else if (event.settled() || event.text() != null) {
            target.text.setLength(0);
            target.text.append(Copies.text(event.text()));
        } else if (event.delta() != null) {
            target.text.append(event.delta());
        }
        target.settled = event.settled();
        entries.put(event.blockId(), target);
    }

    /**
     * 归约实时预览增量或重置帧
     */
    public void applyPreview(AssistantBlockPreview preview) {
        // 过滤无效预览与已作废块
        if (preview == null || preview.blockId() == null || preview.blockId().isBlank() || preview.kind() == null
                || abortedIds.contains(preview.blockId())) {
            return;
        }

        // 已经定稿或收到过更新版本的块，不再吃迟到的实时预览帧
        Entry current = entries.get(preview.blockId());
        if (current != null && (current.settled || current.revision >= preview.revision())) {
            return;
        }

        // 收到重置帧时清空已有草稿内容，等待后面重发
        if (preview.isReset()) {
            if (current != null) {
                current.revision = preview.revision();
                current.text.setLength(0);
                current.toolCall = null;
            }
            return;
        }

        // 正常追加预览增量或更新工具卡片状态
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

    /**
     * 归约断线重连时下发的活跃块快照
     */
    public void applySnapshot(List<AssistantBlock> snapshot) {
        if (snapshot == null || snapshot.isEmpty()) {
            return;
        }

        // 逐块合并重连快照：只接受比本地更新、且未定稿未作废的块，防旧快照把新流覆盖回去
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
                target.text.append(Copies.text(block.text()));
            }
            entries.put(block.blockId(), target);
        }
    }

    /**
     * 返回未作废的活跃块，按 {@code (ordinal, blockId)} 升序排列
     */
    public List<AssistantBlock> activeBlocks() {
        return entries.values().stream()
                .filter(entry -> !entry.aborted)
                .filter(entry -> entry.kind == AssistantBlockKind.TOOL
                        ? entry.toolCall != null
                        : entry.settled || !entry.text.isEmpty())
                .sorted(Comparator.comparingInt((Entry entry) -> entry.ordinal).thenComparing(entry -> entry.blockId))
                .map(Entry::snapshot)
                .toList();
    }

    /**
     * 返回所有最终正文块按序拼接结果
     */
    public String finalText() {
        StringBuilder builder = new StringBuilder();
        for (AssistantBlock block : activeBlocks()) {
            if (block.isFinalText() && block.text() != null) {
                builder.append(block.text());
            }
        }
        return builder.toString();
    }

    /**
     * 返回所有正文块（含中间过程说明）按序拼接结果
     */
    public String allText() {
        StringBuilder builder = new StringBuilder();
        for (AssistantBlock block : activeBlocks()) {
            if (block.kind() == AssistantBlockKind.TEXT && block.text() != null) {
                builder.append(block.text());
            }
        }
        return builder.toString();
    }

    /**
     * 从事件流中按块归约得到活跃块列表
     */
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
