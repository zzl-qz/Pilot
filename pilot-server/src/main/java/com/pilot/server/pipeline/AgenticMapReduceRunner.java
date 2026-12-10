package com.pilot.server.pipeline;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.function.BooleanSupplier;

import org.springframework.stereotype.Service;

import com.pilot.core.message.Message;
import com.pilot.core.model.ModelClient;
import com.pilot.core.model.ModelResponse;
import com.pilot.kit.util.Checks;
import com.pilot.kit.wire.Jsons;

import tools.jackson.databind.JsonNode;

import lombok.extern.slf4j.Slf4j;

/**
 * Agentic MapReduce 编排引擎：
 * <ol>
 *   <li><b>Select</b>：使用确定性可复用选择器（{@link DeterministicSelectorEngine}）产出有限候选集；</li>
 *   <li><b>Map</b>：把候选集按 {@code shardSize} 分片，派发多个干净上下文并行子 Agent 独立分析（不受交互式 6 次派生上限限制）；</li>
 *   <li><b>Reduce</b>：先做确定性主键去重，再由独立 Reducer Agent 聚合跨分片根因并按严重度排序输出精炼报告。</li>
 * </ol>
 */
@Service
@Slf4j
public class AgenticMapReduceRunner {
    private static final int DEFAULT_SHARD_SIZE = 6;
    private static final int MAX_SHARDS = 16;
    private static final int MAX_PARALLEL_MAPPERS = 4;

    private static final String MAPPER_SYSTEM_PROMPT = """
        你是 Agentic MapReduce 的并行分片分析子 Agent（干净上下文，只分析分配给你的候选代码片段）。
        严格基于给定候选片段输出一个合法 JSON 数组（不要包裹 Markdown 代码块，不要编造未见代码）：
        [
          {
            "file": "相对路径",
            "line": 12,
            "severity": "HIGH|MEDIUM|LOW",
            "category": "问题或迁移分类",
            "summary": "简明结论（1-2句）",
            "fix": "具体修复或迁移建议"
          }
        ]
        若本分片所有候选均为误报/安全，返回空数组 []。
        """;

    private static final String REDUCER_SYSTEM_PROMPT = """
        你是 Agentic MapReduce 的汇总去重 Reducer Agent。
        你会收到来自多个并行 Map 分片的结构化发现列表。请：
        1. 合并相同根因或重复文件的发现（保留最完整的一条并标注影响范围）；
        2. 按 HIGH -> MEDIUM -> LOW 严重度排序；
        3. 输出精炼、可直接执行的 Markdown 报告（总览统计 + 分级清单 + 统一迁移/修复建议），禁止倾倒原始源码。
        """;

    public record MapReduceRequest(Path workspace, SelectorDefinition selector, String mapPrompt, String reducePrompt,
        int shardSize, ModelClient workerModel, BooleanSupplier cancelled) {
    }

    public record Finding(String file, int line, String severity, String category, String summary, String fix) {
        String dedupKey() {
            return (file + ":" + line + ":" + category + ":" + summary).toLowerCase(Locale.ROOT);
        }
    }

    public record MapReduceReport(String selectorName, String selectorVersion, String engineUsed, String engineNote,
        int totalCandidates, int shardCount, int rawFindings, List<Finding> deduplicatedFindings,
        String reducedReport) {
    }

    private final DeterministicSelectorEngine selectorEngine;

    public AgenticMapReduceRunner(DeterministicSelectorEngine selectorEngine) {
        this.selectorEngine =
            Checks.isNotNull(selectorEngine, () -> new IllegalArgumentException("selectorEngine 不能为空"));
    }

