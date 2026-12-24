package com.pilot.server.permission;

import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import com.pilot.core.approval.ApprovalBroker;
import com.pilot.core.approval.PendingApproval;
import com.pilot.core.browser.BrowserCommand;
import com.pilot.core.hook.HookTrustStore;
import com.pilot.kit.util.Checks;
import com.pilot.server.browser.BrowserDomainTrustStore;

/**
 * 客户端审批入口：唤醒在 callId 上阻塞的 Agent 线程，并在放行前原子写入域名或钩子信任授权。
 */
@RestController
@RequestMapping("/api/approvals")
public class ApprovalController {

    private static final String SCOPE_SESSION_DOMAIN = "session_domain"; // 当前会话内放行该浏览器域名
    private static final String SCOPE_ALWAYS_DOMAIN = "always_domain"; // 永久放行该浏览器域名
    private static final String SCOPE_ALWAYS_HOOK = "always_hook"; // 永久信任该工作区钩子指纹

    private final ApprovalBroker approvals; // 审批注册表与线程唤醒代理
    private BrowserDomainTrustStore browserDomainTrust; // 可选的浏览器域名信任存储
    private HookTrustStore hookTrustStore; // 可选的工作区钩子指纹信任存储

    public ApprovalController(ApprovalBroker approvals) {
        this.approvals = Checks.isNotNull(approvals, "approvals 不能为空");
    }

    @Autowired(required = false)
    public void setBrowserDomainTrust(BrowserDomainTrustStore browserDomainTrust) {
        this.browserDomainTrust = browserDomainTrust;
    }

    @Autowired(required = false)
    public void setHookTrustStore(HookTrustStore hookTrustStore) {
        this.hookTrustStore = hookTrustStore;
    }

    /** 处理单条待审批请求，放行前按 trustScope 原子写入域名或钩子信任授权。 */
    @PostMapping("/{callId}")
    public ApprovalResponse resolve(@PathVariable String callId,
        @RequestBody(required = false) ApprovalRequest request) {
        Checks.isNotNull(request,
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "body with approved=true/false is required"));

        // 放行前先落盘信任授权，确保唤醒后立刻可见
        PendingApproval pending = request.approved() ? approvals.find(callId).orElse(null) : null;
        if (pending != null) {
            applyBrowserDomainTrust(pending, request.trustScope());
            applyHookTrust(pending, request.trustScope());
        }

        boolean resolved = approvals.resolve(callId, request.approved(), request.reason());
        Checks.isTrue(resolved, () -> new ResponseStatusException(HttpStatus.NOT_FOUND,
            "no pending approval for callId " + callId + "（可能已超时或已处理）"));
        return new ApprovalResponse(callId, request.approved(), true);
    }

    /** 列出当前所有等待人工确认的审批请求。 */
    @GetMapping
    public List<PendingApproval> pending() {
        return approvals.pending();
    }

    /** 只在用户明确选择长期信任时，记住这一个工作区里的这份钩子。 */
    private void applyHookTrust(PendingApproval pending, String rawScope) {
        if (hookTrustStore == null || rawScope == null || rawScope.isBlank() || pending.args() == null) {
            return;
        }
        String scope = rawScope.strip().toLowerCase(Locale.ROOT);
        if (!SCOPE_ALWAYS_HOOK.equals(scope) && !"trust_hook".equals(scope) && !"always".equals(scope)) {
            return;
        }
        // 工作区和指纹都从原审批单取，不能把一次确认借给其他脚本。
        Object rawFingerprint = pending.args().get("hookFingerprint");
        Object rawWorkspace = pending.args().get("hookWorkspace");
        if (rawFingerprint instanceof String fp && !fp.isBlank() && rawWorkspace instanceof String ws
            && !ws.isBlank()) {
            hookTrustStore.trust(Path.of(ws.strip()), fp.strip());
        }
    }

    /** 同样是允许访问网站，要分清这次会话可用还是以后也能用。 */
    private void applyBrowserDomainTrust(PendingApproval pending, String rawScope) {
        if (browserDomainTrust == null || rawScope == null || rawScope.isBlank()) {
            return;
        }
        String scope = rawScope.strip().toLowerCase(Locale.ROOT);
        if (!SCOPE_SESSION_DOMAIN.equals(scope) && !SCOPE_ALWAYS_DOMAIN.equals(scope)) {
            return;
        }
        // 回到待审批请求中找真正要打开的域名，找不到就不记授权。
        String domain = extractBrowserDomain(pending.args());
        if (domain.isEmpty()) {
            return;
        }
        // 临时授权跟会话走，不能写到其他会话也会用的信任列表。
        if (SCOPE_SESSION_DOMAIN.equals(scope)) {
            browserDomainTrust.allowForSession(pending.sessionId(), domain);
        } else {
            browserDomainTrust.allowAlways(domain);
        }
    }

    /** 从不同版本的浏览器审批参数中取出要授权的主机名。 */
    private static String extractBrowserDomain(Map<String, Object> args) {
        if (args == null || args.isEmpty()) {
            return "";
        }
        // 有明确域名就用它，旧请求只带来源或网址时再从地址里取。
        if (args.get("browserDomain") instanceof String domain && !domain.isBlank()) {
            return domain.strip().toLowerCase(Locale.ROOT);
        }
        if (args.get("browserOrigin") instanceof String origin && !origin.isBlank()) {
            return BrowserCommand.hostOf(origin);
        }
        if (args.get("url") instanceof String url && !url.isBlank()) {
            return BrowserCommand.hostOf(url);
        }
        return "";
    }

    public record ApprovalRequest(boolean approved, String reason, String trustScope) {
        public ApprovalRequest(boolean approved) {
            this(approved, null, null);
        }

        public ApprovalRequest(boolean approved, String reason) {
            this(approved, reason, null);
        }
    }

    public record ApprovalResponse(String callId, boolean approved, boolean resolved) {
    }
}
