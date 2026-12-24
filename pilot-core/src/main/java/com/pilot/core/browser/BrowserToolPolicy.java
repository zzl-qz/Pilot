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
 * 同样是点击、截图或上传，在哪个页面操作、会不会写文件，都会影响是否需要用户确认。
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

    // 截图只返回给模型时算查看页面，指定了 outputPath 还会在项目里写文件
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
        // 即使没有传 external，也要看当前标签页是不是已经打开了外网站点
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
        // 脚本能读写页面，只有满足本地免确认条件时才和普通点击一样处理
        return "evaluate".equals(action) && autonomousLocalActionExempt(action, args, effectiveTargetUrl(args));
    }

    // 这里只判断要不要问用户。即便是自动批准，执行时仍会检查禁止访问的主机
    boolean confirm(Map<String, Object> args) {
        if (autoApprove.getAsBoolean()) {
            return false;
        }
        String action = BrowserToolSchema.action(args);
        // 清理 Cookie 会影响这个浏览器里已登录的页面，不能沿用某个站点的脚本授权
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

        // 批量执行也可能在中途跳到支付页或上传文件，不能光看起始页面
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
        // 直接发调试命令和在脚本里调用它，都按当前站点的脚本授权来判断
        if ("cdp".equals(action)) {
            return !trustedFor("evaluate", args);
        }
        if ("script".equals(action) && scriptUsesUnsafeApi(args)) {
            return !autonomousLocalActionExempt(action, args, targetUrl) && !trustedFor("evaluate", args);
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
        if (!"batch".equals(action)) return "";
        for (String stepUrl : BrowserCommand.batchStepUrls(args)) {
            if (BrowserCommand.isPaymentUrl(stepUrl)) return stepUrl;
        }
        return "";
    }

    // 整批发出前就检查所有跳转地址，避免执行了一半才发现后面的站点不允许访问
    String checkDeniedHostError(String action, Map<String, Object> args, String targetUrl) {
        if (("navigate".equals(action) || "new_tab".equals(action) || "open".equals(action)) && !targetUrl.isBlank()) {
            return deniedHostError(targetUrl);
        }
        if (!"batch".equals(action)) return null;
        for (String stepUrl : BrowserCommand.batchStepUrls(args)) {
            String error = deniedHostError(stepUrl);
            if (error != null) return error;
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
     * 用户允许打开外网页面后，后续点击可以省略 external。把当时允许的主机一并交给浏览器核对。
     */
    void bindActiveExternalScope(String action, Map<String, Object> args, Map<String, Object> command) {
        inheritActiveExternalApproval(action, args, command);
        if (!Boolean.TRUE.equals(command.get("approvedExternal"))) return;
        String approvedUrl = effectiveTargetUrl(args);
        if (approvedUrl.isBlank()) approvedUrl = BrowserToolSchema.str(command.get("expected_url"));
        String approvedHost = BrowserCommand.hostOf(approvedUrl);
        if (!approvedHost.isEmpty()) command.put("approvedHost", approvedHost);
    }

    private String deniedHostError(String url) {
        String host = BrowserCommand.hostOf(url);
        if (host.isEmpty() || !isHostDenied(host)) return null;
        return "ERROR: 主机 " + host + " 在拒绝清单（PILOT_BROWSER_DENY_HOSTS）里，不能打开";
    }

    // 当前页的许可不能拿来打开另一个网址。调用方给了预期地址时也不能用当前页把它盖掉
    private void inheritActiveExternalApproval(String action, Map<String, Object> args, Map<String, Object> command) {
        if (Boolean.TRUE.equals(command.get("approvedExternal"))) return;
        if ("navigate".equals(action) || "new_tab".equals(action)) return;
        String declaredExpected = ToolSupport.stringArg(args, "expected_url");
        String liveUrl = backend.currentUrl(sessionId);
        if (!BrowserCommand.isExternalUrl(declaredExpected) && !BrowserCommand.isExternalUrl(liveUrl)) return;
        command.put("approvedExternal", true);
        String boundUrl = declaredExpected != null ? declaredExpected : Copies.trimmed(liveUrl);
        if (!boundUrl.isBlank()) command.put("expected_url", boundUrl);
    }

    private boolean isAutonomousLocalFenceTarget(Map<String, Object> args, String targetUrl) {
        if (!autonomousLocalFence.getAsBoolean() || external(args) || !isSafeAutonomousLoopbackUrl(targetUrl)) {
            return false;
        }
        if (args != null && Boolean.TRUE.equals(args.get("allowProfileClear"))) {
            return false;
        }
        // 真正接收文件、执行脚本的是当前标签页。参数写着 localhost 也得再查一次浏览器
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

    // 在本机调试时，哪些操作可以省掉这次确认
    private boolean autonomousLocalActionExempt(String action, Map<String, Object> args, String targetUrl) {
        if (!isAutonomousLocalFenceTarget(args, targetUrl)) {
            return false;
        }
        if ("evaluate".equals(action)) {
            return allowEvaluate;
        }
        // 脚本里还能调用浏览器调试命令或清理登录信息，这两种都超出了普通页面操作的范围
        if ("script".equals(action)) {
            return allowEvaluate && !scriptUsesCdp(args) && !scriptUsesProfileClear(args);
        }
        if ("upload".equals(action)) {
            // 必须每个文件都在工作区内且不敏感，不能只挑第一个文件检查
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

    // 一步需要确认，就先停下整批操作
    private boolean batchStepRequiresConfirmation(Map<String, Object> args) {
        for (String stepUrl : BrowserCommand.batchStepUrls(args)) {
            if (BrowserCommand.isAuthUrl(stepUrl) || BrowserCommand.isPaymentUrl(stepUrl)
                    || isNonAllowlistedExternalTarget(stepUrl)) {
                return true;
            }
        }

        // 上传步骤不一定带网址，前面遍历跳转地址时可能根本没看过它
        String targetUrl = effectiveTargetUrl(args);
        for (Map<String, Object> uploadStep : BrowserCommand.batchUploadSteps(args)) {
            if (!autonomousLocalActionExempt("upload", uploadStep, targetUrl)) {
                return true;
            }
        }
        return false;
    }

    // 授权记在具体站点上，拿不到页面地址时不能复用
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
