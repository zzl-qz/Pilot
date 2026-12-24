package com.pilot.core.browser;

import com.pilot.core.message.Attachment;
import com.pilot.core.tool.ToolResult;
import com.pilot.core.workspace.PathValidator;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 把一次浏览器操作交给后端执行。操作有没有成功、能不能拿到截图，要分开看。
 */
class BrowserToolExecutor {

    private final BrowserBackend backend; // 浏览器后端执行通道
    private final String sessionId; // 当前浏览器会话标识
    private final PathValidator paths; // 工作区路径校验器
    private final BrowserToolPolicy policy; // 权限与主机策略协作者
    private final BrowserToolEvidence evidence; // 结构化证据与健康信号协作者
    private final BrowserToolAntiSpin antiSpin; // 连续错误与页面停滞熔断器
    private final AtomicLong shots = new AtomicLong(); // 会话内截图自增序号

    BrowserToolExecutor(BrowserBackend backend, String sessionId, PathValidator paths, BrowserToolPolicy policy,
            BrowserToolEvidence evidence, BrowserToolAntiSpin antiSpin) {
        this.backend = backend;
        this.sessionId = sessionId;
        this.paths = paths;
        this.policy = policy;
        this.evidence = evidence;
        this.antiSpin = antiSpin;
    }

    ToolResult execute(String action, Map<String, Object> args) {
        // 先查目标网址。像“点击”这种没带网址的操作，还得看当前标签页在哪个站点
        String targetUrl = BrowserToolSchema.targetUrl(args);
        String deniedError = policy.checkDeniedHostError(action, args, targetUrl);
        if (deniedError != null) {
            return ToolResult.text(deniedError);
        }
        Map<String, Object> command = new LinkedHashMap<>();
        command.put("op", action);
        String error = BrowserCommand.build(action, args, command, paths, policy::isPrivateLanHostAllowed);
        if (error != null) {
            return ToolResult.text("ERROR: " + error);
        }
        policy.bindActiveExternalScope(action, args, command);
        if ("batch".equals(action) && BrowserCommand.isTurboBatchCommand(command)) {
            return executeTurboBatch(targetUrl, command);
        }

        // 批量操作会逐步安排截图，走到这里的只需给本次操作准备路径
        attachRuntimePaths(action, command);
        updateAgentControlState(action, args);
        BrowserBackend.Reply reply;
        try {
            reply = backend.execute(sessionId, command, BrowserToolSchema.timeout(action, args));
        } catch (BrowserBackend.BrowserException e) {
            String message = e.getMessage() == null ? "浏览器操作失败" : e.getMessage();
            evidence.record(new BrowserToolEvidence.Source(action, targetUrl, "", Map.of(), ""), "error", message,
                    null);
            return ToolResult.text(antiSpin.formatBackendError(message));
        }
        pruneActionArtifacts(action, command);
        return finalizeActionReply(action, args, command, targetUrl, reply);
    }

    // 浏览器先把文件写到会话自己的目录，用户指定的工作区路径要等截图检查完才能用
    private void attachRuntimePaths(String action, Map<String, Object> command) {
        if ("screenshot".equals(action) || "observe".equals(action)) {
            command.put("path", nextScreenshot().toString());
        } else if ("script".equals(action)) {
            command.put("allowEvaluate", policy.isAllowEvaluate());
            command.put("screenshotPath", nextScreenshot().toString());
        } else if ("download".equals(action)) {
            command.put("path", BrowserToolScreenshots.nextDownloadDir(sessionId).resolve("download-placeholder")
                    .toString());
        } else if ("record".equals(action) && "stop".equals(command.get("mode"))) {
            command.put("path", BrowserToolScreenshots.nextRecordingFile(sessionId).toString());
        }

        // 操作后的页面另存一张，别把动作自己生成的截图覆盖了
        if (Boolean.TRUE.equals(command.get("observeAfter"))) {
            command.put("observePath", nextScreenshot().toString());
        }
    }

    // 接连执行脚本时保留原来的操作提示，关闭浏览器才清掉这里的控制标记
    private void updateAgentControlState(String action, Map<String, Object> args) {
        if ("close".equals(action)) {
            backend.setAgentControl(sessionId, false, "");
        } else if (BrowserToolSchema.PAUSED_BLOCKS.contains(action)
                && !("evaluate".equals(action) && backend.agentControlled(sessionId))) {
            backend.setAgentControl(sessionId, true, BrowserToolSchema.controlLabel(action, args));
        }
    }

