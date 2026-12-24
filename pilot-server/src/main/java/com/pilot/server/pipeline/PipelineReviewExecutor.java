package com.pilot.server.pipeline;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.pilot.server.pipeline.PipelineRunner.StepOutcome;
import com.pilot.server.pipeline.PipelineRunner.SubagentDispatcher;
import com.pilot.server.workspace.ChangeService;

import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

/**
 * 流水线代码审查与子代理步骤执行器：负责逐文件并行只读审查、子代理派发以及阻断级缺陷判定。
 */
@Slf4j
class PipelineReviewExecutor {

    private static final int MAX_PARALLEL_REVIEWERS = 4; // 逐文件审查并发子代理上限
    private static final int MAX_FILES_PER_REVIEW = 12; // 单轮并行审查最大文件数

    private static final Pattern BLOCKING_SEVERITY =
        Pattern.compile("(?i)(?:^|[\\s\\-*#\\[\\(|`>：:/])(P0|CRITICAL|BLOCKER)(?=$|[\\]\\)|:`：\\s,;，。/])");
    private static final Pattern NEGATION_BEFORE_SEVERITY =
        Pattern.compile("(?i)(?:(?:未发现|未见|无发现|没有发现|不存在|无任何|未检出)[^:：。；;!！\\[]{0,40}"
            + "|(?:无|没有|\\bno\\b|\\bzero\\b|\\b0\\b)(?:\\s|[/、,，或与和]|or|and|p[0-2]|critical|blocker){0,40})$");
    private static final Pattern ZERO_AFTER_SEVERITY = Pattern
        .compile("(?i)^[\\]\\)|*`]*\\s*(?:数量|count|缺陷|问题|issues?|findings?)?\\s*[:：=]?\\s*(?:0|none|n/?a|无|暂无|没有)"
            + "\\s*(?:个|项|处|条|issues?|findings?)?\\s*[.。;；]*$");

    @Getter
    private static class FileReviewResult {
        private final String rendered; // 格式化后的单文件审查结论
        private final boolean blocking; // 是否检出阻断级问题
        private final boolean error; // 审查子代理是否执行失败或返回异常

        FileReviewResult(String rendered, boolean blocking, boolean error) {
            this.rendered = rendered;
            this.blocking = blocking;
            this.error = error;
        }
    }

    private final ChangeService changes; // 工作区变更探测服务（允许为空，供测试或显式文件列表场景使用）

    PipelineReviewExecutor(ChangeService changes) {
        this.changes = changes;
    }

