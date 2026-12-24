package com.pilot.server.coordination;

import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import com.pilot.core.coordination.CoordinationRefusedException;
import com.pilot.core.coordination.CoordinationScopeResolver;
import com.pilot.core.coordination.CoordinationSettings;
import com.pilot.core.coordination.CoordinationSnapshotStore;
import com.pilot.core.coordination.DelegationSnapshotStore;
import com.pilot.core.coordination.SessionCoordinationService;
import com.pilot.core.coordination.SessionDelegationService;
import com.pilot.core.coordination.SessionDelegationStatus;
import com.pilot.core.coordination.WorkspaceCoordinationEvent;
import com.pilot.core.coordination.WorkspaceEventDraft;
import com.pilot.core.coordination.WorkspaceEventPublisher;
import com.pilot.core.event.RunCompleted;
import com.pilot.core.project.InMemoryProjectRepository;
import com.pilot.core.session.SessionService;
import com.pilot.core.session.model.Session;
import com.pilot.core.session.repository.memory.InMemoryConversationRepository;
import com.pilot.core.session.repository.memory.InMemorySessionRepository;
import com.pilot.server.coordination.SessionDelegationOrchestrator.RuntimeDeps;
import com.pilot.server.git.GitWorktrees;
import com.pilot.server.run.RunStarter;
import com.pilot.server.store.PilotDataDir;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * {@link SessionDelegationController} 全 6 条 REST 端点 MockMvc 契约测试：
 * 逐字段核对 JSON 键名与前端 {@code pilot-web/frontend/src/types/coordination.ts} 100% 吻合，
 * 并校验 400/403/404/409 错误码映射。
 */
class SessionDelegationControllerTest {

    private static final Set<String> EXPECTED_DELEGATION_VIEW_KEYS = Set.of("id", "masterSessionId", "masterTitle",
        "workerSessionId", "workerTitle", "title", "objective", "acceptanceCriteria", "workspace", "worktreeIsolated",
        "worktreeMerged", "mergedAt", "status", "autoRetry", "retryCount", "maxRetries", "nudgeCount", "maxNudges",
        "resultSummary", "errorDetail", "lastActivityAt", "createdAt", "updatedAt", "completedAt");

    private static final Set<String> EXPECTED_WATCHDOG_STATUS_KEYS =
        Set.of("enabled", "intervalMs", "stallTimeoutSeconds", "lastPatrolAt", "totalPatrols", "activeDelegations",
            "stalledDelegations", "totalNudges", "totalAutoRetries", "totalMasterWakeups", "recentPatrols");

    private static final Set<String> EXPECTED_PATROL_RECORD_KEYS =
        Set.of("timestamp", "durationMs", "sweptClaimsAndRequests", "deadlocksDetected", "stalledSessionsDetected",
            "delegationsChecked", "nudgesSent", "autoRetriesTriggered", "masterWakeupsTriggered", "summary");

    private static final Set<String> EXPECTED_MERGE_RESULT_KEYS =
        Set.of("merged", "branch", "targetBranch", "summary", "conflictFiles", "delegation");

    @TempDir
    Path root;

    private final ObjectMapper mapper = new ObjectMapper();
    private MockMvc mvc;
    private Path repo;
    private SessionService sessions;
    private SessionDelegationService delegationService;
    private StubRunStarter runs;
    private Session master;
    private Session outsider;

