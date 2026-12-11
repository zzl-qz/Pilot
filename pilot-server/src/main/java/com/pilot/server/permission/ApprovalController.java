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

/** 客户端 → 服务端的审批入口：唤醒在 callId 上阻塞的 Agent 线程，并在放行前原子写入域名或钩子信任授权。 */
@RestController
@RequestMapping("/api/approvals")
public class ApprovalController {
    private static final String SCOPE_SESSION_DOMAIN = "session_domain";
    private static final String SCOPE_ALWAYS_DOMAIN = "always_domain";
    private static final String SCOPE_ALWAYS_HOOK = "always_hook";

    private final ApprovalBroker approvals;
    private BrowserDomainTrustStore browserDomainTrust;
    private HookTrustStore hookTrustStore;

    public ApprovalController(ApprovalBroker approvals) {
        this.approvals = approvals;
    }

    @Autowired(required = false)
    public void setBrowserDomainTrust(BrowserDomainTrustStore browserDomainTrust) {
        this.browserDomainTrust = browserDomainTrust;
    }

    @Autowired(required = false)
    public void setHookTrustStore(HookTrustStore hookTrustStore) {
        this.hookTrustStore = hookTrustStore;
    }

    @PostMapping("/{callId}")
    public ApprovalResponse resolve(@PathVariable String callId,
        @RequestBody(required = false) ApprovalRequest request) {
        Checks.isTrue(request != null,
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "body with approved=true/false is required"));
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

    @GetMapping
    public List<PendingApproval> pending() {
        return approvals.pending();
    }

    private void applyHookTrust(PendingApproval pending, String rawScope) {
        if (hookTrustStore == null || rawScope == null || rawScope.isBlank() || pending.args() == null) {
            return;
        }
        String scope = rawScope.strip().toLowerCase(Locale.ROOT);
        if (!SCOPE_ALWAYS_HOOK.equals(scope) && !"trust_hook".equals(scope) && !"always".equals(scope)) {
            return;
        }
        Object rawFingerprint = pending.args().get("hookFingerprint");
        Object rawWorkspace = pending.args().get("hookWorkspace");
        if (rawFingerprint instanceof String fp && !fp.isBlank() && rawWorkspace instanceof String ws
            && !ws.isBlank()) {
            hookTrustStore.trust(Path.of(ws.strip()), fp.strip());
        }
    }

    private void applyBrowserDomainTrust(PendingApproval pending, String rawScope) {
        if (browserDomainTrust == null || rawScope == null || rawScope.isBlank()) {
            return;
        }
        String scope = rawScope.strip().toLowerCase(Locale.ROOT);
        if (!SCOPE_SESSION_DOMAIN.equals(scope) && !SCOPE_ALWAYS_DOMAIN.equals(scope)) {
            return;
        }
        String domain = extractBrowserDomain(pending.args());
        if (domain.isEmpty()) {
            return;
        }
        if (SCOPE_SESSION_DOMAIN.equals(scope)) {
            browserDomainTrust.allowForSession(pending.sessionId(), domain);
        } else {
            browserDomainTrust.allowAlways(domain);
        }
    }

    private static String extractBrowserDomain(Map<String, Object> args) {
        if (args == null || args.isEmpty()) {
            return "";
        }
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