    StepOutcome runPerFileReview(PipelineDefinition.Step step, Path workspace, List<String> explicitFiles,
        SubagentDispatcher dispatcher) {
        List<String> files = resolveTargetFiles(workspace, explicitFiles);
        if (files.isEmpty()) {
            return new StepOutcome(step.id(), step.kind(), true, 1, "未发现待审查的改动文件，跳过逐文件审查。");
        }
        List<String> bounded = files.size() > MAX_FILES_PER_REVIEW ? files.subList(0, MAX_FILES_PER_REVIEW) : files;
        String role = step.role().isEmpty() ? "reviewer" : step.role();
        Semaphore slots = new Semaphore(MAX_PARALLEL_REVIEWERS);
        List<FileReviewResult> results;
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            List<CompletableFuture<FileReviewResult>> futures = bounded.stream()
                .map(file -> CompletableFuture.supplyAsync(() -> reviewSingleFile(step, role, file, slots, dispatcher),
                    pool))
                .toList();
            results = futures.stream().map(CompletableFuture::join).toList();
        }
        long blockingCount = results.stream().filter(FileReviewResult::isBlocking).count();
        long errorCount = results.stream().filter(FileReviewResult::isError).count();
        boolean passed = blockingCount == 0 && errorCount == 0;
        String truncatedNote = files.size() > MAX_FILES_PER_REVIEW
            ? "\n（共 " + files.size() + " 个改动文件，本轮并行审查前 " + MAX_FILES_PER_REVIEW + " 个）" : "";
        String statusNote = passed ? "" : "\n（审查未通过：阻断级问题文件 " + blockingCount + " 个，审查异常文件 " + errorCount + " 个）";
        return new StepOutcome(step.id(), step.kind(), passed, 1,
            "已并行派出 " + bounded.size() + " 位只读审查者完成逐文件审查" + truncatedNote + statusNote + "：\n\n"
                + String.join("\n\n", results.stream().map(FileReviewResult::getRendered).toList()));
    }

    StepOutcome runSubagentStep(PipelineDefinition.Step step, SubagentDispatcher dispatcher) {
        String role = step.role().isEmpty() ? "explorer" : step.role();
        try {
            String reply = dispatcher.dispatch(role, step.id(), step.prompt(), "worker".equalsIgnoreCase(role));
            boolean error = isErrorReply(reply);
            boolean blocking = !error && "reviewer".equalsIgnoreCase(role) && hasBlockingReviewFinding(reply);
            return new StepOutcome(step.id(), step.kind(), !error && !blocking, 1, trimReply(reply));
        } catch (RuntimeException e) {
            log.warn("子代理步骤 {} 执行异常: {}", step.id(), e.getMessage());
            return new StepOutcome(step.id(), step.kind(), false, 1, "ERROR: " + e.getMessage());
        }
    }

    private FileReviewResult reviewSingleFile(PipelineDefinition.Step step, String role, String file, Semaphore slots,
        SubagentDispatcher dispatcher) {
        boolean acquired = false;
        try {
            slots.acquire();
            acquired = true;
            String task = "请仅对变更文件 `" + file + "` 进行独立代码审查。\n要求："
                + (step.prompt().isEmpty() ? "指出 P0/P1/P2 缺陷与边界风险，无问题直接回复 PASS。" : step.prompt())
                + "\n只返回精炼结论（不超过 15 行），不要贴整文件源码。";
            String reply = dispatcher.dispatch(role, "review:" + PipelineCommandExecutor.shortName(file), task, false);
            if (isErrorReply(reply)) {
                String msg = reply == null || reply.isBlank() ? "ERROR: 审查子代理返回空响应" : trimReply(reply);
                return new FileReviewResult("### `" + file + "`\n" + msg, false, true);
            }
            return new FileReviewResult("### `" + file + "`\n" + trimReply(reply), hasBlockingReviewFinding(reply),
                false);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new FileReviewResult("### `" + file + "`\n[已中断]", false, true);
        } catch (RuntimeException e) {
            log.warn("逐文件审查 {} 失败: {}", file, e.getMessage());
            return new FileReviewResult("### `" + file + "`\nERROR: " + e.getMessage(), false, true);
        } finally {
            if (acquired) {
                slots.release();
            }
        }
    }

    private List<String> resolveTargetFiles(Path workspace, List<String> explicitFiles) {
        if (explicitFiles != null && !explicitFiles.isEmpty()) {
            return explicitFiles.stream().filter(f -> f != null && !f.isBlank()).map(String::strip).distinct().toList();
        }
        if (changes == null || workspace == null) {
            return List.of();
        }
        return changes.inspect(workspace).files().stream().filter(file -> !"D".equalsIgnoreCase(file.status()))
            .map(ChangeService.FileChange::path).distinct().toList();
    }

    static boolean isErrorReply(String reply) {
        return reply == null || reply.isBlank() || reply.strip().regionMatches(true, 0, "ERROR:", 0, 6);
    }

    static boolean hasBlockingReviewFinding(String reply) {
        if (reply == null || reply.isBlank()) return false;
        for (String rawLine : reply.split("\\R")) {
            if (lineHasBlockingFinding(rawLine.strip())) return true;
        }
        return false;
    }

    private static boolean lineHasBlockingFinding(String line) {
        Matcher matcher = BLOCKING_SEVERITY.matcher(line);
        while (matcher.find()) {
            if (!NEGATION_BEFORE_SEVERITY.matcher(line.substring(0, matcher.start(1))).find()
                && !ZERO_AFTER_SEVERITY.matcher(line.substring(matcher.end(1))).matches()) {
                return true;
            }
        }
        return false;
    }

    static String trimReply(String reply) {
        String text = reply == null ? "" : reply.strip();
        return text.length() > 800 ? text.substring(0, 800) + "…" : text;
    }
}
