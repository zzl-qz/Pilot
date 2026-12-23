package com.pilot.core.browser;

import com.pilot.core.tool.ToolSupport;
import com.pilot.core.workspace.PathValidator;
import com.pilot.kit.util.Copies;
import lombok.Getter;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.function.BiPredicate;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;

/**
 * 浏览器工具权限策略协作者：统一管理只读/本地交互分类、站点与私网白名单、本地自治围栏和外网页面范围绑定
 */
class BrowserToolPolicy {

    private final BrowserBackend backend; // 浏览器后端，用于查询当前活跃页面 URL
    private final String sessionId; // 浏览器会话标识
    private final PathValidator paths; // 工作区路径校验器，用于敏感上传判定

    private BiPredicate<String, Map<String, Object>> siteTrust = (action, args) -> false; // 站点级脚本授权记忆
    private Predicate<String> domainAllowed = host -> false; // 外网域名白名单断言
    private String configuredAllowHosts = defaultEnv("PILOT_BROWSER_ALLOW_HOSTS"); // 显式主机放行清单
    private String configuredDenyHosts = defaultEnv("PILOT_BROWSER_DENY_HOSTS"); // 显式主机拒绝清单
    private BooleanSupplier autoApprove = () -> false; // 完全放行（AUTO）模式开关
    private BooleanSupplier autonomousLocalFence = () -> false; // 本地回环自治围栏开关
    @Getter
    private boolean allowEvaluate = true; // 是否允许执行 evaluate / cdp

    BrowserToolPolicy(BrowserBackend backend, String sessionId, PathValidator paths) {
        this.backend = backend;
        this.sessionId = sessionId;
        this.paths = paths;
    }

    void setSiteTrust(BiPredicate<String, Map<String, Object>> trust) {
        this.siteTrust = trust == null ? (action, args) -> false : trust;
    }

    void setDomainAllowlist(Predicate<String> allowed) {
        this.domainAllowed = allowed == null ? host -> false : allowed;
    }

    void setHostPolicy(String allowHosts, String denyHosts) {
        this.configuredAllowHosts = Copies.trimmed(allowHosts);
        this.configuredDenyHosts = Copies.trimmed(denyHosts);
    }

    void setAutoApprove(BooleanSupplier autoApprove) {
        this.autoApprove = autoApprove == null ? () -> false : autoApprove;
    }

    void setAutonomousLocalFence(BooleanSupplier autonomousLocalFence) {
        this.autonomousLocalFence = autonomousLocalFence == null ? () -> false : autonomousLocalFence;
    }

    void setAllowEvaluate(boolean allowEvaluate) {
        this.allowEvaluate = allowEvaluate;
    }

    boolean readOnly(Map<String, Object> args) {
        if (external(args)) {
            return false;
        }
        String action = BrowserToolSchema.action(args);
        if ("screenshot".equals(action) && hasOutputPath(args)) {
            return false;
        }
        // 参数不合法时只会返回错误说明，不必为此审批
        return action == null || !BrowserToolSchema.ACTIONS.contains(action)
                || BrowserToolSchema.OBSERVATIONS.contains(action);
    }

    boolean localInteraction(Map<String, Object> args) {
        if (isExternalCall(args)) {
            return false;
        }
        String action = BrowserToolSchema.action(args);
        if (action == null) {
            return false;
        }
        if ("screenshot".equals(action) && hasOutputPath(args)) {
            return true;
        }
        if (BrowserToolSchema.INTERACTIONS.contains(action)) {
            return true;
        }
        return "evaluate".equals(action) && autonomousLocalActionExempt(action, args, effectiveTargetUrl(args));
    }

    boolean confirm(Map<String, Object> args) {
        if (autoApprove.getAsBoolean()) {
            return false;
        }
        String action = BrowserToolSchema.action(args);
        if (args != null && Boolean.TRUE.equals(args.get("allowProfileClear"))) {
            return true;
        }
        if ("script".equals(action) && scriptUsesProfileClear(args)) {
            return true;
        }
        String targetUrl = effectiveTargetUrl(args);
        boolean isNavigation = "navigate".equals(action) || "new_tab".equals(action);
        if (action != null && (BrowserToolSchema.INTERACTIONS.contains(action) || isNavigation
                || "evaluate".equals(action))
                && (BrowserCommand.isAuthUrl(targetUrl) || BrowserCommand.isPaymentUrl(targetUrl))) {
            return true;
        }
        if ("batch".equals(action) && batchStepRequiresConfirmation(args)) {
            return true;
        }
        if ("upload".equals(action)) {
            return !autonomousLocalActionExempt(action, args, targetUrl);
        }
        if ("download".equals(action) && BrowserCommand.isSensitiveDownloadTarget(args, targetUrl)) {
            return true;
        }
        if (isNavigation && isNonAllowlistedExternalTarget(targetUrl)) {
            return true;
        }
        if ("evaluate".equals(action)) {
            if (autonomousLocalActionExempt(action, args, targetUrl)) {
                return false;
            }
            // 用户为「这个动作 + 这个站点」记住过授权时不再逐次审批
            return !trustedFor(action, args);
        }
        if ("cdp".equals(action)) {
            return !trustedFor("evaluate", args);
        }
        if ("script".equals(action) && scriptUsesUnsafeApi(args)) {
            if (autonomousLocalActionExempt(action, args, targetUrl)) {
                return false;
            }
            return !trustedFor("evaluate", args);
        }
        return "download".equals(action) && isExternalCall(args);
    }

