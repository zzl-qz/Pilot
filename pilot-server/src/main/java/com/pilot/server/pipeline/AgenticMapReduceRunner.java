package com.pilot.server.pipeline;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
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

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import com.pilot.core.message.Message;
import com.pilot.core.model.ModelClient;
import com.pilot.core.model.ModelResponse;
import com.pilot.core.prompt.PromptLibrary;
import com.pilot.kit.util.Checks;
import com.pilot.server.pipeline.DeterministicSelectorEngine.Candidate;
import com.pilot.server.pipeline.DeterministicSelectorEngine.SelectionResult;
import com.pilot.server.pipeline.MapReduceReducer.ReduceContext;

import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

/**
 * 扫描规则命中的代码太多时，分几批交给模型并行检查。
 * 要判断报告能不能代表全部结果，除了问题清单还得看失败批次和没排上的候选数。
 */
@Service
@Slf4j
public class AgenticMapReduceRunner {

    static final int MAX_SHARDS = 16; // 单轮最多执行的 Map 分片数
    private static final int DEFAULT_SHARD_SIZE = 6; // 默认每个分片包含的候选数
    private static final int MAX_PARALLEL_MAPPERS = 4; // 并行 Map 子 Agent 槽位上限
    private static final long CANCEL_POLL_MILLIS = 150L; // 等待分片时的取消轮询间隔（毫秒）

    private static final String MAPPER_PROMPT = "mapreduce/mapper"; // 分片分析系统提示词模板名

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

    @Getter
    private static class MapContext {
        private final int totalShards; // 本轮总分片数
        private final String mapPrompt; // 分片分析指令
        private final ModelClient model; // 执行分片分析的模型客户端
        private final Semaphore slots; // 并发限流信号量
        private final BooleanSupplier cancelled; // 外部取消信号

        MapContext(int totalShards, String mapPrompt, ModelClient model, Semaphore slots, BooleanSupplier cancelled) {
            this.totalShards = totalShards;
            this.mapPrompt = mapPrompt;
            this.model = model;
            this.slots = slots;
            this.cancelled = cancelled;
        }
    }

    @Getter
    private static class ShardOutcome {
        private final List<Finding> findings; // 本分片解析出的发现列表
        private final boolean failed; // 分片是否执行失败或被取消

        ShardOutcome(List<Finding> findings, boolean failed) {
            this.findings = findings;
            this.failed = failed;
        }

        static ShardOutcome ok(List<Finding> findings) {
            return new ShardOutcome(findings, false);
        }

        static ShardOutcome failedOutcome() {
            return new ShardOutcome(List.of(), true);
        }
    }

    @Getter
    private static class MapExecution {
        private final List<Finding> findings; // 所有成功分片汇总的原始发现
        private final int failedShards; // 失败或取消的分片数量

        MapExecution(List<Finding> findings, int failedShards) {
            this.findings = findings;
            this.failedShards = failedShards;
        }
    }

    private final DeterministicSelectorEngine selectorEngine; // 确定性代码选择器执行引擎
    private final PromptLibrary prompts; // 提示词模板库

    @Autowired
    public AgenticMapReduceRunner(DeterministicSelectorEngine selectorEngine) {
        this(selectorEngine, PromptLibrary.standard());
    }

    AgenticMapReduceRunner(DeterministicSelectorEngine selectorEngine, PromptLibrary prompts) {
        this.selectorEngine = Checks.isNotNull(selectorEngine, "selectorEngine 不能为空");
        this.prompts = prompts == null ? PromptLibrary.standard() : prompts;
    }

    /** 先按规则找出要看的代码，分批交给模型，最后把重复的问题合成一条。 */
    public MapReduceReport execute(MapReduceRequest request) {
        Checks.isNotNull(request, "MapReduceRequest 不能为空");
        Checks.isNotNull(request.workerModel(), "workerModel 不能为空");
        BooleanSupplier cancelled = request.cancelled() == null ? () -> false : request.cancelled();

        // 先用规则找代码，一处也没找到就不用请求模型。
        SelectionResult selection = selectorEngine.select(request.workspace(), request.selector());
        if (selection.candidates().isEmpty()) {
            String emptySummary = MapReduceReducer.formatEmptySelectionReport(selection);
            return new MapReduceReport(selection.selectorName(), selection.selectorVersion(), selection.engineUsed(),
                selection.engineNote(), 0, 0, 0, List.of(), emptySummary, 0, 0);
        }

        // 批次有限，算清楚有多少处代码没排上，留给最后的报告说明。
        int shardSize = request.shardSize() <= 0 ? DEFAULT_SHARD_SIZE : Math.min(request.shardSize(), 20);
        List<List<Candidate>> shards = partition(selection.candidates(), shardSize);
        int shardedCandidates = shards.stream().mapToInt(List::size).sum();
        int droppedCandidates = Math.max(0, selection.candidates().size() - shardedCandidates);
        MapExecution mapped = runParallelMap(shards, request.mapPrompt(), request.workerModel(), cancelled);

        // 相邻片段可能查到同一个问题，先去重再写总结。
        List<Finding> deduplicated = MapReduceFindingParser.deduplicate(mapped.getFindings());
        ReduceContext reduceCtx =
            new ReduceContext(selection, shards.size(), mapped.getFailedShards(), droppedCandidates, deduplicated);
        String reduced =
            MapReduceReducer.reduce(reduceCtx, request.reducePrompt(), request.workerModel(), cancelled, prompts);
        return new MapReduceReport(selection.selectorName(), selection.selectorVersion(), selection.engineUsed(),
            selection.engineNote(), selection.candidates().size(), shards.size(), mapped.getFindings().size(),
            deduplicated, reduced, mapped.getFailedShards(), droppedCandidates);
    }

