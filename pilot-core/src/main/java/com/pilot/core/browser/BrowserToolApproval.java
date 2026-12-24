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

    // 生成展示在审批弹窗里的人类可读说明：列出动作、目标页、定位元素、目的、上传清单及风险提示
    static String description(BrowserToolPolicy policy, PathValidator paths, Map<String, Object> args) {
        // 先拼基础四件套：操作名、目标 URL、元素定位与调用方写的 purpose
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

        // 再按动作类型补充截图输出路径、批量导航清单、上传文件摘要和针对性风险引导
        String outputPath = ToolSupport.stringArg(args, "outputPath");
        if ("screenshot".equals(action) && outputPath != null) {
            sb.append("- 输出路径：").append(outputPath).append('\n');
        }
        appendBatchSummary(sb, action, args);
        appendUploadSummary(sb, action, args, paths);
        appendRiskGuidance(policy, sb, action, targetUrl, args);
        return sb.toString().stripTrailing();
    }

    // 审批卡需要知道用户这次允许的是哪个站点、什么操作，才能决定能否记住这次选择
    static Map<String, Object> binding(BrowserToolPolicy policy, Map<String, Object> args) {
        // 解析动作、规范 origin/域名，并判断是否为非敏感页的未加白外网导航
        String action = BrowserToolSchema.action(args);
        String targetUrl = policy.effectiveTargetUrl(args);
        String origin = BrowserCommand.originOf(targetUrl);
        String domain = BrowserCommand.hostOf(targetUrl);
        boolean isNavigation = "navigate".equals(action) || "new_tab".equals(action);
        boolean isSensitivePage = BrowserCommand.isAuthUrl(targetUrl) || BrowserCommand.isPaymentUrl(targetUrl);
        boolean isUnlistedDomain = isNavigation && policy.isNonAllowlistedExternalTarget(targetUrl);

        // 组装绑定 Map：仅非敏感的未加白外网才给域名级加白按钮，防止用户误把登录/支付页加永久白名单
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

        // 标注敏感原因与高风险标记，供审批栏决定样式和二次确认提示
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

    // 按优先级追加场景化的风险提示与可选放行文案（evaluate / 危险下载 / 登录支付页 / 未加白外网）
    private static void appendRiskGuidance(BrowserToolPolicy policy, StringBuilder sb, String action, String targetUrl,
            Map<String, Object> args) {
        // 脚本执行和敏感下载优先提示；登录/支付页提醒优先用人工接管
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
            // 普通未加白外网导航提示用户可以选择本次/会话/永久加白
            String domain = BrowserCommand.hostOf(targetUrl);
            sb.append("- 放行选项：站点 ").append(domain).append(" 尚未加入白名单，可选择「仅本次允许 / 本次对话允许该域名 / 始终允许」。\n");
        }
    }

    // 归类触发审批的主原因标签，供前端展示对应图标和文案
    private static String sensitiveReasonOf(String action, String targetUrl, Map<String, Object> args,
            boolean isUnlistedDomain) {
        // 文件读写类原因优先级高于页面类型原因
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

    // batch 含 navigate 步骤时，把所有目标地址列在审批卡上供用户一眼核对
    private static void appendBatchSummary(StringBuilder sb, String action, Map<String, Object> args) {
        if (!"batch".equals(action)) return;
        List<String> stepUrls = BrowserCommand.batchStepUrls(args);
        if (!stepUrls.isEmpty()) sb.append("- 批量导航地址：").append(String.join("、", stepUrls)).append('\n');
    }

    // upload 动作列出所有待传文件及大小，命中敏感路径（如 .env/私钥）时加重风险提示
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
