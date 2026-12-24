package com.pilot.server.coordination;

import java.util.List;
import java.util.Map;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import com.pilot.core.coordination.CoordinationRefusedException;
import com.pilot.core.coordination.DelegationPatrolRecord;
import com.pilot.core.session.repository.SessionRepository;
import com.pilot.kit.util.Checks;
import com.pilot.server.coordination.CoordinationWatchdog.WatchdogStatus;
import com.pilot.server.coordination.SessionCoordinationController.Refusal;
import com.pilot.server.coordination.SessionDelegationOrchestrator.DelegationView;
import com.pilot.server.coordination.SessionDelegationOrchestrator.DispatchRequest;
import com.pilot.server.coordination.SessionDelegationOrchestrator.MergeResult;
import com.pilot.server.coordination.SessionDelegationOrchestrator.SteerResult;

/**
 * 多会话主从委派与主动看门狗 REST 控制器。
 *
 * <p>严格对齐前端委派与看门狗字段契约，并将 {@link CoordinationRefusedException}
 * 统一映射为 403/404/409 结构化拒绝响应。
 */
@RestController
public class SessionDelegationController {

    private final SessionDelegationOrchestrator orchestrator; // 多会话委派编排服务
    private final CoordinationWatchdog watchdog; // 主动看门狗服务
    private final SessionRepository sessions; // 会话仓储
    private final SessionPresenceRegistry presence; // 可选会话在线登记表

    public SessionDelegationController(SessionDelegationOrchestrator orchestrator, CoordinationWatchdog watchdog,
        SessionRepository sessions, SessionPresenceRegistry presence) {
        this.orchestrator = Checks.isNotNull(orchestrator, "orchestrator 不能为空");
        this.watchdog = Checks.isNotNull(watchdog, "watchdog 不能为空");
        this.sessions = Checks.isNotNull(sessions, "sessions 不能为空");
        this.presence = presence;
    }

    /** GET /api/sessions/{sessionId}/delegations 响应结构。 */
    public record SessionDelegationsPayload(List<DelegationView> masterDelegations,
        List<DelegationView> workerDelegations) {
    }

    /** POST /api/sessions/{sessionId}/delegations 请求体。 */
    public record DispatchCommand(String workerSessionId, String title, String objective, String acceptanceCriteria,
        Boolean isolatedWorktree, Boolean autoRetry, String skill, String modelProfileId) {
    }

    /** POST /api/sessions/{sessionId}/delegations/{delegationId}/steer 请求体。 */
    public record SteerCommand(String message) {
    }

    /** POST /api/sessions/{sessionId}/delegations/{delegationId}/cancel 可选请求体。 */
    public record CancelCommand(String reason) {
    }

    @GetMapping("/api/sessions/{sessionId}/delegations")
    public SessionDelegationsPayload listDelegations(@PathVariable String sessionId) {
        requireSessionExists(sessionId);
        touchPresence(sessionId);
        return new SessionDelegationsPayload(orchestrator.listMasterViews(sessionId),
            orchestrator.listWorkerViews(sessionId));
    }

    @PostMapping("/api/sessions/{sessionId}/delegations")
    public DelegationView dispatch(@PathVariable String sessionId, @RequestBody DispatchCommand body) {
        Checks.isNotNull(body, "请求体不能为空");
        touchPresence(sessionId);
        DispatchRequest request = DispatchRequest.of(sessionId, body.workerSessionId(), body.title(), body.objective())
            .withCriteria(body.acceptanceCriteria()).withOptions(Boolean.TRUE.equals(body.isolatedWorktree()),
                body.autoRetry() == null || body.autoRetry(), body.skill(), body.modelProfileId());
        return orchestrator.dispatch(request);
    }

    @PostMapping("/api/sessions/{sessionId}/delegations/{delegationId}/steer")
    public SteerResult steer(@PathVariable String sessionId, @PathVariable String delegationId,
        @RequestBody SteerCommand body) {
        Checks.isNotNull(body, "请求体不能为空");
        touchPresence(sessionId);
        return orchestrator.steer(sessionId, delegationId, body.message());
    }

    @PostMapping("/api/sessions/{sessionId}/delegations/{delegationId}/cancel")
    public DelegationView cancel(@PathVariable String sessionId, @PathVariable String delegationId,
        @RequestBody(required = false) CancelCommand body) {
        touchPresence(sessionId);
        String reason = body == null ? "" : body.reason();
        return orchestrator.cancel(sessionId, delegationId, reason);
    }

    @PostMapping("/api/sessions/{sessionId}/delegations/{delegationId}/merge")
    public MergeResult merge(@PathVariable String sessionId, @PathVariable String delegationId) {
        touchPresence(sessionId);
        return orchestrator.merge(sessionId, delegationId);
    }

    @GetMapping("/api/coordination/watchdog/status")
    public WatchdogStatus watchdogStatus() {
        return watchdog.status();
    }

    @PostMapping("/api/coordination/watchdog/patrol")
    public DelegationPatrolRecord triggerPatrol() {
        return watchdog.patrolNow();
    }

    @ExceptionHandler(CoordinationRefusedException.class)
    public ResponseEntity<Refusal> refused(CoordinationRefusedException refused) {
        return ResponseEntity.status(statusOf(refused)).body(Refusal.of(refused));
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Map<String, String>> badRequest(IllegalArgumentException error) {
        String message = error.getMessage() == null || error.getMessage().isBlank() ? "参数无效" : error.getMessage();
        return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(Map.of("code", "BAD_REQUEST", "message", message));
    }

    @ExceptionHandler(IllegalStateException.class)
    public ResponseEntity<Map<String, String>> conflict(IllegalStateException error) {
        String message = error.getMessage() == null || error.getMessage().isBlank() ? "当前状态冲突" : error.getMessage();
        return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("code", "CONFLICT", "message", message));
    }

    private void requireSessionExists(String sessionId) {
        Checks.isTrue(sessions.find(sessionId).isPresent(),
            () -> new CoordinationRefusedException(CoordinationRefusedException.NOT_FOUND, null, null,
                "没有这个会话：" + sessionId));
    }

    private void touchPresence(String sessionId) {
        if (presence != null) {
            presence.markOnline(sessionId);
        }
    }

    private static HttpStatus statusOf(CoordinationRefusedException refused) {
        return switch (refused.code()) {
            case CoordinationRefusedException.NOT_FOUND -> HttpStatus.NOT_FOUND;
            case CoordinationRefusedException.CLAIMED, CoordinationRefusedException.CLOSED -> HttpStatus.CONFLICT;
            default -> HttpStatus.FORBIDDEN;
        };
    }
}
