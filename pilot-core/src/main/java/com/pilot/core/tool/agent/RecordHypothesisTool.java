package com.pilot.core.tool.agent;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import com.pilot.core.message.ToolNames;
import com.pilot.core.tool.BoundTool;
import com.pilot.kit.schema.Param;
import com.pilot.kit.tool.ToolMeta;

/**
 * `/boost` 深度推理对照假设与证伪账本工具：
 * 记录并行/对抗验证的假设条目、证伪条件与文件/命令证据，并回调上层事件发布器。
 */
@ToolMeta(name = RecordHypothesisTool.NAME,
    description = "在 /boost 深度推理中登记或更新对照假设、证伪条件与可核验的代码/命令证据（OPEN / TESTING / CONFIRMED / REFUTED）。", readOnly = true)
public final class RecordHypothesisTool extends BoundTool.ReadOnly<RecordHypothesisTool.Args> {
    public static final String NAME = ToolNames.RECORD_HYPOTHESIS;
    private static final Set<String> VALID_STATUSES = Set.of("OPEN", "TESTING", "CONFIRMED", "REFUTED");

    public record Args(@Param(desc = "假设编号（例如 H1 / H2；留空自动分配）", required = false) String hypothesisId,
        @Param(desc = "假设标题或核心论断") String title,
        @Param(desc = "状态：OPEN / TESTING / CONFIRMED / REFUTED", required = false) String status,
        @Param(desc = "如何证伪该假设的明确标准", required = false) String falsificationCriteria,
        @Param(desc = "已核验的事实证据（文件:行号、测试/命令输出或日志）", required = false) String evidence,
        @Param(desc = "验证轮次（默认 1）", required = false) Integer round) {
    }

    public record Entry(String hypothesisId, String title, String status, String falsificationCriteria, String evidence,
        int round) {
    }

    private final Consumer<Entry> sink;
    private final Map<String, Entry> ledger = new ConcurrentHashMap<>();
    private final AtomicInteger sequence = new AtomicInteger();

    public RecordHypothesisTool(Consumer<Entry> sink) {
        super(Args.class);
        this.sink = sink;
    }

    @Override
    public String execute(Args args) {
        String title = args.title() == null ? "" : args.title().strip();
        if (title.isBlank()) {
            return "ERROR: title 不能为空，请写清需要验证的假设论断。";
        }
        String id = args.hypothesisId() == null || args.hypothesisId().isBlank() ? "H" + sequence.incrementAndGet()
            : args.hypothesisId().strip();
        String rawStatus =
            args.status() == null || args.status().isBlank() ? "OPEN" : args.status().strip().toUpperCase(Locale.ROOT);
        String status = VALID_STATUSES.contains(rawStatus) ? rawStatus : "OPEN";
        String criteria = args.falsificationCriteria() == null ? "" : args.falsificationCriteria().strip();
        String evidence = args.evidence() == null ? "" : args.evidence().strip();
        int round = args.round() == null || args.round() < 1 ? 1 : args.round();
        if (("CONFIRMED".equals(status) || "REFUTED".equals(status)) && evidence.isBlank()) {
            return "ERROR: 将假设标为 " + status + " 时必须提供可核验的 evidence（文件:行号或命令证据）。";
        }
        Entry entry = new Entry(id, title, status, criteria, evidence, round);
        ledger.put(id, entry);
        if (sink != null) {
            sink.accept(entry);
        }
        return "已登记假设 " + id + " [" + status + "]：" + title + "（当前账本共 " + ledger.size() + " 条假设）";
    }

    public List<Entry> snapshot() {
        return new ArrayList<>(ledger.values());
    }
}