    public MapReduceReport execute(MapReduceRequest request) {
        Checks.isNotNull(request, () -> new IllegalArgumentException("MapReduceRequest 不能为空"));
        Checks.isNotNull(request.workerModel(), () -> new IllegalArgumentException("workerModel 不能为空"));
        BooleanSupplier cancelled = request.cancelled() == null ? () -> false : request.cancelled();

        DeterministicSelectorEngine.SelectionResult selection =
            selectorEngine.select(request.workspace(), request.selector());
        if (selection.candidates().isEmpty()) {
            String emptySummary =
                "## Agentic MapReduce 结果（`" + selection.selectorName() + "` v" + selection.selectorVersion()
                    + "）\n未匹配到任何候选目标（扫描文件 " + selection.scannedFiles() + " 个，引擎：" + selection.engineUsed() + "）。"
                    + (selection.engineNote().isBlank() ? "" : "\n> " + selection.engineNote());
            return new MapReduceReport(selection.selectorName(), selection.selectorVersion(), selection.engineUsed(),
                selection.engineNote(), 0, 0, 0, List.of(), emptySummary);
        }

        int shardSize = request.shardSize() <= 0 ? DEFAULT_SHARD_SIZE : Math.min(request.shardSize(), 20);
        List<List<DeterministicSelectorEngine.Candidate>> shards = partition(selection.candidates(), shardSize);
        List<Finding> allFindings = runParallelMap(shards, request.mapPrompt(), request.workerModel(), cancelled);
        List<Finding> deduplicated = deduplicate(allFindings);
        String reduced = runReducer(selection, shards.size(), deduplicated, request.reducePrompt(),
            request.workerModel(), cancelled);

        return new MapReduceReport(selection.selectorName(), selection.selectorVersion(), selection.engineUsed(),
            selection.engineNote(), selection.candidates().size(), shards.size(), allFindings.size(), deduplicated,
            reduced);
    }