    private void pruneActionArtifacts(String action, Map<String, Object> command) {
        if ("download".equals(action)) {
            BrowserToolScreenshots.prune(BrowserToolScreenshots.nextDownloadDir(sessionId),
                    BrowserToolScreenshots.MAX_DOWNLOADS_KEPT);
        } else if ("record".equals(action) && "stop".equals(command.get("mode"))) {
            BrowserToolScreenshots.prune(BrowserToolScreenshots.nextRecordingDir(sessionId),
                    BrowserToolScreenshots.MAX_RECORDINGS_KEPT);
        }
    }

    // 浏览器能返回文字，不代表页面检查通过了，也不代表截图已经存好
    private ToolResult finalizeActionReply(String action, Map<String, Object> args, Map<String, Object> command,
            String targetUrl, BrowserBackend.Reply reply) {
        // 页面可能跳转过，优先记浏览器实际停留的地址
        Map<String, Object> meta = reply.metadata();
        String url = BrowserToolSchema.str(meta.get("url")).isEmpty() ? targetUrl
                : BrowserToolSchema.str(meta.get("url"));
        String title = BrowserToolSchema.str(meta.get("title"));
        String gateKind = BrowserToolSchema.gateKindOf(meta.get("gate"));
        if (gateKind.isEmpty() && Boolean.TRUE.equals(meta.get("sensitive"))) {
            gateKind = "sensitive";
        }
        BrowserToolEvidence.Source source = new BrowserToolEvidence.Source(action, url, title, meta, gateKind);

        // 提醒可以附在正常结果后面，连续重复到需要叫停时就直接返回
        String antiSpinNotice = antiSpin.observePageProgress(action, url, title, reply.text());
        if (antiSpinNotice != null && antiSpinNotice.startsWith("ERROR:")) {
            evidence.record(source, "blocked", antiSpinNotice, null);
            return ToolResult.text(antiSpinNotice);
        }
        String suffix = antiSpinNotice == null ? "" : antiSpinNotice;

        // 敏感页面会拦下检查。先看是否被拦，免得把它报成“没拿到布局结果”
        boolean audit = "inspect".equals(action) && Boolean.TRUE.equals(command.get("layout"));
        boolean observationFailed = Boolean.TRUE.equals(meta.get("observationFailed"));
        String summary = reply.text();
        String status = "ok";
        if ("inspect".equals(action) && Boolean.TRUE.equals(meta.get("sensitive"))) {
            evidence.record(source, "blocked", summary, null);
            return ToolResult.text(reply.text() + suffix);
        }
        if (audit) {
            if (!meta.containsKey("layoutPass")) {
                String message = "ERROR: 未取得布局检查结果，请重新 inspect。";
                evidence.record(source, "error", message, null);
                return ToolResult.text(message + suffix);
            }
            summary = BrowserToolSchema.str(meta.get("layoutSummary"));
            if (!Boolean.TRUE.equals(meta.get("layoutPass")) || observationFailed) {
                status = "error";
            }
        } else if (observationFailed) {
            status = "error";
            summary = BrowserEvidenceRecord.OBSERVATION_FAILED;
        }

        // 普通操作允许只回文字，明确要截图的几种情况不能当作成功
        if (reply.screenshot() == null || reply.screenshot().isBlank()) {
            if ("screenshot".equals(action) || "observe".equals(action)
                    || (audit && Boolean.TRUE.equals(command.get("observeAfter")))) {
                return screenshotFailure(source, "未取得截图", summary, reply.text(), suffix);
            }
            evidence.record(source, status, summary, null);
            return ToolResult.text(reply.text() + suffix);
        }
        Path workspaceOutput = "screenshot".equals(action)
                ? BrowserCommand.resolveScreenshotOutputPath(args, paths).target() : null;
        return attachValidatedScreenshot(source, status, summary, reply.text(), reply.screenshot(), suffix,
                workspaceOutput);
    }