    @BeforeEach
    void setUp() throws Exception {
        repo = Files.createDirectories(root.resolve("repo"));
        Path otherRepo = Files.createDirectories(root.resolve("other"));
        Path dataDir = Files.createDirectories(root.resolve("data"));
        Clock clock = Clock.fixed(Instant.parse("2026-12-16T09:00:00Z"), ZoneOffset.UTC);
        InMemorySessionRepository sessionRepo = new InMemorySessionRepository();
        sessions = new SessionService(clock, sessionRepo);
        InMemoryProjectRepository projects = new InMemoryProjectRepository();
        projects.create("p1", "主项目", List.of(repo.toString()), clock.instant());
        projects.create("p2", "外部项目", List.of(otherRepo.toString()), clock.instant());
        SessionPresenceRegistry presence = new SessionPresenceRegistry(60_000L);
        CoordinationScopeResolver scopes = new CoordinationScopeResolver(projects, false);
        List<WorkspaceEventDraft> drafts = new ArrayList<>();
        WorkspaceEventPublisher publisher = draft -> {
            drafts.add(draft);
            return new WorkspaceCoordinationEvent(drafts.size(), clock.instant(), draft.type(), draft.projectId(),
                draft.sessionId(), draft.directory(), draft.subject(), draft.details());
        };
        SessionCoordinationService coordination =
            new SessionCoordinationService(sessionRepo, scopes, publisher, new CoordinationSnapshotStore.InMemory(),
                new CoordinationSettings(presence, clock, Duration.ofMinutes(30), Duration.ofHours(12)));
        delegationService =
            new SessionDelegationService(sessionRepo, scopes, publisher, new DelegationSnapshotStore.InMemory(), clock);
        runs = new StubRunStarter();
        GitWorktrees worktrees = new GitWorktrees(new PilotDataDir(dataDir.toString()));
        SessionDelegationOrchestrator orchestrator = new SessionDelegationOrchestrator(delegationService, coordination,
            sessions, new RuntimeDeps(runs, new InMemoryConversationRepository(), null, worktrees, clock))
            .withEvents(publisher);
        CoordinationWatchdog watchdog =
            new CoordinationWatchdog(coordination, orchestrator, delegationService, publisher, 15_000L, 180L, clock);
        SessionDelegationController controller =
            new SessionDelegationController(orchestrator, watchdog, sessionRepo, presence);

        mvc = MockMvcBuilders.standaloneSetup(controller).build();
        master = sessions.createSession("主规划会话", repo.toString(), "p1", false, null);
        outsider = sessions.createSession("外部会话", otherRepo.toString(), "p2", false, null);
    }

