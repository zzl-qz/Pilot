package com.pilot.server.pipeline;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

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
    private static final long CANCEL_POLL_MILLIS = 150L;
    private static final Pattern THINK_BLOCK = Pattern.compile("(?is)<think>.*?</think>");
    private static final Pattern FENCED_BLOCK = Pattern.compile("(?is)```(?:json)?\\s*(.*?)\\s*```");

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
        int totalCandidates, int shardCount, int rawFindings, List<Finding> deduplicatedFindings, String reducedReport,
        int failedShards, int droppedCandidates) {
    }

    private record MapContext(int totalShards, String mapPrompt, ModelClient model, Semaphore slots,
        BooleanSupplier cancelled) {
    }

    private record ShardOutcome(List<Finding> findings, boolean failed) {
        static ShardOutcome ok(List<Finding> findings) {
            return new ShardOutcome(findings, false);
        }

        static ShardOutcome failedOutcome() {
            return new ShardOutcome(List.of(), true);
        }
    }

    private record MapExecution(List<Finding> findings, int failedShards) {
    }

    private record ReduceContext(DeterministicSelectorEngine.SelectionResult selection, int shardCount,
        int failedShards, int droppedCandidates, List<Finding> deduplicated) {
    }

    private record JsonExtraction(List<Finding> findings, boolean parsed) {
        static final JsonExtraction NONE = new JsonExtraction(List.of(), false);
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
                selection.engineNote(), 0, 0, 0, List.of(), emptySummary, 0, 0);
        }

        int shardSize = request.shardSize() <= 0 ? DEFAULT_SHARD_SIZE : Math.min(request.shardSize(), 20);
        List<List<DeterministicSelectorEngine.Candidate>> shards = partition(selection.candidates(), shardSize);
        int shardedCandidates = shards.stream().mapToInt(List::size).sum();
        int droppedCandidates = Math.max(0, selection.candidates().size() - shardedCandidates);

        MapExecution mapped = runParallelMap(shards, request.mapPrompt(), request.workerModel(), cancelled);
        List<Finding> deduplicated = deduplicate(mapped.findings());
        ReduceContext reduceCtx =
            new ReduceContext(selection, shards.size(), mapped.failedShards(), droppedCandidates, deduplicated);
        String reduced = runReducer(reduceCtx, request.reducePrompt(), request.workerModel(), cancelled);

        return new MapReduceReport(selection.selectorName(), selection.selectorVersion(), selection.engineUsed(),
            selection.engineNote(), selection.candidates().size(), shards.size(), mapped.findings().size(),
            deduplicated, reduced, mapped.failedShards(), droppedCandidates);
    }

    private MapExecution runParallelMap(List<List<DeterministicSelectorEngine.Candidate>> shards, String mapPrompt,
        ModelClient model, BooleanSupplier cancelled) {
        Semaphore slots = new Semaphore(MAX_PARALLEL_MAPPERS);
        MapContext ctx = new MapContext(shards.size(), mapPrompt, model, slots, cancelled);
        List<Finding> collected = new ArrayList<>();
        int failedShards = 0;
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<ShardOutcome>> futures = new ArrayList<>(shards.size());
            for (int i = 0; i < shards.size(); i++) {
                final int shardIndex = i + 1;
                final List<DeterministicSelectorEngine.Candidate> shard = shards.get(i);
                Callable<ShardOutcome> task = () -> executeShard(shardIndex, shard, ctx);
                futures.add(pool.submit(task));
            }
            for (int i = 0; i < futures.size(); i++) {
                if (cancelled.getAsBoolean()) {
                    cancelRemaining(futures, i);
                    failedShards += futures.size() - i;
                    break;
                }
                Future<ShardOutcome> future = futures.get(i);
                try {
                    ShardOutcome outcome = awaitShard(future, cancelled);
                    if (outcome == null) {
                        cancelRemaining(futures, i);
                        failedShards += futures.size() - i;
                        break;
                    }
                    if (outcome.failed()) {
                        failedShards++;
                    } else {
                        collected.addAll(outcome.findings());
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    cancelRemaining(futures, i);
                    failedShards += futures.size() - i;
                    break;
                } catch (CancellationException e) {
                    log.debug("Map 分片被取消: {}", e.getMessage());
                    failedShards++;
                } catch (ExecutionException e) {
                    log.warn("Map 分片执行失败: {}", e.getMessage());
                    failedShards++;
                }
            }
        }
        return new MapExecution(collected, failedShards);
    }

    private ShardOutcome executeShard(int shardIndex, List<DeterministicSelectorEngine.Candidate> shard,
        MapContext ctx) {
        if (ctx.cancelled().getAsBoolean()) {
            return ShardOutcome.failedOutcome();
        }
        boolean acquired = false;
        try {
            ctx.slots().acquire();
            acquired = true;
            if (ctx.cancelled().getAsBoolean()) {
                return ShardOutcome.failedOutcome();
            }
            return analyzeShard(shardIndex, ctx.totalShards(), shard, ctx.mapPrompt(), ctx.model());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return ShardOutcome.failedOutcome();
        } finally {
            if (acquired) {
                ctx.slots().release();
            }
        }
    }

    private static ShardOutcome awaitShard(Future<ShardOutcome> future, BooleanSupplier cancelled)
        throws InterruptedException, ExecutionException {
        while (true) {
            if (cancelled.getAsBoolean()) {
                return null;
            }
            try {
                return future.get(CANCEL_POLL_MILLIS, TimeUnit.MILLISECONDS);
            } catch (TimeoutException timeout) {
                log.trace("等待 Map 分片结果中，继续检查取消状态: {}", timeout.getClass().getSimpleName());
            }
        }
    }

    private static void cancelRemaining(List<Future<ShardOutcome>> futures, int fromIndex) {
        for (int j = fromIndex; j < futures.size(); j++) {
            futures.get(j).cancel(true);
        }
    }

    private ShardOutcome analyzeShard(int shardIndex, int totalShards,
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
        if (response == null) {
            return ShardOutcome.failedOutcome();
        }
        return ShardOutcome.ok(parseFindings(response.content(), shard));
    }

    private String runReducer(ReduceContext ctx, String reducePrompt, ModelClient model, BooleanSupplier cancelled) {
        DeterministicSelectorEngine.SelectionResult selection = ctx.selection();
        String warnings = buildCoverageWarnings(ctx);
        if (ctx.deduplicated().isEmpty()) {
            return formatEmptyFindingsReport(ctx, warnings);
        }
        if (cancelled.getAsBoolean()) {
            return fallbackReducedMarkdown(ctx, warnings);
        }
        StringBuilder reducerInput = new StringBuilder();
        reducerInput.append("选择器：").append(selection.selectorName()).append(" v").append(selection.selectorVersion())
            .append("（引擎：").append(selection.engineUsed()).append("，候选 ").append(selection.candidates().size())
            .append(" 处，并行分片 ").append(ctx.shardCount()).append(" 个");
        if (ctx.failedShards() > 0) {
            reducerInput.append("，失败/取消分片 ").append(ctx.failedShards()).append(" 个");
        }
        if (ctx.droppedCandidates() > 0) {
            reducerInput.append("，超上限未覆盖候选 ").append(ctx.droppedCandidates()).append(" 处");
        }
        reducerInput.append("）\n");
        if (reducePrompt != null && !reducePrompt.isBlank()) {
            reducerInput.append("汇总要求：").append(reducePrompt.strip()).append('\n');
        }
        reducerInput.append("\n去重后的分片发现（JSON）：\n").append(Jsons.mapper().writeValueAsString(ctx.deduplicated()));
        try {
            ModelResponse reduced = model
                .chat(List.of(Message.system(REDUCER_SYSTEM_PROMPT), Message.user(reducerInput.toString())), List.of());
            if (reduced != null && reduced.content() != null && !reduced.content().isBlank()) {
                StringBuilder header = new StringBuilder();
                header.append("## Agentic MapReduce 汇总（`").append(selection.selectorName()).append("` v")
                    .append(selection.selectorVersion()).append(" · 候选 ").append(selection.candidates().size())
                    .append(" / 分片 ").append(ctx.shardCount()).append(" / 去重后 ").append(ctx.deduplicated().size())
                    .append(" 项）\n");
                if (!selection.engineNote().isBlank()) {
                    header.append("> ").append(selection.engineNote()).append('\n');
                }
                header.append(warnings).append('\n');
                return header + reduced.content().strip();
            }
        } catch (RuntimeException e) {
            log.warn("Reducer Agent 调用失败，回退确定性汇总: {}", e.getMessage());
        }
        return fallbackReducedMarkdown(ctx, warnings);
    }

    private static String formatEmptyFindingsReport(ReduceContext ctx, String warnings) {
        DeterministicSelectorEngine.SelectionResult selection = ctx.selection();
        StringBuilder out = new StringBuilder();
        out.append("## Agentic MapReduce 汇总（`").append(selection.selectorName()).append("` v")
            .append(selection.selectorVersion()).append("）\n- 引擎：").append(selection.engineUsed()).append("（候选 ")
            .append(selection.candidates().size()).append(" 处 / ").append(ctx.shardCount()).append(" 分片）\n");
        if (!selection.engineNote().isBlank()) {
            out.append("> ").append(selection.engineNote()).append('\n');
        }
        out.append(warnings);
        if (ctx.failedShards() > 0) {
            out.append("- 结论：本次分析未完整完成（失败/取消分片 ").append(ctx.failedShards()).append('/').append(ctx.shardCount())
                .append(" 个），存在未复核分片，不能判定无问题或全部通过。");
        } else if (ctx.droppedCandidates() > 0) {
            out.append("- 结论：已执行的分片未发现需要处理的有效问题，但仍有 ").append(ctx.droppedCandidates())
                .append(" 处候选因超出分片上限未纳入分析，不可视为全量通过。");
        } else {
            out.append("- 结论：经并行分片复核，未发现需要处理的有效问题。");
        }
        return out.toString().strip();
    }

    private static String buildCoverageWarnings(ReduceContext ctx) {
        StringBuilder out = new StringBuilder();
        if (ctx.failedShards() > 0) {
            out.append("> ⚠️ 警告：共 ").append(ctx.failedShards()).append('/').append(ctx.shardCount())
                .append(" 个并行 Map 分片执行失败或被取消，结果不完整，不可视为全部通过。\n");
        }
        if (ctx.droppedCandidates() > 0) {
            out.append("> ⚠️ 警告：受最大分片上限（").append(MAX_SHARDS).append("）限制，另有 ").append(ctx.droppedCandidates())
                .append(" 处候选未纳入本轮 Map 分析（可增大 shard_size 或收窄选择器范围）。\n");
        }
        if (ctx.selection().truncated()) {
            out.append("> ⚠️ 提示：选择器命中候选已达上限并被截断。\n");
        }
        return out.toString();
    }

    static List<Finding> parseFindings(String raw, List<DeterministicSelectorEngine.Candidate> shard) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        String cleaned = THINK_BLOCK.matcher(raw).replaceAll("").strip();
        if (cleaned.isEmpty()) {
            return List.of();
        }
        JsonExtraction fenced = extractFromFencedBlocks(cleaned, shard);
        if (fenced.parsed()) {
            return fenced.findings();
        }
        JsonExtraction scanned = extractFromBalancedJson(cleaned, shard);
        if (scanned.parsed()) {
            return scanned.findings();
        }
        String lower = cleaned.toLowerCase(Locale.ROOT);
        if ("[]".equals(cleaned) || lower.contains("无问题") || lower.contains("no issues")) {
            return List.of();
        }
        return List.of(new Finding(shard.getFirst().file(), shard.getFirst().startLine(), "MEDIUM", "shard_note",
            cleaned.length() > 300 ? cleaned.substring(0, 300) + "…" : cleaned, ""));
    }

    private static JsonExtraction extractFromFencedBlocks(String text,
        List<DeterministicSelectorEngine.Candidate> shard) {
        Matcher matcher = FENCED_BLOCK.matcher(text);
        JsonExtraction emptyCandidate = JsonExtraction.NONE;
        while (matcher.find()) {
            String body = matcher.group(1).strip();
            if (body.isEmpty()) {
                continue;
            }
            JsonExtraction extracted = extractFromBalancedJson(body, shard);
            if (extracted.parsed()) {
                if (!extracted.findings().isEmpty()) {
                    return extracted;
                }
                emptyCandidate = extracted;
            }
        }
        return emptyCandidate;
    }

    private static JsonExtraction extractFromBalancedJson(String text,
        List<DeterministicSelectorEngine.Candidate> shard) {
        JsonExtraction arrayResult = scanBalancedByDelimiter(text, '[', ']', shard);
        if (arrayResult.parsed() && !arrayResult.findings().isEmpty()) {
            return arrayResult;
        }
        JsonExtraction objectResult = scanBalancedByDelimiter(text, '{', '}', shard);
        if (objectResult.parsed() && !objectResult.findings().isEmpty()) {
            return objectResult;
        }
        return arrayResult.parsed() ? arrayResult : objectResult;
    }

    private static JsonExtraction scanBalancedByDelimiter(String text, char open, char close,
        List<DeterministicSelectorEngine.Candidate> shard) {
        JsonExtraction emptyMatch = JsonExtraction.NONE;
        int pos = text.indexOf(open);
        while (pos >= 0) {
            int end = findBalancedEnd(text, pos, open, close);
            if (end > pos) {
                JsonExtraction parsed = tryParseJsonNode(text.substring(pos, end + 1), shard);
                if (parsed.parsed()) {
                    if (!parsed.findings().isEmpty()) {
                        return parsed;
                    }
                    emptyMatch = parsed;
                }
                pos = text.indexOf(open, end + 1);
            } else {
                pos = text.indexOf(open, pos + 1);
            }
        }
        return emptyMatch;
    }

    private static int findBalancedEnd(String source, int openPos, char openChar, char closeChar) {
        int nesting = 0;
        boolean insideQuotes = false;
        for (int index = openPos; index < source.length(); index++) {
            char current = source.charAt(index);
            if (insideQuotes) {
                if (current == '\\') {
                    index++;
                } else if (current == '"') {
                    insideQuotes = false;
                }
                continue;
            }
            if (current == '"') {
                insideQuotes = true;
            } else if (current == openChar) {
                nesting++;
            } else if (current == closeChar) {
                nesting--;
                if (nesting == 0) {
                    return index;
                }
            }
        }
        return -1;
    }

    private static JsonExtraction tryParseJsonNode(String json, List<DeterministicSelectorEngine.Candidate> shard) {
        try {
            JsonNode node = Jsons.readTree(json);
            if (node == null) {
                return JsonExtraction.NONE;
            }
            if (node.isArray()) {
                return parseArrayNode(node, shard);
            }
            if (node.isObject()) {
                return parseObjectNode(node, shard);
            }
        } catch (RuntimeException e) {
            log.debug("解析 Map 分片 JSON 候选片段失败，继续扫描: {}", e.getMessage());
        }
        return JsonExtraction.NONE;
    }

    private static JsonExtraction parseArrayNode(JsonNode array, List<DeterministicSelectorEngine.Candidate> shard) {
        if (array.isEmpty()) {
            return new JsonExtraction(List.of(), true);
        }
        boolean sawObject = false;
        List<Finding> out = new ArrayList<>();
        for (JsonNode item : array) {
            if (!item.isObject()) {
                continue;
            }
            sawObject = true;
            Finding finding = toFinding(item, shard);
            if (finding != null) {
                out.add(finding);
            }
        }
        return sawObject ? new JsonExtraction(out, true) : JsonExtraction.NONE;
    }

    private static JsonExtraction parseObjectNode(JsonNode obj, List<DeterministicSelectorEngine.Candidate> shard) {
        for (String key : List.of("findings", "issues", "results")) {
            JsonNode nested = obj.get(key);
            if (nested != null && nested.isArray()) {
                return parseArrayNode(nested, shard);
            }
        }
        Finding single = toFinding(obj, shard);
        return single == null ? JsonExtraction.NONE : new JsonExtraction(List.of(single), true);
    }

    private static Finding toFinding(JsonNode item, List<DeterministicSelectorEngine.Candidate> shard) {
        String summary = item.path("summary").asString("").strip();
        if (summary.isEmpty()) {
            return null;
        }
        return new Finding(item.path("file").asString(shard.getFirst().file()).strip().replace('\\', '/'),
            item.path("line").asInt(shard.getFirst().startLine()),
            normalizeSeverity(item.path("severity").asString("MEDIUM")),
            item.path("category").asString("general").strip(), summary, item.path("fix").asString("").strip());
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

    private static String fallbackReducedMarkdown(ReduceContext ctx, String warnings) {
        DeterministicSelectorEngine.SelectionResult selection = ctx.selection();
        List<Finding> items = ctx.deduplicated();
        StringBuilder out = new StringBuilder();
        out.append("## Agentic MapReduce 汇总（`").append(selection.selectorName()).append("` v")
            .append(selection.selectorVersion()).append(" · 候选 ").append(selection.candidates().size()).append(" / 分片 ")
            .append(ctx.shardCount()).append(" / 去重后 ").append(items.size()).append(" 项）\n");
        if (!selection.engineNote().isBlank()) {
            out.append("> ").append(selection.engineNote()).append('\n');
        }
        out.append(warnings);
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
