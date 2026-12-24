package com.pilot.server.coordination;

import java.time.Duration;
import java.time.Instant;
import java.util.Locale;
import java.util.Map;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import com.pilot.core.coordination.CoordinationClaim;
import com.pilot.core.coordination.CoordinationClaimKind;
import com.pilot.core.coordination.CoordinationHandoff;
import com.pilot.core.coordination.CoordinationRefusedException;
import com.pilot.core.coordination.CoordinationRequest;
import com.pilot.core.coordination.CoordinationSnapshot;
import com.pilot.core.coordination.SessionCoordinationService;
import com.pilot.core.session.model.Session;
import com.pilot.core.session.repository.SessionRepository;
import com.pilot.kit.util.Checks;
import com.pilot.server.multi.WorkspaceOverviewService;

import lombok.extern.slf4j.Slf4j;

/**
 * 发起方由路径里的会话编号确定。在这里可以请求别的会话协助、认领文件或交接任务。
 * 谁有权接收、撤销或释放，统一由 {@link SessionCoordinationService} 判断。
 */
@Slf4j
@RestController
@RequestMapping("/api/sessions/{sessionId}/coordination")
public class SessionCoordinationController {

    private final SessionCoordinationService coordination; // 跨会话协调协议服务
    private final SessionRepository sessions; // 会话仓储
    private final WorkspaceOverviewService overview; // 工作区总览查询服务
    private final SessionPresenceRegistry presence; // 会话运行时在线登记表

    public SessionCoordinationController(SessionCoordinationService coordination, SessionRepository sessions,
        WorkspaceOverviewService overview, SessionPresenceRegistry presence) {
        this.coordination = Checks.isNotNull(coordination, "coordination 不能为空");
        this.sessions = Checks.isNotNull(sessions, "sessions 不能为空");
        this.overview = Checks.isNotNull(overview, "overview 不能为空");
        this.presence = Checks.isNotNull(presence, "presence 不能为空");
    }

    /** 看板一次性拉齐：协调快照 + 现有工作区概览（沙箱、仲裁、占用者）。 */
    public record CoordinationBoard(CoordinationSnapshot snapshot, WorkspaceOverviewService.Overview overview) {
    }

    public record RequestCommand(String toSessionId, String reason, String taskId) {
    }

    public record ClaimCommand(String path, String kind, Long ttlSeconds) {
    }

    public record HandoffCommand(String toSessionId, String taskId, String summary) {
    }

    public record PathCheck(String path) {
    }

    /** 拒绝时给界面的结构化原因：码 + 占用方 + 位置，便于直接提示用户。 */
    public record Refusal(String code, String ownerSessionId, String path, String message) {
        static Refusal of(CoordinationRefusedException refused) {
            return new Refusal(refused.code(), refused.ownerSessionId(), refused.resource(), refused.getMessage());
        }
    }

    /** 进入任一协调接口前刷新发起会话的在线时间戳。 */
    @ModelAttribute
    public void touch(@PathVariable String sessionId) {
        presence.markOnline(sessionId);
    }

    /** 看板把会话间的请求和文件占用放在一起，能读到工作区时再附上概览。 */
    @GetMapping
    public CoordinationBoard board(@PathVariable String sessionId) {
        CoordinationSnapshot snapshot = coordination.snapshot(sessionId);
        return new CoordinationBoard(snapshot, overviewOf(sessionId));
    }

    @PostMapping("/requests")
    public CoordinationRequest request(@PathVariable String sessionId, @RequestBody RequestCommand body) {
        return coordination.request(sessionId, body.toSessionId(), body.reason(), body.taskId());
    }

    /** 协作请求的收尾动作：接受、拒绝只给目标会话，撤销只给发起会话。 */
    @PostMapping("/requests/{requestId}/{action}")
    public CoordinationRequest resolveRequest(@PathVariable String sessionId, @PathVariable String requestId,
        @PathVariable String action) {
        return switch (action) {
            case "accept" -> coordination.acceptRequest(sessionId, requestId);
            case "decline" -> coordination.declineRequest(sessionId, requestId);
            case "withdraw" -> coordination.withdrawRequest(sessionId, requestId);
            default -> throw new ResponseStatusException(HttpStatus.NOT_FOUND, "未知的请求动作: " + action);
        };
    }