    @Test
    void allSixEndpointsMatchFrontendJsonContractsExactly() throws Exception {
        // 1. POST /api/sessions/{sessionId}/delegations -> SessionDelegationView (22 字段)
        String dispatchBody = """
            {
              "title": "子任务 A",
              "objective": "完成后端接口与测试",
              "acceptanceCriteria": "MockMvc 全绿",
              "isolatedWorktree": false,
              "autoRetry": true
            }
            """;
        MvcResult dispatchRes = mvc
            .perform(post("/api/sessions/{id}/delegations", master.id()).contentType(MediaType.APPLICATION_JSON)
                .content(dispatchBody))
            .andExpect(status().isOk()).andExpect(jsonPath("$.masterSessionId").value(master.id()))
            .andExpect(jsonPath("$.masterTitle").value("主规划会话"))
            .andExpect(jsonPath("$.workerSessionId", notNullValue()))
            .andExpect(jsonPath("$.workerTitle").value("子任务 A")).andExpect(jsonPath("$.title").value("子任务 A"))
            .andExpect(jsonPath("$.objective").value("完成后端接口与测试"))
            .andExpect(jsonPath("$.acceptanceCriteria").value("MockMvc 全绿"))
            .andExpect(jsonPath("$.worktreeIsolated").value(false)).andExpect(jsonPath("$.status").value("RUNNING"))
            .andExpect(jsonPath("$.autoRetry").value(true)).andExpect(jsonPath("$.retryCount").value(0))
            .andExpect(jsonPath("$.maxRetries").value(2)).andExpect(jsonPath("$.nudgeCount").value(0))
            .andExpect(jsonPath("$.maxNudges").value(2)).andExpect(jsonPath("$.completedAt", nullValue())).andReturn();
        JsonNode delegationJson = mapper.readTree(dispatchRes.getResponse().getContentAsString());
        assertEquals(EXPECTED_DELEGATION_VIEW_KEYS, delegationJson.propertyNames(),
            "SessionDelegationView 字段必须 100% 对齐前端");
        String delegationId = delegationJson.get("id").asText();
        String workerId = delegationJson.get("workerSessionId").asText();

        // 2. GET /api/sessions/{sessionId}/delegations -> { masterDelegations, workerDelegations }
        mvc.perform(get("/api/sessions/{id}/delegations", master.id())).andExpect(status().isOk())
            .andExpect(jsonPath("$.masterDelegations", hasSize(1)))
            .andExpect(jsonPath("$.masterDelegations[0].id").value(delegationId))
            .andExpect(jsonPath("$.workerDelegations", hasSize(0)));
        mvc.perform(get("/api/sessions/{id}/delegations", workerId)).andExpect(status().isOk())
            .andExpect(jsonPath("$.masterDelegations", hasSize(0)))
            .andExpect(jsonPath("$.workerDelegations", hasSize(1)));

        // 3. POST /api/sessions/{sessionId}/delegations/{delegationId}/steer -> { delivered, delegation }
        MvcResult steerRes = mvc
            .perform(post("/api/sessions/{sid}/delegations/{did}/steer", master.id(), delegationId)
                .contentType(MediaType.APPLICATION_JSON).content("{\"message\":\"补充边界用例\"}"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.delivered").value(true))
            .andExpect(jsonPath("$.delegation.id").value(delegationId)).andReturn();
        JsonNode steerJson = mapper.readTree(steerRes.getResponse().getContentAsString());
        assertEquals(Set.of("delivered", "delegation"), steerJson.propertyNames());
        assertEquals(EXPECTED_DELEGATION_VIEW_KEYS, steerJson.get("delegation").propertyNames());

        // 4. POST /api/coordination/watchdog/patrol -> DelegationPatrolRecord (10 字段)
        MvcResult patrolRes =
            mvc.perform(post("/api/coordination/watchdog/patrol").contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.delegationsChecked").value(1))
                .andExpect(jsonPath("$.summary", notNullValue())).andReturn();
        JsonNode patrolJson = mapper.readTree(patrolRes.getResponse().getContentAsString());
        assertEquals(EXPECTED_PATROL_RECORD_KEYS, patrolJson.propertyNames(), "DelegationPatrolRecord 字段必须 100% 对齐前端");
        assertTrue(patrolJson.get("timestamp").isString(), "timestamp 必须序列化为 ISO-8601 字符串");

        // 5. GET /api/coordination/watchdog/status -> WatchdogStatusPayload (11 字段)
        MvcResult statusRes = mvc.perform(get("/api/coordination/watchdog/status")).andExpect(status().isOk())
            .andExpect(jsonPath("$.enabled").value(true)).andExpect(jsonPath("$.intervalMs").value(15000))
            .andExpect(jsonPath("$.stallTimeoutSeconds").value(180)).andExpect(jsonPath("$.totalPatrols").value(1))
            .andExpect(jsonPath("$.activeDelegations").value(1)).andExpect(jsonPath("$.recentPatrols", hasSize(1)))
            .andReturn();
        JsonNode statusJson = mapper.readTree(statusRes.getResponse().getContentAsString());
        assertEquals(EXPECTED_WATCHDOG_STATUS_KEYS, statusJson.propertyNames(), "WatchdogStatusPayload 字段必须 100% 对齐前端");
        assertEquals(EXPECTED_PATROL_RECORD_KEYS, statusJson.get("recentPatrols").get(0).propertyNames());

        // 6. POST /api/sessions/{sessionId}/delegations/{delegationId}/cancel -> SessionDelegationView
        MvcResult cancelRes = mvc
            .perform(post("/api/sessions/{sid}/delegations/{did}/cancel", master.id(), delegationId)
                .contentType(MediaType.APPLICATION_JSON).content("{\"reason\":\"提前终止\"}"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("CANCELLED"))
            .andExpect(jsonPath("$.errorDetail").value("提前终止")).andExpect(jsonPath("$.completedAt", notNullValue()))
            .andReturn();
        assertEquals(EXPECTED_DELEGATION_VIEW_KEYS,
            mapper.readTree(cancelRes.getResponse().getContentAsString()).propertyNames());
    }

    @Test
    void mapsRefusalAndValidationErrorsToProperHttpStatuses() throws Exception {
        // 404: 未知会话
        mvc.perform(get("/api/sessions/ses_missing/delegations")).andExpect(status().isNotFound())
            .andExpect(jsonPath("$.code").value(CoordinationRefusedException.NOT_FOUND));

        // 400: 缺少必填 objective
        mvc.perform(post("/api/sessions/{id}/delegations", master.id()).contentType(MediaType.APPLICATION_JSON)
            .content("{\"title\":\"空目标\",\"objective\":\"\"}")).andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.code").value("BAD_REQUEST"));

        // 403: 跨项目越权派发
        String crossScope = "{\"workerSessionId\":\"" + outsider.id() + "\",\"title\":\"越权\",\"objective\":\"跨项目\"}";
        mvc.perform(post("/api/sessions/{id}/delegations", master.id()).contentType(MediaType.APPLICATION_JSON)
            .content(crossScope)).andExpect(status().isForbidden())
            .andExpect(jsonPath("$.code").value(CoordinationRefusedException.OUT_OF_SCOPE));

        // 403 非主会话取消 & 409 重复取消已结束委派
        MvcResult created =
            mvc.perform(post("/api/sessions/{id}/delegations", master.id()).contentType(MediaType.APPLICATION_JSON)
                .content("{\"title\":\"状态码测试\",\"objective\":\"测试取消\"}")).andExpect(status().isOk()).andReturn();
        String delegationId = mapper.readTree(created.getResponse().getContentAsString()).get("id").asText();

        mvc.perform(post("/api/sessions/{sid}/delegations/{did}/cancel", outsider.id(), delegationId))
            .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value(CoordinationRefusedException.DENIED));

        mvc.perform(post("/api/sessions/{sid}/delegations/{did}/cancel", master.id(), delegationId))
            .andExpect(status().isOk());

        mvc.perform(post("/api/sessions/{sid}/delegations/{did}/cancel", master.id(), delegationId))
            .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value(CoordinationRefusedException.CLOSED));
    }

    @Test
    void mergeEndpointMatchesFrontendContractAndEnforcesGuards() throws Exception {
        git(repo, "init", "-b", "main");
        git(repo, "config", "core.autocrlf", "false");
        git(repo, "config", "user.name", "Test");
        git(repo, "config", "user.email", "test@local");
        Files.writeString(repo.resolve("README.md"), "base\n", StandardCharsets.UTF_8);
        git(repo, "add", ".");
        git(repo, "commit", "-m", "init");

        // 非隔离委派拒绝合并（400）
        MvcResult plainRes = mvc
            .perform(post("/api/sessions/{id}/delegations", master.id()).contentType(MediaType.APPLICATION_JSON)
                .content("{\"title\":\"非隔离\",\"objective\":\"无 worktree\",\"isolatedWorktree\":false}"))
            .andExpect(status().isOk()).andReturn();
        String plainId = mapper.readTree(plainRes.getResponse().getContentAsString()).get("id").asText();
        mvc.perform(post("/api/sessions/{sid}/delegations/{did}/merge", master.id(), plainId))
            .andExpect(status().isBadRequest());

        // 创建隔离 worktree 委派
        MvcResult isoRes = mvc
            .perform(post("/api/sessions/{id}/delegations", master.id()).contentType(MediaType.APPLICATION_JSON)
                .content("{\"title\":\"隔离特性\",\"objective\":\"独立分支开发\",\"isolatedWorktree\":true}"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.worktreeIsolated").value(true)).andReturn();
        JsonNode isoJson = mapper.readTree(isoRes.getResponse().getContentAsString());
        String isoId = isoJson.get("id").asText();
        String workerId = isoJson.get("workerSessionId").asText();
        Path worktreeDir = Path.of(isoJson.get("workspace").asText());

        // 未完成时拒绝合并（409）
        mvc.perform(post("/api/sessions/{sid}/delegations/{did}/merge", master.id(), isoId))
            .andExpect(status().isConflict());

        // 非主会话越权合并拒绝（403）
        mvc.perform(post("/api/sessions/{sid}/delegations/{did}/merge", outsider.id(), isoId))
            .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value(CoordinationRefusedException.DENIED));

        // 子会话在 worktree 提交改动并标记 COMPLETED
        Files.writeString(worktreeDir.resolve("feature.txt"), "hello from worker\n", StandardCharsets.UTF_8);
        git(worktreeDir, "add", ".");
        git(worktreeDir, "commit", "-m", "feat: add feature");
        runs.finish(workerId);
        sessions.publish(workerId, "run_done", new RunCompleted("完成功能", List.of("feature.txt"), List.of()));
        delegationService.syncWorkerState(isoId, SessionDelegationStatus.COMPLETED, "COMPLETED",
            Instant.parse("2026-12-16T09:05:00Z"), "完成功能", "");

        MvcResult mergeRes = mvc.perform(post("/api/sessions/{sid}/delegations/{did}/merge", master.id(), isoId))
            .andExpect(status().isOk()).andExpect(jsonPath("$.merged").value(true))
            .andExpect(jsonPath("$.targetBranch").value("main")).andExpect(jsonPath("$.conflictFiles", hasSize(0)))
            .andExpect(jsonPath("$.delegation.id").value(isoId))
            .andExpect(jsonPath("$.delegation.worktreeMerged").value(true))
            .andExpect(jsonPath("$.delegation.mergedAt", notNullValue())).andReturn();
        JsonNode mergeJson = mapper.readTree(mergeRes.getResponse().getContentAsString());
        assertEquals(EXPECTED_MERGE_RESULT_KEYS, mergeJson.propertyNames(), "MergeResult 字段必须与前端 6 字段 100% 一致");
        assertEquals(EXPECTED_DELEGATION_VIEW_KEYS, mergeJson.get("delegation").propertyNames());
        assertEquals("hello from worker\n", Files.readString(repo.resolve("feature.txt"), StandardCharsets.UTF_8));
        // 重复触发合并必须返回 409 CONFLICT
        mvc.perform(post("/api/sessions/{sid}/delegations/{did}/merge", master.id(), isoId))
            .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("CONFLICT"));
    }

    private static void git(Path dir, String... args) throws Exception {
        List<String> cmd = new ArrayList<>();
        cmd.add("git");
        cmd.addAll(List.of(args));
        Process p = new ProcessBuilder(cmd).directory(dir.toFile()).redirectErrorStream(true).start();
        String output = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(0, p.waitFor(), "git failed: " + String.join(" ", cmd) + "\n" + output);
    }

    private static final class StubRunStarter implements RunStarter {
        private final ConcurrentMap<String, String> active = new ConcurrentHashMap<>();

        void finish(String sessionId) {
            active.remove(sessionId);
        }

        @Override
        public Optional<String> activeRun(String sessionId) {
            return Optional.ofNullable(active.get(sessionId));
        }

        @Override
        public Optional<String> claimRun(String sessionId, String mode, boolean collaborative) {
            String runId = "run_" + UUID.randomUUID().toString().substring(0, 8);
            return active.putIfAbsent(sessionId, runId) == null ? Optional.of(runId) : Optional.empty();
        }

        @Override
        public void start(String sessionId, String runId, String input) {
        }

        @Override
        public boolean steer(String sessionId, String text) {
            return active.containsKey(sessionId);
        }

        @Override
        public boolean cancel(String runId) {
            return active.values().removeIf(runId::equals);
        }
    }
}
