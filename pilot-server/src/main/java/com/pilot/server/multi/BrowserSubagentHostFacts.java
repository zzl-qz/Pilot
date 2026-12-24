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

    static Report buildReport(String agentId, String browserSessionId, String routedModel,
        List<BrowserEvidenceRecord> records) {
        List<BrowserEvidenceRecord> safeRecords = records == null ? List.of() : records;
        FactsAccumulator acc = new FactsAccumulator();
        for (BrowserEvidenceRecord rec : safeRecords) {
            if (rec != null) {
                acc.accept(rec);
            }
        }
        List<String> surfacedShots = acc.recentScreenshotPaths();
        List<String> savedOutputs = List.copyOf(acc.outputPaths);
        String screenshotSummary = surfacedShots.isEmpty() ? "" : "\n截图证据: " + String.join(", ", surfacedShots);
        if (!savedOutputs.isEmpty()) {
            screenshotSummary += "\n工作区截图: " + String.join(", ", savedOutputs);
        }
        String modelLabel = Copies.trimmedOr(routedModel, "default");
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

    private static TrimmedMessage trimMessageImages(Message msg, int remainingBudget) {
        List<Attachment> orig = msg.attachments();
        boolean[] keepImage = new boolean[orig.size()];
        int budget = remainingBudget;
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
            if (keepImage[j]) {
                kept.add(att);
                if (imgIndex < msg.imagePositions().size()) {
                    keptPositions.add(msg.imagePositions().get(imgIndex));
                }
            } else {
                String pathPart = att.path().isBlank() ? "" : " (" + att.path() + ")";
                droppedNotes.add("[已省略历史截图: " + att.name() + pathPart + "]");
            }
            imgIndex++;
        }
        if (droppedNotes.isEmpty()) {
            return new TrimmedMessage(msg, budget);
        }
        String prefix = msg.content().isBlank() ? "" : msg.content() + "\n";
        String updatedContent = prefix + String.join("\n", droppedNotes);
        List<Integer> finalPositions =
            keptPositions.size() == kept.stream().filter(Attachment::image).count() ? keptPositions : List.of();
        Message updated = new Message(msg.role(), updatedContent, msg.toolCalls(), msg.toolCallId(), kept,
            finalPositions, msg.reasoningContent());
        return new TrimmedMessage(updated, budget);
    }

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

        private void accept(BrowserEvidenceRecord rec) {
            String tab = rec.tabId().isBlank() ? "?" : rec.tabId();
            recordStep(rec, tab);
            recordOrigin(rec);
            blockedOrigins.addAll(rec.blockedOrigins());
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

        private void recordStep(BrowserEvidenceRecord rec, String tab) {
            if ("record".equals(rec.action())) {
                return;
            }
            recentSteps.addLast(tab + "/" + rec.action() + "=" + rec.status());
            if (recentSteps.size() > MAX_RECENT_STEPS) {
                recentSteps.removeFirst();
            }
        }

        private void recordOrigin(BrowserEvidenceRecord rec) {
            if (rec.url().isBlank()) {
                return;
            }
            String origin = BrowserCommand.originOf(rec.url());
            if (origin != null && !origin.isBlank()) {
                visitedOrigins.add(origin);
            }
        }

        private void recordDownload(BrowserEvidenceRecord rec) {
            if (rec.downloadName().isBlank() && rec.downloadPath().isBlank()) {
                return;
            }
            String dlLabel = rec.downloadName().isBlank() ? rec.downloadPath() : rec.downloadName();
            downloads.add(dlLabel + " (" + rec.downloadBytes() + " bytes, status=" + rec.status() + ")");
        }

        private void recordHandoff(BrowserEvidenceRecord rec) {
            if (!"handoff".equals(rec.action()) && rec.gateKind().isBlank()) {
                return;
            }
            handoffs.add((rec.gateKind().isBlank() ? rec.action() : rec.gateKind()) + ":" + rec.status());
        }

        private void recordScreenshot(BrowserEvidenceRecord rec, String tab) {
            String resolved = resolveExistingFile(rec.screenshotPath());
            if (resolved == null) {
                return;
            }
            screenshotCount++;
            latestScreenshot = resolved;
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
