package com.pilot.core.coordination;

import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import com.pilot.core.session.model.Session;
import com.pilot.core.session.repository.SessionRepository;
import com.pilot.kit.util.Checks;

import lombok.Getter;

/**
 * 会话协调服务的共享状态容器：集中持有并发锁、内存台账、持久化与校验/事件构建原语
 */
@Getter
class SessionCoordinationState {

    private final SessionRepository sessions; // 会话仓储
    private final CoordinationScopeResolver scopes; // 协调范围解析器
    private final WorkspaceEventPublisher events; // 工作区事件发布器
    private final CoordinationSnapshotStore store; // 协调状态快照存储
    private final SessionPresence presence; // 运行时在线状态来源
    private final Clock clock; // 统一时间源
    private final Duration claimTtl; // 默认路径占用租约
    private final Duration handoffTtl; // 默认交接待办期限
    private final Duration requestTtl; // 默认协作请求期限
    private final Duration stallTimeout; // 运行中会话静默停滞阈值
    private final Object lock = new Object(); // 协调状态互斥锁
    private final List<CoordinationRequest> requests = new ArrayList<>(); // 协作请求台账
    private final List<CoordinationClaim> claims = new ArrayList<>(); // 路径占用台账
    private final List<CoordinationHandoff> handoffs = new ArrayList<>(); // 任务交接台账
    private final Set<String> announcedAlerts = new HashSet<>(); // 已广播的活跃告警签名

    /** 校验基础依赖并在启动时把上次落盘的持久协调条目恢复回内存台账 */
    SessionCoordinationState(SessionRepository sessions, CoordinationScopeResolver scopes,
        WorkspaceEventPublisher events, CoordinationSnapshotStore store, CoordinationSettings settings) {
        this.sessions = Checks.isNotNull(sessions, "sessions 不能为空");
        this.scopes = Checks.isNotNull(scopes, "scopes 不能为空");
        this.events = Checks.isNotNull(events, "events 不能为空");
        this.store = Checks.isNotNull(store, "store 不能为空");
        Checks.isNotNull(settings, "settings 不能为空");
        this.presence = settings.presence();
        this.clock = settings.clock();
        this.claimTtl = settings.claimTtl();
        this.handoffTtl = settings.handoffTtl();
        this.requestTtl = settings.requestTtl();
        this.stallTimeout = settings.stallTimeout();

        // 启动时恢复上次落盘的持久协调条目
        CoordinationSnapshot saved = this.store.load();
        requests.addAll(saved.requests());
        claims.addAll(saved.claims());
        handoffs.addAll(saved.handoffs());
    }

    Instant now() {
        return clock.instant();
    }

    static String newId() {
        return UUID.randomUUID().toString();
    }

    /** 查找必填会话，不存在直接抛 NOT_FOUND 拒绝异常 */
    Session requireSession(String sessionId) {
        return sessions.find(sessionId)
            .orElseThrow(() -> new CoordinationRefusedException(CoordinationRefusedException.NOT_FOUND, null, null,
                "没有这个会话：" + sessionId));
    }

    ProjectCoordinationScope resolveScope(Session session) {
        return scopes.resolve(session);
    }

    boolean shares(ProjectCoordinationScope callerScope, Session candidate) {
        return callerScope.sharesCoordinationWith(scopes.resolve(candidate));
    }

    /** 校验两个会话共享协调范围，跨项目或目录无交集直接抛 OUT_OF_SCOPE */
    void requireSharedScope(Session from, Session to) {
        Checks.isTrue(scopes.resolve(from).sharesCoordinationWith(scopes.resolve(to)),
            () -> new CoordinationRefusedException(CoordinationRefusedException.OUT_OF_SCOPE, to.id(), null,
                "目标会话不在你的协调范围内：" + to.id()));
    }

    /** 校验路径非空并归一化为真实路径字符串，作为路径占用比较的唯一基准 */
    String canonicalPath(String path) {
        String clean = Checks.isNotBlank(path,
            () -> new CoordinationRefusedException(CoordinationRefusedException.NOT_FOUND, null, null, "路径不能为空"));
        return ProjectCoordinationScope.canonical(toPath(clean)).toString();
    }

    /** 把路径字符串解析为 Path，非法字符直接转成业务拒绝异常 */
    Path toPath(String path) {
        try {
            return Path.of(path);
        } catch (InvalidPathException invalid) {
            throw new CoordinationRefusedException(CoordinationRefusedException.NOT_FOUND, null, path,
                "路径无法解析：" + path);
        }
    }

