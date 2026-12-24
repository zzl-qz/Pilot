package com.pilot.server.multi;

import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;

import com.pilot.core.browser.BrowserCommand;
import com.pilot.core.browser.BrowserEvidenceRecord;
import com.pilot.core.message.Attachment;
import com.pilot.core.message.Message;
import com.pilot.core.model.ModelCapacity;
import com.pilot.core.model.ModelClient;
import com.pilot.core.model.ModelProfile;
import com.pilot.core.model.ModelResponse;
import com.pilot.core.model.NativeCapability;
import com.pilot.core.model.ToolDefinition;
import com.pilot.kit.util.Copies;

import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

/**
 * 汇总浏览器子代理执行期间的宿主机核验事实、截图路径摘要与历史截图滑动窗口裁剪。
 */
@Slf4j
final class BrowserSubagentHostFacts {

    static final int MAX_SURFACED_SCREENSHOTS = 3; // 结论区最多展示的最近截图条数
    private static final int MAX_RECENT_STEPS = 8; // 核验事实保留的最近操作步数

    @Getter
    static class Report {
        private final String screenshotSummary;
        private final String hostFacts;

        Report(String screenshotSummary, String hostFacts) {
            this.screenshotSummary = screenshotSummary;
            this.hostFacts = hostFacts;
        }
    }

    @Getter
    private static class TrimmedMessage {
        private final Message updated;
        private final int remainingBudget;

        TrimmedMessage(Message updated, int remainingBudget) {
            this.updated = updated;
            this.remainingBudget = remainingBudget;
        }
    }

    private BrowserSubagentHostFacts() {
    }

    /** 把实际记录到的页面动作和产物列出来，方便对照子代理的结论逐项核实。 */
    static Report buildReport(String agentId, String browserSessionId, String routedModel,
        List<BrowserEvidenceRecord> records) {
        List<BrowserEvidenceRecord> safeRecords = records == null ? List.of() : records;
        FactsAccumulator acc = new FactsAccumulator();
        for (BrowserEvidenceRecord rec : safeRecords) {
            if (rec != null) {
                acc.accept(rec);
            }
        }
        // 浏览器内部的截图和明确导出到工作区的文件分开列。
        List<String> surfacedShots = acc.recentScreenshotPaths();
        List<String> savedOutputs = List.copyOf(acc.outputPaths);
        String screenshotSummary = surfacedShots.isEmpty() ? "" : "\n截图证据: " + String.join(", ", surfacedShots);
        if (!savedOutputs.isEmpty()) {
            screenshotSummary += "\n工作区截图: " + String.join(", ", savedOutputs);
        }
        String modelLabel = Copies.trimmedOr(routedModel, "default");
        // 动作执行成功不代表业务成功，没拿到页面记录时更不能替用户下结论。
        String scope = acc.recentSteps.isEmpty() ? "本轮没有浏览器操作证据，不能据此确认页面表现。"
            : "ok 仅表示动作已执行。业务结果须核对同一标签的页面变化和相关响应。错误数是各次页面观测的峰值，含预期失败。";
        String hostFacts = "\n\n<browser_host_facts>\nagent_id: " + agentId + "\nbrowser_session_id: "
            + browserSessionId + "\nmodel: " + modelLabel + "\nsteps_recorded: " + safeRecords.size()
            + "\nrecent_steps: " + acc.recentSteps + "\nevidence_scope: " + scope + "\nscreenshots_saved_in_evidence: "
            + acc.screenshotCount + "\nlatest_screenshot_path: " + acc.latestScreenshot + "\nscreenshot_paths: "
            + surfacedShots + "\noutput_paths: " + savedOutputs + "\nlatest_screenshot_evidence: "
            + acc.screenshotEvidence + "\nvisited_origins: " + acc.visitedOrigins + "\nblocked_origins: "
            + acc.blockedOrigins + "\nconsole_errors: " + acc.consoleErrors + "\npage_errors: " + acc.pageErrors
            + "\nfailed_requests: " + acc.failedRequests + "\ndownloads: " + acc.downloads + "\nhandoffs: "
            + acc.handoffs + "\nrecording_path: " + acc.latestRecording + "\n</browser_host_facts>";
        return new Report(screenshotSummary, hostFacts);
    }

    static String build(String agentId, String browserSessionId, String routedModel,
        List<BrowserEvidenceRecord> records) {
        return buildReport(agentId, browserSessionId, routedModel, records).getHostFacts();
    }

