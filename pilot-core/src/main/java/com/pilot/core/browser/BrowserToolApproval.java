package com.pilot.core.browser;

import com.pilot.core.tool.ToolSupport;
import com.pilot.core.workspace.PathValidator;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 浏览器动作审批卡描述与审批绑定元数据构造工具
 */
final class BrowserToolApproval {

    private BrowserToolApproval() {
    }

    static String description(BrowserToolPolicy policy, PathValidator paths, Map<String, Object> args) {
        String action = BrowserToolSchema.action(args);
        String targetUrl = policy.effectiveTargetUrl(args);
        StringBuilder sb = new StringBuilder("浏览器动作默认只授权本次调用。请核对目标与影响：\n");
        sb.append("- 操作：").append(action == null ? "未知" : action).append('\n');
        if (!targetUrl.isEmpty()) {
            sb.append("- 目标页面：").append(targetUrl).append('\n');
        }
        String ref = ToolSupport.stringArg(args, "ref");
        String selector = ToolSupport.stringArg(args, "selector");
        String targetText = ToolSupport.stringArg(args, "targetText");
        String role = ToolSupport.stringArg(args, "role");
        String elementTarget =
                ref != null ? ref : selector != null ? selector : targetText != null ? targetText : role;
        if (elementTarget != null) {
            sb.append("- 元素目标：").append(elementTarget).append('\n');
        }
        String purpose = ToolSupport.stringArg(args, "purpose");
        if (purpose != null) {
            sb.append("- 操作目的：").append(purpose).append('\n');
        }
        String outputPath = ToolSupport.stringArg(args, "outputPath");
        if ("screenshot".equals(action) && outputPath != null) {
            sb.append("- 输出路径：").append(outputPath).append('\n');
        }
        appendBatchSummary(sb, action, args);
        appendUploadSummary(sb, action, args, paths);
        appendRiskGuidance(policy, sb, action, targetUrl, args);
        return sb.toString().stripTrailing();
    }

    static Map<String, Object> binding(BrowserToolPolicy policy, Map<String, Object> args) {
        String action = BrowserToolSchema.action(args);
        String targetUrl = policy.effectiveTargetUrl(args);
        String origin = BrowserCommand.originOf(targetUrl);
        String domain = BrowserCommand.hostOf(targetUrl);
        boolean isNavigation = "navigate".equals(action) || "new_tab".equals(action);
        boolean isSensitivePage = BrowserCommand.isAuthUrl(targetUrl) || BrowserCommand.isPaymentUrl(targetUrl);
        boolean isUnlistedDomain = isNavigation && policy.isNonAllowlistedExternalTarget(targetUrl);
        Map<String, Object> binding = new LinkedHashMap<>();
        if (action != null) {
            binding.put("browserAction", action);
        }
        if (origin != null) {
            binding.put("browserOrigin", origin);
        }
        if (!domain.isEmpty()) {
            binding.put("browserDomain", domain);
        }
        if (isUnlistedDomain && !isSensitivePage) {
            binding.put("browserDomainApproval", true);
        }
        String sensitiveReason = sensitiveReasonOf(action, targetUrl, args, isUnlistedDomain);
        if (!sensitiveReason.isEmpty()) {
            binding.put("browserSensitiveReason", sensitiveReason);
        }
        boolean highRisk =
                policy.confirm(args) || policy.isExternalCall(args) || "upload".equals(action)
                        || "download".equals(action);
        binding.put("highRisk", highRisk);
        return Map.copyOf(binding);
    }

    private static void appendRiskGuidance(BrowserToolPolicy policy, StringBuilder sb, String action, String targetUrl,
            Map<String, Object> args) {
        if ("evaluate".equals(action)) {
            sb.append("- 风险提示：将在页面上下文执行 JavaScript 表达式。\n");
            if (BrowserCommand.originOf(targetUrl) != null) {
                sb.append("- 如果这个站点可以长期信任，选「允许在此站点执行脚本」，之后同站点不再逐次确认。\n");
            }
        } else if ("download".equals(action) && BrowserCommand.isSensitiveDownloadTarget(args, targetUrl)) {
            sb.append("- 风险提示：将下载特定类型或来源未验证的文件，请确认后继续（落盘前还会做扩展名与内容签名审查）。\n");
        } else if (BrowserCommand.isAuthUrl(targetUrl) || BrowserCommand.isPaymentUrl(targetUrl)) {
            sb.append("- 风险提示：目标属于敏感登录或支付页面，即使在自动模式下也需要确认，建议由用户接管完成。\n");
        } else if (("navigate".equals(action) || "new_tab".equals(action))
                && policy.isNonAllowlistedExternalTarget(targetUrl)) {
            String domain = BrowserCommand.hostOf(targetUrl);
            sb.append("- 放行选项：站点 ").append(domain).append(" 尚未加入白名单，可选择「仅本次允许 / 本次对话允许该域名 / 始终允许」。\n");
        }
    }

    private static String sensitiveReasonOf(String action, String targetUrl, Map<String, Object> args,
            boolean isUnlistedDomain) {
        if ("upload".equals(action)) {
            return "upload";
        }
        if ("download".equals(action) && BrowserCommand.isSensitiveDownloadTarget(args, targetUrl)) {
            return "download";
        }
        if (BrowserCommand.isPaymentUrl(targetUrl)) {
            return "payment";
        }
        if (BrowserCommand.isAuthUrl(targetUrl)) {
            return "auth";
        }
        return isUnlistedDomain ? "unlisted_domain" : "";
    }

    private static void appendBatchSummary(StringBuilder sb, String action, Map<String, Object> args) {
        if (!"batch".equals(action)) return;
        List<String> stepUrls = BrowserCommand.batchStepUrls(args);
        if (!stepUrls.isEmpty()) sb.append("- 批量导航地址：").append(String.join("、", stepUrls)).append('\n');
    }

    private static void appendUploadSummary(StringBuilder sb, String action, Map<String, Object> args,
            PathValidator paths) {
        if (!"upload".equals(action)) return;
        List<String> files = BrowserCommand.uploadSummaries(args, paths);
        if (!files.isEmpty()) sb.append("- 上传文件：").append(String.join("、", files)).append('\n');
        if (BrowserCommand.hasSensitiveUploadFile(args, paths)) {
            sb.append("- 风险提示：包含疑似敏感本地文件（如环境变量或密钥文件），确认是否允许上传。\n");
        } else {
            sb.append("- 风险提示：文件上传属于敏感操作，即使在自动模式下也需要人工确认。\n");
        }
    }
}