    /** 统计当前仍处于活跃状态的占用、待处理请求与待处理交接总数（供巡检算清理条数） */
    int countActiveEntries() {
        return claims.size() + (int) requests.stream().filter(entry -> entry.status().open()).count()
            + (int) handoffs.stream().filter(entry -> entry.status().open()).count();
    }

    /**
     * 在锁内写入当前不可变快照，保证状态变更与落盘原子一致
     */
    void persist() {
        store.save(new CoordinationSnapshot(null, List.of(), claims, requests, handoffs));
    }

    /**
     * 在释放互斥锁后批量发布工作区事件，避免订阅分发阻塞协调主锁
     */
    void flush(List<WorkspaceEventDraft> out) {
        for (WorkspaceEventDraft draft : out) {
            events.publish(draft);
        }
    }

    /** 构造“路径已占用”事件草稿 */
    WorkspaceEventDraft claimCreatedEvent(Session caller, CoordinationClaim claim) {
        return WorkspaceEventDraft
            .of(WorkspaceEventType.FILE_CLAIMED, caller.id(), claim.path(), "占用 " + claim.path())
            .withProject(caller.projectId())
            .withDetail("claimId", claim.id())
            .withDetail("kind", claim.kind().name())
            .withDetail("expiresAt", claim.expiresAt().toString());
    }

    /** 构造“路径已释放”事件草稿，附带释放或过期原因 */
    WorkspaceEventDraft releaseEvent(CoordinationClaim claim, String reason) {
        return WorkspaceEventDraft
            .of(WorkspaceEventType.FILE_RELEASED, claim.sessionId(), claim.path(), "释放 " + claim.path())
            .withProject(claim.projectId())
            .withDetail("claimId", claim.id())
            .withDetail("reason", reason);
    }

    /** 构造“发起协作请求”事件草稿 */
    WorkspaceEventDraft requestCreatedEvent(Session from, Session to, CoordinationRequest request) {
        return WorkspaceEventDraft
            .of(WorkspaceEventType.COORDINATION_REQUESTED, from.id(), from.workspace(), "协作请求 → " + to.id())
            .withProject(from.projectId())
            .withDetail("requestId", request.id())
            .withDetail("from", from.id())
            .withDetail("to", to.id())
            .withDetail("taskId", request.taskId());
    }

    /** 构造“协作请求状态变更”事件草稿，超时场景额外带上 reason 字段 */
    WorkspaceEventDraft requestUpdatedEvent(String actorSessionId, CoordinationRequest request, String summary,
        String reason) {
        WorkspaceEventDraft draft = WorkspaceEventDraft
            .of(WorkspaceEventType.COORDINATION_UPDATED, actorSessionId, null, summary)
            .withProject(request.projectId())
            .withDetail("requestId", request.id())
            .withDetail("status", request.status().name())
            .withDetail("from", request.fromSessionId())
            .withDetail("to", request.toSessionId());
        return reason == null ? draft : draft.withDetail("reason", reason);
    }

    /** 构造“任务交接创建或完结”事件草稿 */
    WorkspaceEventDraft handoffEvent(CoordinationHandoff handoff, String decision, Session actor) {
        String sessionId = actor == null ? handoff.toSessionId() : actor.id();
        WorkspaceEventType eventType = decision.equals("created")
            ? WorkspaceEventType.HANDOFF_CREATED
            : WorkspaceEventType.HANDOFF_RESOLVED;
        return WorkspaceEventDraft.of(eventType, sessionId, null, "交接 " + decision)
            .withProject(handoff.projectId())
            .withDetail("handoffId", handoff.id())
            .withDetail("status", handoff.status().name())
            .withDetail("from", handoff.fromSessionId())
            .withDetail("to", handoff.toSessionId());
    }

    /** 构造看门狗风险告警事件草稿，并反查首个涉事会话的项目标识用于隔离路由 */
    WorkspaceEventDraft alertEvent(CoordinationAlert alert) {
        String subjectSession = alert.sessionIds().isEmpty() ? null : alert.sessionIds().getFirst();
        String projectId = subjectSession == null ? null
            : sessions.find(subjectSession).map(Session::projectId).orElse(null);
        return WorkspaceEventDraft
            .of(WorkspaceEventType.COORDINATION_ALERT, subjectSession, null, alert.summary())
            .withProject(projectId)
            .withDetail("kind", alert.kind())
            .withDetail("sessions", String.join(",", alert.sessionIds()));
    }
}