    /** 包装子代理 ModelClient，保留全部能力委托并对历史截图执行滑动窗口裁剪。 */
    static ModelClient withScreenshotWindow(ModelClient delegate, int maxImages) {
        return new ModelClient() {
            @Override
            public ModelClient snapshot() {
                ModelClient snap = delegate.snapshot();
                // 模型换了实例，给新实例也带上同样的截图数量限制。
                return snap == delegate ? this : withScreenshotWindow(snap, maxImages);
            }

            @Override
            public ModelProfile profile() {
                return delegate.profile();
            }

            @Override
            public ModelCapacity capacity() {
                return delegate.capacity();
            }

            @Override
            public Set<NativeCapability> nativeCapabilities() {
                return delegate.nativeCapabilities();
            }

            @Override
            public boolean disableRejectedCache(Throwable failure) {
                return delegate.disableRejectedCache(failure);
            }

            @Override
            public boolean disableRejectedNativeTools(Throwable failure) {
                return delegate.disableRejectedNativeTools(failure);
            }

            @Override
            public String failover(Throwable failure) {
                return delegate.failover(failure);
            }

            @Override
            public ModelResponse chat(List<Message> messages, List<ToolDefinition> tools) {
                // 只在发请求之前裁剪，留给下次继续任务的原始历史不动。
                return delegate.chat(trimHistoricalScreenshots(messages, maxImages), tools);
            }

            @Override
            public ModelResponse chat(List<Message> messages, List<ToolDefinition> tools, Consumer<String> textDelta,
                Consumer<String> reasoningDelta) {
                return delegate.chat(trimHistoricalScreenshots(messages, maxImages), tools, textDelta, reasoningDelta);
            }
        };
    }

    /** 仅保留最近 {@code maxImages} 张多模态截图，更早截图降级为文字占位以压低后期首字延迟。 */
    static List<Message> trimHistoricalScreenshots(List<Message> messages, int maxImages) {
        if (messages == null || messages.isEmpty() || maxImages < 0) {
            return messages == null ? List.of() : messages;
        }
        long totalImages = messages.stream().flatMap(m -> m.attachments().stream()).filter(Attachment::image).count();
        if (totalImages <= maxImages) {
            return messages;
        }
        // 从最新消息往前分配图片名额，页面现在的样子比早期截图更重要。
        int remainingBudget = maxImages;
        List<Message> trimmed = new ArrayList<>(messages);
        for (int i = messages.size() - 1; i >= 0; i--) {
            Message msg = messages.get(i);
            if (msg.attachments().isEmpty()) {
                continue;
            }
            TrimmedMessage result = trimMessageImages(msg, remainingBudget);
            remainingBudget = result.getRemainingBudget();
            if (result.getUpdated() != msg) {
                trimmed.set(i, result.getUpdated());
            }
        }
        return List.copyOf(trimmed);
    }

    /** 一条消息里可能混有多张图和普通附件，删图时还要保留文字里的对应位置。 */
    private static TrimmedMessage trimMessageImages(Message msg, int remainingBudget) {
        List<Attachment> orig = msg.attachments();
        boolean[] keepImage = new boolean[orig.size()];
        int budget = remainingBudget;
        // 先从后往前选出要留的图，再按原顺序组装附件。
        for (int j = orig.size() - 1; j >= 0; j--) {
            if (orig.get(j).image() && budget > 0) {
                keepImage[j] = true;
                budget--;
            }
        }
        List<Attachment> kept = new ArrayList<>(orig.size());
        List<Integer> keptPositions = new ArrayList<>();
        List<String> droppedNotes = new ArrayList<>();
        int imgIndex = 0;
        for (int j = 0; j < orig.size(); j++) {
            Attachment att = orig.get(j);
            if (!att.image()) {
                kept.add(att);
                continue;
            }
            // 位置表只给图片编号，普通附件不占号，删掉的图片仍要占原来的号。
            int currentImg = imgIndex++;
            if (!keepImage[j]) {
                String pathPart = att.path().isBlank() ? "" : " (" + att.path() + ")";
                droppedNotes.add("[已省略历史截图: " + att.name() + pathPart + "]");
                continue;
            }
            kept.add(att);
            if (currentImg < msg.imagePositions().size()) keptPositions.add(msg.imagePositions().get(currentImg));
        }
        if (droppedNotes.isEmpty()) {
            return new TrimmedMessage(msg, budget);
        }
        String prefix = msg.content().isBlank() ? "" : msg.content() + "\n";
        String updatedContent = prefix + String.join("\n", droppedNotes);
        // 位置和图片数量对不上就不再猜测插入点，避免把图放到错误的说明旁边。
        List<Integer> finalPositions =
            keptPositions.size() == kept.stream().filter(Attachment::image).count() ? keptPositions : List.of();
        Message updated = new Message(msg.role(), updatedContent, msg.toolCalls(), msg.toolCallId(), kept,
            finalPositions, msg.reasoningContent());
        return new TrimmedMessage(updated, budget);
    }

    /** 录屏或截图可能已经被清理，只列出仍然存在的普通文件。 */
    private static String resolveExistingFile(String rawPath) {
        if (rawPath == null || rawPath.isBlank()) {
            return null;
        }
        try {
            Path path = Path.of(rawPath.strip()).toAbsolutePath().normalize();
            return Files.isRegularFile(path) ? path.toString() : null;
        } catch (InvalidPathException e) {
            log.debug("忽略非法浏览器产物路径: {}", rawPath, e);
            return null;
        }
    }