    private List<Finding> runParallelMap(List<List<DeterministicSelectorEngine.Candidate>> shards, String mapPrompt,
        ModelClient model, BooleanSupplier cancelled) {
        Semaphore slots = new Semaphore(MAX_PARALLEL_MAPPERS);
        List<Finding> collected = new ArrayList<>();
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<List<Finding>>> futures = new ArrayList<>();
            for (int i = 0; i < shards.size(); i++) {
                final int shardIndex = i + 1;
                final List<DeterministicSelectorEngine.Candidate> shard = shards.get(i);
                Callable<List<Finding>> task = () -> {
                    if (cancelled.getAsBoolean()) {
                        return List.of();
                    }
                    slots.acquire();
                    try {
                        return analyzeShard(shardIndex, shards.size(), shard, mapPrompt, model);
                    } finally {
                        slots.release();
                    }
                };
                futures.add(pool.submit(task));
            }
            for (Future<List<Finding>> future : futures) {
                try {
                    collected.addAll(future.get());
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                } catch (ExecutionException e) {
                    log.warn("Map 分片执行失败: {}", e.getMessage());
                }
            }
        }
        return collected;
    }

    private List<Finding> analyzeShard(int shardIndex, int totalShards,
        List<DeterministicSelectorEngine.Candidate> shard, String mapPrompt, ModelClient model) {
        StringBuilder user = new StringBuilder();
        user.append("分析目标：").append(mapPrompt == null || mapPrompt.isBlank() ? "审查候选代码中的风险或待迁移点" : mapPrompt.strip())
            .append("\n分片：").append(shardIndex).append('/').append(totalShards).append("\n\n");
        for (DeterministicSelectorEngine.Candidate cand : shard) {
            user.append("### ").append(cand.location());
            if (!cand.symbol().isEmpty()) {
                user.append(" [").append(cand.nodeType()).append(' ').append(cand.symbol()).append(']');
            }
            user.append("\n```\n").append(cand.snippet()).append("\n```\n\n");
        }
        ModelResponse response =
            model.chat(List.of(Message.system(MAPPER_SYSTEM_PROMPT), Message.user(user.toString())), List.of());
        return parseFindings(response == null ? "" : response.content(), shard);
    }

    private String runReducer(DeterministicSelectorEngine.SelectionResult selection, int shardCount,
        List<Finding> deduplicated, String reducePrompt, ModelClient model, BooleanSupplier cancelled) {
        if (deduplicated.isEmpty()) {
            return "## Agentic MapReduce 汇总（`" + selection.selectorName() + "` v" + selection.selectorVersion()
                + "）\n- 引擎：" + selection.engineUsed() + "（候选 " + selection.candidates().size() + " 处 / " + shardCount
                + " 分片）\n- 结论：经并行分片复核，未发现需要处理的有效问题。";
        }
        if (cancelled.getAsBoolean()) {
            return fallbackReducedMarkdown(selection, shardCount, deduplicated);
        }
        StringBuilder reducerInput = new StringBuilder();
        reducerInput.append("选择器：").append(selection.selectorName()).append(" v").append(selection.selectorVersion())
            .append("（引擎：").append(selection.engineUsed()).append("，候选 ").append(selection.candidates().size())
            .append(" 处，并行分片 ").append(shardCount).append(" 个）\n");
        if (reducePrompt != null && !reducePrompt.isBlank()) {
            reducerInput.append("汇总要求：").append(reducePrompt.strip()).append('\n');
        }
        reducerInput.append("\n去重后的分片发现（JSON）：\n").append(Jsons.mapper().writeValueAsString(deduplicated));
        try {
            ModelResponse reduced = model
                .chat(List.of(Message.system(REDUCER_SYSTEM_PROMPT), Message.user(reducerInput.toString())), List.of());
            if (reduced != null && reduced.content() != null && !reduced.content().isBlank()) {
                String header = "## Agentic MapReduce 汇总（`" + selection.selectorName() + "` v"
                    + selection.selectorVersion() + " · 候选 " + selection.candidates().size() + " / 分片 " + shardCount
                    + " / 去重后 " + deduplicated.size() + " 项）\n"
                    + (selection.engineNote().isBlank() ? "" : "> " + selection.engineNote() + "\n") + "\n";
                return header + reduced.content().strip();
            }
        } catch (RuntimeException e) {
            log.warn("Reducer Agent 调用失败，回退确定性汇总: {}", e.getMessage());
        }
        return fallbackReducedMarkdown(selection, shardCount, deduplicated);
    }

    private static List<Finding> parseFindings(String raw, List<DeterministicSelectorEngine.Candidate> shard) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        String trimmed = raw.strip();
        int start = trimmed.indexOf('[');
        int end = trimmed.lastIndexOf(']');
        if (start >= 0 && end > start) {
            try {
                JsonNode array = Jsons.readTree(trimmed.substring(start, end + 1));
                if (array != null && array.isArray()) {
                    List<Finding> out = new ArrayList<>();
                    for (JsonNode item : array) {
                        String summary = item.path("summary").asString("").strip();
                        if (summary.isEmpty()) {
                            continue;
                        }
                        out.add(
                            new Finding(item.path("file").asString(shard.getFirst().file()).strip().replace('\\', '/'),
                                item.path("line").asInt(shard.getFirst().startLine()),
                                normalizeSeverity(item.path("severity").asString("MEDIUM")),
                                item.path("category").asString("general").strip(), summary,
                                item.path("fix").asString("").strip()));
                    }
                    return out;
                }
            } catch (RuntimeException e) {
                log.debug("解析 Map 分片 JSON 失败，退化为单条摘要: {}", e.getMessage());
            }
        }
        if (trimmed.equals("[]") || trimmed.toLowerCase(Locale.ROOT).contains("无问题")) {
            return List.of();
        }
        return List.of(new Finding(shard.getFirst().file(), shard.getFirst().startLine(), "MEDIUM", "shard_note",
            trimmed.length() > 300 ? trimmed.substring(0, 300) + "…" : trimmed, ""));
    }

    private static List<Finding> deduplicate(List<Finding> raw) {
        Map<String, Finding> unique = new LinkedHashMap<>();
        for (Finding item : raw) {
            unique.putIfAbsent(item.dedupKey(), item);
        }
        return List.copyOf(unique.values());
    }

    private static List<List<DeterministicSelectorEngine.Candidate>>
        partition(List<DeterministicSelectorEngine.Candidate> candidates, int shardSize) {
        List<List<DeterministicSelectorEngine.Candidate>> shards = new ArrayList<>();
        for (int i = 0; i < candidates.size() && shards.size() < MAX_SHARDS; i += shardSize) {
            shards.add(candidates.subList(i, Math.min(candidates.size(), i + shardSize)));
        }
        return shards;
    }

    private static String normalizeSeverity(String raw) {
        String upper = raw == null ? "MEDIUM" : raw.strip().toUpperCase(Locale.ROOT);
        return Set.of("HIGH", "MEDIUM", "LOW").contains(upper) ? upper : "MEDIUM";
    }

    private static String fallbackReducedMarkdown(DeterministicSelectorEngine.SelectionResult selection, int shardCount,
        List<Finding> items) {
        StringBuilder out = new StringBuilder();
        out.append("## Agentic MapReduce 汇总（`").append(selection.selectorName()).append("` v")
            .append(selection.selectorVersion()).append(" · 候选 ").append(selection.candidates().size()).append(" / 分片 ")
            .append(shardCount).append(" / 去重后 ").append(items.size()).append(" 项）\n");
        if (!selection.engineNote().isBlank()) {
            out.append("> ").append(selection.engineNote()).append('\n');
        }
        for (Finding f : items) {
            out.append("- [").append(f.severity()).append("] `").append(f.file()).append(':').append(f.line())
                .append("` (").append(f.category()).append(")：").append(f.summary());
            if (!f.fix().isEmpty()) {
                out.append(" → 建议：").append(f.fix());
            }
            out.append('\n');
        }
        return out.toString().strip();
    }
}