    @PostMapping("/claims")
    public CoordinationClaim claim(@PathVariable String sessionId, @RequestBody ClaimCommand body) {
        return coordination.claim(sessionId, body.path(), kind(body.kind()), ttl(body.ttlSeconds()));
    }

    @DeleteMapping("/claims/{claimId}")
    public CoordinationClaim release(@PathVariable String sessionId, @PathVariable String claimId) {
        return coordination.release(sessionId, claimId);
    }

    /** 这里只检查是否有别的会话占用路径，检查通过也没有替当前会话锁住它。 */
    @PostMapping("/unclaimed-check")
    public Map<String, Object> requireUnclaimed(@PathVariable String sessionId, @RequestBody PathCheck body) {
        coordination.requireUnclaimed(sessionId, body.path());
        return Map.of("path", body.path(), "claimed", false);
    }

    @PostMapping("/handoffs")
    public CoordinationHandoff handoff(@PathVariable String sessionId, @RequestBody HandoffCommand body) {
        return coordination.handoff(sessionId, body.toSessionId(), body.taskId(), body.summary());
    }

    /** 接收方只能接受或拒绝这次交接，其他动作不属于这个入口。 */
    @PostMapping("/handoffs/{handoffId}/{action}")
    public CoordinationHandoff resolveHandoff(@PathVariable String sessionId, @PathVariable String handoffId,
        @PathVariable String action) {
        return switch (action) {
            case "accept" -> coordination.acceptHandoff(sessionId, handoffId);
            case "decline" -> coordination.declineHandoff(sessionId, handoffId);
            default -> throw new ResponseStatusException(HttpStatus.NOT_FOUND, "未知的交接动作: " + action);
        };
    }

    /** 看板用的在线指标，便于确认在线判定是否依赖 TTL。 */
    @GetMapping("/presence")
    public Map<String, Object> presenceMetrics() {
        return Map.of("metrics", presence.metrics(), "timestamp", Instant.now().toString());
    }

    @ExceptionHandler(CoordinationRefusedException.class)
    public ResponseEntity<Refusal> refused(CoordinationRefusedException refused) {
        return ResponseEntity.status(statusOf(refused)).body(Refusal.of(refused));
    }

    /** 路径已占用或请求已结束都属于状态冲突，方便页面提示刷新或联系占用方。 */
    private static HttpStatus statusOf(CoordinationRefusedException refused) {
        return switch (refused.code()) {
            case CoordinationRefusedException.NOT_FOUND -> HttpStatus.NOT_FOUND;
            case CoordinationRefusedException.CLAIMED, CoordinationRefusedException.CLOSED -> HttpStatus.CONFLICT;
            default -> HttpStatus.FORBIDDEN;
        };
    }

    /** 没有关联目录或目录暂时不可读时，仍然允许查看会话之间的协作记录。 */
    private WorkspaceOverviewService.Overview overviewOf(String sessionId) {
        Session session = sessions.find(sessionId).orElse(null);
        if (session == null || session.workspace() == null || session.workspace().isBlank()) {
            return null;
        }
        try {
            return overview.overview(session.workspace());
        } catch (RuntimeException unavailable) {
            // 主目录不可读时看板仍展示协调状态，仅省略工作区概览
            log.debug("会话 {} 的工作区概览不可用：{}", sessionId, unavailable.getMessage());
            return null;
        }
    }

    /** 没写占用类型就按普通文件处理，显式写错则告诉调用方。 */
    private static CoordinationClaimKind kind(String kind) {
        if (kind == null || kind.isBlank()) {
            return CoordinationClaimKind.FILE;
        }
        try {
            return CoordinationClaimKind.valueOf(kind.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException unknown) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "未知的占用类型: " + kind, unknown);
        }
    }

    private static Duration ttl(Long seconds) {
        return seconds == null || seconds <= 0 ? null : Duration.ofSeconds(seconds);
    }
}