    private static class FactsAccumulator {
        private final Set<String> visitedOrigins = new LinkedHashSet<>();
        private final Set<String> blockedOrigins = new LinkedHashSet<>();
        private final List<String> downloads = new ArrayList<>();
        private final List<String> handoffs = new ArrayList<>();
        private final Deque<String> recentSteps = new ArrayDeque<>();
        private final Set<String> uniqueScreenshots = new LinkedHashSet<>();
        private final Set<String> outputPaths = new LinkedHashSet<>();
        private int consoleErrors;
        private int pageErrors;
        private int failedRequests;
        private int screenshotCount;
        private String latestScreenshot = "";
        private String screenshotEvidence = "";
        private String latestRecording = "";

        /** 每条记录同时补充页面状态、访问过的网站和已保存的证据。 */
        private void accept(BrowserEvidenceRecord rec) {
            String tab = rec.tabId().isBlank() ? "?" : rec.tabId();
            recordStep(rec, tab);
            recordOrigin(rec);
            blockedOrigins.addAll(rec.blockedOrigins());
            // 连续观察同一页面时可能反复看到同一批错误，取峰值，不能简单相加。
            consoleErrors = Math.max(consoleErrors, rec.consoleErrors());
            pageErrors = Math.max(pageErrors, rec.pageErrors());
            failedRequests = Math.max(failedRequests, rec.failedRequests());
            if (!rec.outputPath().isBlank()) {
                outputPaths.add(rec.outputPath());
            }
            recordDownload(rec);
            recordHandoff(rec);
            recordScreenshot(rec, tab);
            recordRecording(rec);
        }

        /** 录屏本身不算页面操作，有限的位置留给最近几次实际交互。 */
        private void recordStep(BrowserEvidenceRecord rec, String tab) {
            if ("record".equals(rec.action())) {
                return;
            }
            recentSteps.addLast(tab + "/" + rec.action() + "=" + rec.status());
            if (recentSteps.size() > MAX_RECENT_STEPS) {
                recentSteps.removeFirst();
            }
        }

        /** 这里只关心访问过哪些站点，同一站点打开多个页面也只记一次。 */
        private void recordOrigin(BrowserEvidenceRecord rec) {
            if (rec.url().isBlank()) {
                return;
            }
            String origin = BrowserCommand.originOf(rec.url());
            if (origin != null && !origin.isBlank()) {
                visitedOrigins.add(origin);
            }
        }

        /** 下载可能只有文件名还没有落盘路径，连同状态一起保留方便核对。 */
        private void recordDownload(BrowserEvidenceRecord rec) {
            if (rec.downloadName().isBlank() && rec.downloadPath().isBlank()) {
                return;
            }
            String dlLabel = rec.downloadName().isBlank() ? rec.downloadPath() : rec.downloadName();
            downloads.add(dlLabel + " (" + rec.downloadBytes() + " bytes, status=" + rec.status() + ")");
        }

        /** 记录需要人工接手的原因，即使动作本身没有直接叫 handoff。 */
        private void recordHandoff(BrowserEvidenceRecord rec) {
            if (!"handoff".equals(rec.action()) && rec.gateKind().isBlank()) {
                return;
            }
            handoffs.add((rec.gateKind().isBlank() ? rec.action() : rec.gateKind()) + ":" + rec.status());
        }

        /** 截图路径可能重复使用，最近一次出现的位置和对应的页面证据都要更新。 */
        private void recordScreenshot(BrowserEvidenceRecord rec, String tab) {
            String resolved = resolveExistingFile(rec.screenshotPath());
            if (resolved == null) {
                return;
            }
            screenshotCount++;
            latestScreenshot = resolved;
            // 先移除再插回末尾，才能让重复路径也按最近一次使用时间排序。
            uniqueScreenshots.remove(resolved);
            uniqueScreenshots.add(resolved);
            screenshotEvidence = rec.id() + " run=" + rec.runId() + " tab=" + tab + " at=" + rec.timestamp()
                + " action=" + rec.action() + (rec.gateKind().isBlank() ? "" : " gate=" + rec.gateKind());
        }

        private void recordRecording(BrowserEvidenceRecord rec) {
            String resolved = resolveExistingFile(rec.recordingPath());
            if (resolved != null) {
                latestRecording = resolved;
            }
        }

        /** 交给上层的文本只列最近几个不同的截图路径。 */
        private List<String> recentScreenshotPaths() {
            if (uniqueScreenshots.isEmpty()) {
                return List.of();
            }
            List<String> all = new ArrayList<>(uniqueScreenshots);
            int from = Math.max(0, all.size() - MAX_SURFACED_SCREENSHOTS);
            return List.copyOf(all.subList(from, all.size()));
        }
    }
}