    private ToolResult executeTurboBatch(String targetUrl, Map<String, Object> command) {
        BrowserBatchExecutor.Context ctx = new BrowserBatchExecutor.Context(backend, sessionId, paths,
                this::nextScreenshot, (status, text, screenshotPath, meta, gateKind) -> finalizeTurboBatch(targetUrl,
                        status, text, screenshotPath, meta, gateKind));
        return BrowserBatchExecutor.execute(ctx, command);
    }

    // 一批动作只汇报一次，优先保留中途被拦的原因和当时的截图
    private ToolResult finalizeTurboBatch(String targetUrl, String status, String text, String screenshotPath,
            Map<String, Object> meta, String gateKind) {
        String url = BrowserToolSchema.str(meta.get("url")).isEmpty() ? targetUrl
                : BrowserToolSchema.str(meta.get("url"));
        String title = BrowserToolSchema.str(meta.get("title"));
        String effectiveGate = !gateKind.isEmpty() ? gateKind : BrowserToolSchema.gateKindOf(meta.get("gate"));
        BrowserToolEvidence.Source source = new BrowserToolEvidence.Source("batch", url, title, meta, effectiveGate);
        if ("error".equals(status) || "blocked".equals(status)) {
            if (screenshotPath == null || screenshotPath.isBlank()) {
                evidence.record(source, status, text, null);
                return ToolResult.text(text);
            }
            return attachValidatedScreenshot(source, status, text, text, screenshotPath, "", null);
        }

        // 已经失败的批次上面就返回了，避免用“页面没变化”盖掉真正的错误
        String antiSpinNotice = antiSpin.observePageProgress("batch", url, title, text);
        if (antiSpinNotice != null && antiSpinNotice.startsWith("ERROR:")) {
            evidence.record(source, "blocked", antiSpinNotice, null);
            return ToolResult.text(antiSpinNotice);
        }
        String suffix = antiSpinNotice == null ? "" : antiSpinNotice;
        if (screenshotPath == null || screenshotPath.isBlank()) {
            evidence.record(source, status, text, null);
            return ToolResult.text(text + suffix);
        }
        return attachValidatedScreenshot(source, status, text, text, screenshotPath, suffix, null);
    }

    private ToolResult attachValidatedScreenshot(BrowserToolEvidence.Source source, String status, String summary,
            String bodyText, String rawScreenshotPath, String suffix, Path workspaceOutput) {
        BrowserToolScreenshots.PreparedScreenshot prepared = BrowserToolScreenshots.prepareScreenshot(
                rawScreenshotPath, workspaceOutput, paths, source.getMetadata());
        if (prepared.getFailureReason() != null) {
            return screenshotFailure(source, prepared.getFailureReason(), summary, bodyText, suffix);
        }

        // 附件指向校验过的文件。用户指定的另存路径单独列出来，两处的图片格式可能不同
        Path stored = prepared.getStoredPath();
        String id = evidence.record(source, status, summary, stored.toString(), prepared.getOutputPath());
        String receipt = id.isEmpty() ? "" : "证据 " + id + "，";
        String workspaceLine = workspaceOutput == null ? ""
                : "\n工作区截图: " + paths.display(workspaceOutput) + " (" + workspaceOutput + ")";
        return ToolResult.withImages(
                bodyText + "\n[" + receipt + "已截图，未做视觉核验]\n截图文件: " + stored + workspaceLine + suffix,
                List.of(new Attachment(stored.getFileName().toString(), prepared.getMimeType(), stored.toString())));
    }

    // 比如点击“提交”后截图失败，表单可能已经交了。这里只能提示再看一眼，不能让模型重按
    private ToolResult screenshotFailure(BrowserToolEvidence.Source source, String reason, String summary, String text,
            String suffix) {
        String action = source.getAction();
        boolean standalone = "screenshot".equals(action) || "observe".equals(action) || "inspect".equals(action);
        String message = reason + (standalone ? "，请重新获取截图。" : "，请单独 observe 核对结果，不要重放原动作。");
        evidence.record(source, "error", standalone ? message + " " + summary : BrowserEvidenceRecord.OBSERVATION_FAILED,
                null);
        String details = "screenshot".equals(action) ? "" : "\n" + text;
        return ToolResult.text((standalone ? "ERROR: " : "") + message + details + suffix);
    }

    private Path nextScreenshot() {
        return BrowserToolScreenshots.nextScreenshot(sessionId, shots.incrementAndGet());
    }
}
