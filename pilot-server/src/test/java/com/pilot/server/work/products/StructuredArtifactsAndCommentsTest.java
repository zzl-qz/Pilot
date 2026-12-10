package com.pilot.server.work.products;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.plan.PlanItem;
import com.pilot.core.session.SessionService;
import com.pilot.core.session.repository.ConversationRepository;
import com.pilot.core.session.repository.PlanRepository;
import com.pilot.server.completion.CompletionBundleService;
import com.pilot.server.store.AutomationStore;
import com.pilot.server.store.PilotDataDir;
import com.pilot.server.store.SqliteStore;
import com.pilot.server.tool.WorkspaceToolFactory;
import com.pilot.server.validation.ValidationEvidence;
import com.pilot.server.validation.ValidationLedger;
import com.pilot.server.validation.ValidationSnapshot;
import com.pilot.server.validation.ValidationStatusService;
import com.pilot.server.validation.VerificationPolicyService;
import com.pilot.server.workspace.ChangeService;

import tools.jackson.databind.ObjectMapper;

class StructuredArtifactsAndCommentsTest {
    @TempDir
    Path root;

    private final ObjectMapper mapper = new ObjectMapper();
    private final SessionService sessions = new SessionService();
    private final ConversationRepository conversations = mock(ConversationRepository.class);
    private final WorkspaceToolFactory workspaces = mock(WorkspaceToolFactory.class);
    private WorkProductService products;
    private ArtifactCommentService comments;
    private String sessionId;
    private Path workspace;

    @BeforeEach
    void setup() throws Exception {
        workspace = Files.createDirectory(root.resolve("ws"));
        PilotDataDir dataDir = new PilotDataDir(root.resolve("data").toString());
        sessionId = sessions.createSession("结构化产物测试", workspace.toString()).id();
        when(workspaces.resolve(workspace.toString())).thenReturn(workspace);
        when(conversations.load(sessionId)).thenReturn(List.of());
        AutomationStore store = new AutomationStore(new SqliteStore(root.resolve("state.db")));
        ValidationLedger ledger = new ValidationLedger(dataDir, mapper);
        products = new WorkProductService(store, mapper, sessions, conversations, workspaces,
            new ValidationStatusService(ledger), dataDir);
        comments = new ArtifactCommentService(store, mapper, products);
    }

    @Test
    void publishesInlineImplementationPlanWithoutDirtyingWorkspaceAndSubmitsComments() throws Exception {
        PublishArtifactTool tool = new PublishArtifactTool(products, mapper, sessionId, "run_plan");
        String result = tool.execute(new PublishArtifactTool.Args(null, "权限边界重构实施计划", "拆分为核心校验与前端开关", null,
            WorkProductService.ARTIFACT_IMPLEMENTATION_PLAN, "# 实施计划\n\n## 第 1 步\n修改 PathValidator。"));
        assertTrue(result.contains("\"implementation_plan\""));
        assertEquals(0, Files.list(workspace).count(), "内联发布实施计划不应污染用户 Git 工作区");

        WorkProductService.Product plan = products.list(sessionId).getFirst();
        assertEquals(WorkProductService.ARTIFACT_IMPLEMENTATION_PLAN, plan.kind());
        assertEquals("implementation-plan.md", plan.filename());

        ArtifactCommentService.ArtifactComment c1 =
            comments.add(sessionId, plan.id(), "第 1 步", "修改 PathValidator", "请同时覆盖 Windows UNC 路径与符号链接逃逸场景");
        ArtifactCommentService.ArtifactComment c2 = comments.add(sessionId, plan.id(), "验证计划", "", "请补充跨平台单元测试");
        assertEquals(2, comments.list(sessionId, plan.id()).size());

        ArtifactCommentService.SubmitResult submitted = comments.submitOpenComments(sessionId, plan.id());
        assertEquals(2, submitted.count());
        assertTrue(submitted.prompt().contains("权限边界重构实施计划"));
        assertTrue(submitted.prompt().contains("Windows UNC"));
        assertTrue(comments.list(sessionId, plan.id()).stream()
            .allMatch(item -> ArtifactCommentService.STATUS_SUBMITTED.equals(item.status())));

        comments.delete(sessionId, plan.id(), c1.id());
        assertEquals(1, comments.list(sessionId, plan.id()).size());
        assertEquals(c2.id(), comments.list(sessionId, plan.id()).getFirst().id());
    }

    @Test
    void walkthroughServiceGeneratesStructuredWalkthroughWithChangesAndTests() {
        CompletionBundleService bundles = mock(CompletionBundleService.class);
        PlanRepository planRepo = mock(PlanRepository.class);
        when(planRepo.load(sessionId))
            .thenReturn(List.of(new PlanItem("补齐评论接口", "completed"), new PlanItem("联调多文件 Diff", "in_progress")));
        CompletionBundleService.CompletionBundle bundle =
            new CompletionBundleService.CompletionBundle(1, "2026-12-11T01:00:00Z", sessionId, "task_1", "实现结构化产物与评论闭环",
                List.of(), List.of(), List.of(), "COMPLETED", "auto", "done", "", workspace.toString(),
                new ValidationSnapshot(ValidationSnapshot.VERIFIED, "OK", "测试全绿", "abc", "ev_1", Instant.now()),
                VerificationPolicyService.PolicyReport.notConfigured(),
                List.of(new ValidationEvidence("ev_1", sessionId, "run_1", "abc", List.of("WorkProductService.java"),
                    List.of("mvn test"), ValidationEvidence.PASSED, "env", "run_command", Instant.now())),
                List.of(new ChangeService.RunFileChange("WorkProductService.java", "M", 40, 5, "", "")), 40, 5, false,
                "", List.of("在页面核对实施计划评论回传"));
        when(bundles.build(sessionId)).thenReturn(bundle);

        WalkthroughService walkthroughs = new WalkthroughService(bundles, planRepo, products);
        WorkProductService.Product created = walkthroughs.autoPublishIfChanged(sessionId, "run_1");
        assertEquals(WorkProductService.ARTIFACT_WALKTHROUGH, created.kind());
        String preview = products.preview(created).text();
        assertTrue(preview.contains("变更走查文档（Walkthrough）"));
        assertTrue(preview.contains("WorkProductService.java"));
        assertTrue(preview.contains("mvn test"));
        assertTrue(preview.contains("- [x] 补齐评论接口"));
        // 同一次 run 不重复补发
        assertEquals(null, walkthroughs.autoPublishIfChanged(sessionId, "run_1"));
        assertFalse(products.list(sessionId).isEmpty());
    }
}