    /**
     * 本次动作针对的页面地址：参数里没写就用运行时最近观测到的当前页
     */
    String effectiveTargetUrl(Map<String, Object> args) {
        String declared = BrowserToolSchema.targetUrl(args);
        if (!declared.isEmpty()) {
            return declared;
        }
        return Copies.trimmed(backend.currentUrl(sessionId));
    }

    boolean isNonAllowlistedExternalTarget(String targetUrl) {
        if (!BrowserCommand.isExternalUrl(targetUrl)) {
            return false;
        }
        String host = BrowserCommand.hostOf(targetUrl);
        return !host.isEmpty() && !isDomainOrLanAllowed(host);
    }

    boolean isExternalCall(Map<String, Object> args) {
        return external(args) || BrowserCommand.isExternalUrl(effectiveTargetUrl(args));
    }

    String paymentTargetUrl(String action, Map<String, Object> args, String targetUrl) {
        if ((BrowserToolSchema.INTERACTIONS.contains(action) || "evaluate".equals(action))
                && BrowserCommand.isPaymentUrl(targetUrl)) {
            return targetUrl;
        }
        if ("batch".equals(action)) {
            for (String stepUrl : BrowserCommand.batchStepUrls(args)) {
                if (BrowserCommand.isPaymentUrl(stepUrl)) {
                    return stepUrl;
                }
            }
        }
        return "";
    }

    String checkDeniedHostError(String action, Map<String, Object> args, String targetUrl) {
        if (("navigate".equals(action) || "new_tab".equals(action) || "open".equals(action)) && !targetUrl.isBlank()) {
            String host = BrowserCommand.hostOf(targetUrl);
            if (!host.isEmpty() && isHostDenied(host)) {
                return "ERROR: 主机 " + host + " 在拒绝清单（PILOT_BROWSER_DENY_HOSTS）里，不能打开";
            }
        }
        if ("batch".equals(action)) {
            for (String stepUrl : BrowserCommand.batchStepUrls(args)) {
                String host = BrowserCommand.hostOf(stepUrl);
                if (!host.isEmpty() && isHostDenied(host)) {
                    return "ERROR: 主机 " + host + " 在拒绝清单（PILOT_BROWSER_DENY_HOSTS）里，不能打开";
                }
            }
        }
        return null;
    }

    boolean isPrivateLanHostAllowed(String host) {
        if (!BrowserHostPolicy.isPrivateLanIpv4(host) || isHostDenied(host)) {
            return false;
        }
        return domainAllowed.test(host)
                || BrowserHostPolicy.isPrivateLanHostAllowedByRules(host, configuredAllowHosts, configuredDenyHosts);
    }

    /**
     * 对已打开的外网页面执行后续非导航动作时，由宿主补齐外网确认与页面绑定，避免省略重复 external=true 时被 sidecar 误拒
     */
    void bindActiveExternalScope(String action, Map<String, Object> args, Map<String, Object> command) {
        if (!Boolean.TRUE.equals(command.get("approvedExternal")) && !"navigate".equals(action)
                && !"new_tab".equals(action)) {
            String declaredExpected = ToolSupport.stringArg(args, "expected_url");
            String liveUrl = backend.currentUrl(sessionId);
            if (BrowserCommand.isExternalUrl(declaredExpected) || BrowserCommand.isExternalUrl(liveUrl)) {
                command.put("approvedExternal", true);
                String boundUrl = declaredExpected != null ? declaredExpected : Copies.trimmed(liveUrl);
                if (!boundUrl.isBlank()) {
                    command.put("expected_url", boundUrl);
                }
            }
        }
        if (Boolean.TRUE.equals(command.get("approvedExternal"))) {
            String approvedUrl = effectiveTargetUrl(args);
            if (approvedUrl.isBlank()) {
                approvedUrl = BrowserToolSchema.str(command.get("expected_url"));
            }
            String approvedHost = BrowserCommand.hostOf(approvedUrl);
            if (!approvedHost.isEmpty()) {
                command.put("approvedHost", approvedHost);
            }
        }
    }

