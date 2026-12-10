package com.pilot.server.security;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

/**
 * 扫描全部 Spring Controller 写接口，验证 {@link LocalControlGuard} 保持 Fail-Closed：
 * 只有经审计的无提权工作流端点豁免，其余写接口（含新增管理/执行端点）一律强制受保护。
 */
@SpringBootTest(properties = {"pilot.store=memory", "pilot.desktop.launch=false", "pilot.browser.enabled=false",
    "pilot.web-search.local=false", "pilot.mobile.provision=false", "pilot.runtime.provision=false"})
class LocalControlGuardAuditTest {
    private static final Set<String> AUDITED_EXEMPT_PATTERNS =
        Set.of("POST /api/sessions", "POST /api/sessions/{id}/messages", "POST /api/sessions/{id}/continue",
            "POST /api/sessions/{id}/steer", "POST /api/runs/{runId}/cancel", "POST /api/runs/{runId}/pause",
            "POST /api/submissions/ack", "POST /api/mobile/receipts/ack");

    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    RequestMappingHandlerMapping mappings;

    @Test
    void everyMutatingControllerEndpointIsFailClosedUnlessExplicitlyAudited() {
        List<String> unexpectedExempt = new ArrayList<>();
        int checkedMutations = 0;
        for (var info : mappings.getHandlerMethods().keySet()) {
            Set<RequestMethod> methods = info.getMethodsCondition().getMethods();
            Set<String> patterns = info.getPatternValues();
            for (RequestMethod method : methods) {
                if (method == RequestMethod.GET || method == RequestMethod.HEAD || method == RequestMethod.OPTIONS
                    || method == RequestMethod.TRACE) {
                    continue;
                }
                for (String pattern : patterns) {
                    if (!pattern.startsWith("/api/")) {
                        continue;
                    }
                    checkedMutations++;
                    String sample = pattern.replaceAll("\\{[^}]+}", "sample_id");
                    String key = method.name() + " " + pattern;
                    boolean protectedByGuard = LocalControlGuard.isProtectedMutation(method.name(), sample);
                    if (AUDITED_EXEMPT_PATTERNS.contains(key)) {
                        assertFalse(protectedByGuard, "已审计豁免的工作流入口不应被误拦截：" + key);
                    } else if (!protectedByGuard) {
                        unexpectedExempt.add(key);
                    }
                }
            }
        }
        assertTrue(checkedMutations >= 80, "应扫描到全量 API 写端点，实际仅 " + checkedMutations);
        assertTrue(unexpectedExempt.isEmpty(),
            "发现未受 LocalControlGuard 保护的写接口：\n" + String.join("\n", unexpectedExempt));
        assertTrue(LocalControlGuard.isProtectedMutation("POST", "/api/future/privileged-action"),
            "未知新增写接口必须默认 Fail-Closed");
    }
}