    /** 每批都可先提交，真正同时请求模型的数量由信号量限制。 */
    private MapExecution runParallelMap(List<List<Candidate>> shards, String mapPrompt, ModelClient model,
        BooleanSupplier cancelled) {
        Semaphore slots = new Semaphore(MAX_PARALLEL_MAPPERS);
        MapContext ctx = new MapContext(shards.size(), mapPrompt, model, slots, cancelled);
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<ShardOutcome>> futures = submitShards(pool, shards, ctx);
            return collectShardOutcomes(futures, cancelled);
        }
    }

    private List<Future<ShardOutcome>> submitShards(ExecutorService pool, List<List<Candidate>> shards,
        MapContext ctx) {
        List<Future<ShardOutcome>> futures = new ArrayList<>(shards.size());
        for (int i = 0; i < shards.size(); i++) {
            int shardIndex = i + 1;
            List<Candidate> shard = shards.get(i);
            Callable<ShardOutcome> task = () -> executeShard(shardIndex, shard, ctx);
            futures.add(pool.submit(task));
        }
        return futures;
    }

    /** 结果按提交顺序收，避免哪一批先返回就决定了重复问题保留哪一条。 */
    private MapExecution collectShardOutcomes(List<Future<ShardOutcome>> futures, BooleanSupplier cancelled) {
        List<Finding> collected = new ArrayList<>();
        int failedShards = 0;
        for (int i = 0; i < futures.size(); i++) {
            // 取消时保留已收齐的结果，剩下的都算没做完。
            if (cancelled.getAsBoolean()) {
                cancelRemaining(futures, i);
                return new MapExecution(collected, failedShards + futures.size() - i);
            }
            ShardOutcome outcome = resolveShardOutcome(futures.get(i), cancelled);
            if (outcome == null) {
                cancelRemaining(futures, i);
                return new MapExecution(collected, failedShards + futures.size() - i);
            }
            // 单独一批失败不影响其他批次，报告里会标出缺了几批。
            if (outcome.isFailed()) {
                failedShards++;
                continue;
            }
            collected.addAll(outcome.getFindings());
        }
        return new MapExecution(collected, failedShards);
    }

    /** 等待线程被打断时返回 null，让收集方停止等待后续批次。 */
    private ShardOutcome resolveShardOutcome(Future<ShardOutcome> future, BooleanSupplier cancelled) {
        try {
            return awaitShard(future, cancelled);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } catch (CancellationException e) {
            log.debug("Map 分片被取消: {}", e.getMessage());
            return ShardOutcome.failedOutcome();
        } catch (ExecutionException e) {
            log.warn("Map 分片执行失败: {}", e.getMessage());
            return ShardOutcome.failedOutcome();
        }
    }

    /** 排队或调用模型期间都可能被取消。 */
    private ShardOutcome executeShard(int shardIndex, List<Candidate> shard, MapContext ctx) {
        if (ctx.getCancelled().getAsBoolean()) {
            return ShardOutcome.failedOutcome();
        }
        boolean acquired = false;
        try {
            ctx.getSlots().acquire();
            acquired = true;
            // 排队等名额时用户可能已经点了停止，发请求前再看一眼。
            if (ctx.getCancelled().getAsBoolean()) {
                return ShardOutcome.failedOutcome();
            }
            return analyzeShard(shardIndex, ctx.getTotalShards(), shard, ctx.getMapPrompt(), ctx.getModel());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return ShardOutcome.failedOutcome();
        } finally {
            // 还没排到就被打断的任务不能归还名额，否则并发数会越放越多。
            if (acquired) {
                ctx.getSlots().release();
            }
        }
    }

    /** 将每段代码和它在原文件里的位置一起交给模型。 */
    private ShardOutcome analyzeShard(int shardIndex, int totalShards, List<Candidate> shard, String mapPrompt,
        ModelClient model) {
        StringBuilder user = new StringBuilder();
        user.append("分析目标：").append(mapPrompt == null || mapPrompt.isBlank() ? "审查候选代码中的风险或待迁移点" : mapPrompt.strip())
            .append("\n分片：").append(shardIndex).append('/').append(totalShards).append("\n\n");
        // 同一批可能跨文件，逐段标位置，方便把问题指回原处。
        for (Candidate cand : shard) {
            user.append("### ").append(cand.location());
            if (!cand.symbol().isEmpty()) {
                user.append(" [").append(cand.nodeType()).append(' ').append(cand.symbol()).append(']');
            }
            user.append("\n```\n").append(cand.snippet()).append("\n```\n\n");
        }
        String systemPrompt = prompts.render(MAPPER_PROMPT, Map.of()).strip();
        ModelResponse response =
            model.chat(List.of(Message.system(systemPrompt), Message.user(user.toString())), List.of());
        // 没拿到响应要算失败，不能和模型明确说没问题混为一谈。
        if (response == null) {
            return ShardOutcome.failedOutcome();
        }
        return ShardOutcome.ok(parseFindings(response.content(), shard));
    }

    static List<Finding> parseFindings(String raw, List<Candidate> shard) {
        return MapReduceFindingParser.parseFindings(raw, shard);
    }

    /** 每次只等一小会儿，及时发现用户取消，单次超时不算模型失败。 */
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

    /** 批数有上限，超出的候选由调用方统计并写进报告。 */
    private static List<List<Candidate>> partition(List<Candidate> candidates, int shardSize) {
        List<List<Candidate>> shards = new ArrayList<>();
        for (int i = 0; i < candidates.size() && shards.size() < MAX_SHARDS; i += shardSize) {
            shards.add(candidates.subList(i, Math.min(candidates.size(), i + shardSize)));
        }
        return shards;
    }
}