    private boolean isAutonomousLocalFenceTarget(Map<String, Object> args, String targetUrl) {
        if (!autonomousLocalFence.getAsBoolean() || external(args) || !isSafeAutonomousLoopbackUrl(targetUrl)) {
            return false;
        }
        if (args != null && Boolean.TRUE.equals(args.get("allowProfileClear"))) {
            return false;
        }
        // evaluate/script/upload 均作用于当前活跃页面；必须以运行时观测到的 liveUrl 为准，防止伪造 url 参数绕过围栏
        String liveUrl = backend.currentUrl(sessionId);
        return isSafeAutonomousLoopbackUrl(liveUrl);
    }

    private static boolean isSafeAutonomousLoopbackUrl(String url) {
        if (url == null || url.isBlank()) {
            return false;
        }
        return BrowserCommand.isLoopbackUrl(url) && !BrowserCommand.isExternalUrl(url)
                && !BrowserCommand.isPaymentUrl(url) && !BrowserCommand.isAuthUrl(url);
    }

    private boolean autonomousLocalActionExempt(String action, Map<String, Object> args, String targetUrl) {
        if (!isAutonomousLocalFenceTarget(args, targetUrl)) {
            return false;
        }
        if ("evaluate".equals(action)) {
            return allowEvaluate;
        }
        if ("script".equals(action)) {
            return allowEvaluate && !scriptUsesCdp(args) && !scriptUsesProfileClear(args);
        }
        if ("upload".equals(action)) {
            return !BrowserCommand.hasSensitiveUploadFile(args, paths)
                    && BrowserCommand.areAllWorkspaceNonSensitiveUploadFiles(args, paths);
        }
        return false;
    }

    private boolean isDomainOrLanAllowed(String host) {
        if (host == null || host.isBlank() || BrowserHostPolicy.isHardBlockedHost(host) || isHostDenied(host)) {
            return false;
        }
        if (BrowserHostPolicy.isPrivateLanIpv4(host)) {
            return domainAllowed.test(host)
                    || BrowserHostPolicy.isPrivateLanHostAllowedByRules(host, configuredAllowHosts,
                            configuredDenyHosts);
        }
        return domainAllowed.test(host);
    }

    private boolean isHostDenied(String host) {
        return BrowserHostPolicy.matchesAnyPattern(configuredDenyHosts, host, true);
    }

    private boolean batchStepRequiresConfirmation(Map<String, Object> args) {
        for (String stepUrl : BrowserCommand.batchStepUrls(args)) {
            if (BrowserCommand.isAuthUrl(stepUrl) || BrowserCommand.isPaymentUrl(stepUrl)
                    || isNonAllowlistedExternalTarget(stepUrl)) {
                return true;
            }
        }
        String targetUrl = effectiveTargetUrl(args);
        for (Map<String, Object> uploadStep : BrowserCommand.batchUploadSteps(args)) {
            if (!autonomousLocalActionExempt("upload", uploadStep, targetUrl)) {
                return true;
            }
        }
        return false;
    }

    private boolean trustedFor(String action, Map<String, Object> args) {
        String url = effectiveTargetUrl(args);
        if (url.isEmpty()) {
            return false;
        }
        Map<String, Object> scoped = new LinkedHashMap<>(args == null ? Map.of() : args);
        scoped.put("url", url);
        return siteTrust.test(action, scoped);
    }

    private static boolean external(Map<String, Object> args) {
        return args != null && Boolean.TRUE.equals(args.get("external"));
    }

    private static boolean hasOutputPath(Map<String, Object> args) {
        return ToolSupport.stringArg(args, "outputPath") != null;
    }

    private static boolean scriptUsesUnsafeApi(Map<String, Object> args) {
        String code = ToolSupport.stringArg(args, "script");
        return (code != null && code.contains(".evaluate(")) || scriptUsesCdp(args);
    }

    private static boolean scriptUsesCdp(Map<String, Object> args) {
        String code = ToolSupport.stringArg(args, "script");
        return code != null && code.contains(".cdp(");
    }

    private static boolean scriptUsesProfileClear(Map<String, Object> args) {
        if (args != null && Boolean.TRUE.equals(args.get("allowProfileClear"))) {
            return true;
        }
        String code = ToolSupport.stringArg(args, "script");
        if (code == null) {
            return false;
        }
        String lower = code.toLowerCase(Locale.ROOT);
        return lower.contains("clearbrowsercookies") || lower.contains("clearbrowsercache")
                || lower.contains("cleardatafororigin") || lower.contains("allowprofileclear");
    }

    private static String defaultEnv(String key) {
        return Copies.trimmed(System.getenv(key));
    }
}
