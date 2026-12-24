package com.pilot.server.session;

import java.nio.file.Path;
import java.util.List;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import com.pilot.core.browser.BrowserBackend;
import com.pilot.core.browser.BrowserHandoffBroker;
import com.pilot.core.multi.swarm.SwarmBoardService;
import com.pilot.core.session.SessionService;
import com.pilot.core.session.model.Session;
import com.pilot.core.session.repository.ConversationRepository;
import com.pilot.core.session.repository.PlanRepository;
import com.pilot.core.session.repository.RunCheckpointRepository;
import com.pilot.core.session.repository.RunRepository;
import com.pilot.core.tool.command.CommandTaskManager;
import com.pilot.core.tool.command.ServiceHarness;
import com.pilot.kit.util.Checks;
import com.pilot.server.attachment.AttachmentReferences;
import com.pilot.server.attachment.AttachmentService;
import com.pilot.server.browser.BrowserDomainTrustStore;
import com.pilot.server.browser.BrowserEvidenceService;
import com.pilot.server.git.GitWorktrees;
import com.pilot.server.multi.BrowserSubagentTool;
import com.pilot.server.multi.SubagentService;
import com.pilot.server.permission.EffectivePermissionResolver;
import com.pilot.server.permission.SessionPermissionMemory;
import com.pilot.server.run.RunStarter;
import com.pilot.server.run.TaskControlService;
import com.pilot.server.store.DataMaintenance;
import com.pilot.server.store.PilotDataDir;
import com.pilot.server.store.StorageHealthService;
import com.pilot.server.store.ToolCallJournalFactory;
import com.pilot.server.validation.ValidationLedger;
import com.pilot.server.work.files.DocumentService;
import com.pilot.server.work.files.FileWorkbenchService;
import com.pilot.server.work.products.ArtifactCommentService;
import com.pilot.server.work.products.SkillDraftService;
import com.pilot.server.work.products.WorkProductService;
import com.pilot.server.workspace.RunSnapshotService;

/**
 * 会话级联删除服务：集中清掉事件、对话记忆、计划、运行记录、沙箱、文档工作台和内存队列。
 *
 * <p>会话记录最后删；中途失败时保留会话并返回可重试错误，调用方可用同一个 DELETE 请求继续完成剩余清理。
 */
@Component
public class SessionCleanupService {

    private final SessionService sessions; // 会话主记录与事件存储服务
    private final ConversationRepository conversations; // 模型对话记忆仓储
    private final PlanRepository plans; // 会话执行计划仓储
    private final RunRepository runs; // 运行记录仓储
    private final RunStarter runStarter; // 活跃运行与队列管理入口
    private final TaskControlService taskControls; // 任务契约状态服务
    private final CommandTaskManager commandTasks; // 后台命令任务管理器
    private final ObjectProvider<BrowserBackend> browser; // 浏览器后端延迟提供者
    private final ValidationLedger validations; // 校验记录账本
    private final ToolCallJournalFactory journals; // 工具调用幂等日志工厂
    private final RunCheckpointRepository checkpoints; // 运行检查点仓储
    private final WorkProductService products; // 成果产物服务
    private final SkillDraftService skillDrafts; // 技能草稿服务
    private final FileWorkbenchService fileWorkbench; // 文件工作台服务
    private final DocumentService documents; // 文档工作台服务
    private final AttachmentService attachments; // 附件落盘与删除服务
    private final AttachmentReferences attachmentReferences; // 附件引用扫描与并发保护锁
    private final DataMaintenance maintenance; // 数据维护活动互斥锁
    private final StorageHealthService storageHealth; // 存储健康降级与恢复登记服务

    private BrowserHandoffBroker browserHandoffs; // 可选浏览器人工接管代理
    private BrowserEvidenceService browserEvidence; // 可选浏览器取证记录服务
    private BrowserDomainTrustStore browserDomainTrust; // 可选浏览器域名信任表
    private GitWorktrees worktrees; // 可选 Git Worktree 管理器
    private SubagentService subagents; // 可选子代理管理服务
    private SwarmBoardService swarmBoard; // 可选多代理看板服务
    private ArtifactCommentService artifactComments; // 可选产物批注服务
    private EffectivePermissionResolver effectivePermissions; // 可选会话权限覆写解析器
    private SessionPermissionMemory sessionPermissionMemory; // 可选会话级权限记忆
    private RunSnapshotService snapshots; // 可选运行代码快照服务
    private ServiceHarness serviceHarness; // 可选本地服务守护管理器

    /** 删除一个会话还涉及后台任务、产物和本地文件，这里集中拿到它们各自的清理入口。 */
    public SessionCleanupService(SessionService sessions, ConversationRepository conversations, PlanRepository plans,
        RunRepository runs, RunStarter runStarter, TaskControlService taskControls, CommandTaskManager commandTasks,
        ObjectProvider<BrowserBackend> browser, ValidationLedger validations, ToolCallJournalFactory journals,
        RunCheckpointRepository checkpoints, WorkProductService products, SkillDraftService skillDrafts,
        FileWorkbenchService fileWorkbench, DocumentService documents, AttachmentService attachments,
        PilotDataDir dataDir, AttachmentReferences attachmentReferences, StorageHealthService storageHealth) {
        this.sessions = Checks.isNotNull(sessions, "sessions 不能为空");
        this.conversations = Checks.isNotNull(conversations, "conversations 不能为空");
        this.plans = Checks.isNotNull(plans, "plans 不能为空");
        this.runs = Checks.isNotNull(runs, "runs 不能为空");
        this.runStarter = Checks.isNotNull(runStarter, "runStarter 不能为空");
        this.taskControls = Checks.isNotNull(taskControls, "taskControls 不能为空");
        this.commandTasks = Checks.isNotNull(commandTasks, "commandTasks 不能为空");
        this.browser = Checks.isNotNull(browser, "browser 不能为空");
        this.validations = Checks.isNotNull(validations, "validations 不能为空");
        this.journals = Checks.isNotNull(journals, "journals 不能为空");
        this.checkpoints = Checks.isNotNull(checkpoints, "checkpoints 不能为空");
        this.products = Checks.isNotNull(products, "products 不能为空");
        this.skillDrafts = Checks.isNotNull(skillDrafts, "skillDrafts 不能为空");
        this.fileWorkbench = Checks.isNotNull(fileWorkbench, "fileWorkbench 不能为空");
        this.documents = Checks.isNotNull(documents, "documents 不能为空");
        this.attachments = Checks.isNotNull(attachments, "attachments 不能为空");
        // 清理时要和数据维护、附件引用检查配合，失败原因还要留给存储状态页。
        Checks.isNotNull(dataDir, "dataDir 不能为空");
        this.maintenance = Checks.isNotNull(dataDir.maintenance(), "maintenance 不能为空");
        this.attachmentReferences = Checks.isNotNull(attachmentReferences, "attachmentReferences 不能为空");
        this.storageHealth = Checks.isNotNull(storageHealth, "storageHealth 不能为空");
    }

    @Autowired(required = false)
    public void setServiceHarness(ServiceHarness serviceHarness) {
        this.serviceHarness = serviceHarness;
    }

    @Autowired(required = false)
    public void setSnapshots(RunSnapshotService snapshots) {
        this.snapshots = snapshots;
    }

    @Autowired(required = false)
    public void setPermissionServices(EffectivePermissionResolver effectivePermissions,
        SessionPermissionMemory sessionPermissionMemory) {
        this.effectivePermissions = effectivePermissions;
        this.sessionPermissionMemory = sessionPermissionMemory;
    }

    @Autowired(required = false)
    public void setArtifactComments(ArtifactCommentService artifactComments) {
        this.artifactComments = artifactComments;
    }

    @Autowired(required = false)
    public void setBrowserServices(BrowserHandoffBroker browserHandoffs, BrowserEvidenceService browserEvidence) {
        this.browserHandoffs = browserHandoffs;
        this.browserEvidence = browserEvidence;
    }

    @Autowired(required = false)
    public void setBrowserDomainTrust(BrowserDomainTrustStore browserDomainTrust) {
        this.browserDomainTrust = browserDomainTrust;
    }

    @Autowired(required = false)
    public void setWorktrees(GitWorktrees worktrees) {
        this.worktrees = worktrees;
    }

    @Autowired(required = false)
    public void setSubagents(SubagentService subagents) {
        this.subagents = subagents;
    }

    @Autowired(required = false)
    public void setSwarmBoard(SwarmBoardService swarmBoard) {
        this.swarmBoard = swarmBoard;
    }

    /** 级联删除指定会话及其全部关联数据，返回该会话是否存在并被成功删除。 */
    public boolean delete(String sessionId) {
        String area = "session-cleanup:" + sessionId;
        try (var activity = maintenance.activity()) {
            // 查附件是否还有人引用和实际删除要连在一起做，不能中途插进一次引用更新。
            synchronized (attachmentReferences) {
                boolean removed = deleteSession(sessionId);
                storageHealth.recovered(area);
                return removed;
            }
        } catch (CleanupException e) {
            throw e;
        } catch (RuntimeException e) {
            // 按会话记下清理失败，重试成功时只清掉这条告警。
            storageHealth.markDegraded(area, "会话 " + sessionId + " 清理未完成，可重试：" + e.getMessage());
            throw new CleanupException(sessionId, "会话清理未完成，可重试：" + e.getMessage(), e);
        }
    }

    /** 先让子会话和后台活动停下来，关联记录清理完成后再删主会话。 */
    private boolean deleteSession(String sessionId) {
        String workspace = sessions.find(sessionId).map(Session::workspace).orElse(null);

        // 1. 递归清理子代理、群组看板与挂在本会话下的子会话
        if (subagents != null) {
            subagents.deleteByParentSession(sessionId);
        }
        if (swarmBoard != null) {
            swarmBoard.clearSession(sessionId);
        }
        // 子会话不在主列表里，不能依赖浏览器本地标签代为清理
        for (Session child : sessions.list()) {
            if (sessionId.equals(child.parentSessionId())) {
                deleteSession(child.id());
            }
        }

        // 2. 停止后台命令、服务守护与浏览器会话树，并清除会话权限记忆
        if (serviceHarness != null) {
            serviceHarness.stopBySession(sessionId);
        }
        commandTasks.stopSession(sessionId);
        if (browserHandoffs != null) {
            browserHandoffs.cancelBySession(sessionId, "会话已关闭");
        }
        BrowserBackend backend = browser.getIfAvailable();
        if (backend != null) {
            backend.closeSessionTree(sessionId);
        }
        if (browserEvidence != null) {
            browserEvidence.deleteBySession(sessionId);
        }
        if (browserDomainTrust != null) {
            browserDomainTrust.clearSession(sessionId);
        }
        if (sessionPermissionMemory != null) {
            sessionPermissionMemory.forget(sessionId);
        }
        if (effectivePermissions != null) {
            effectivePermissions.clearSessionOverride(sessionId);
        }
        BrowserSubagentTool.clearSession(sessionId);
        runStarter.activeRun(sessionId).ifPresent(runStarter::cancel);

        // 3. 清理产物、工作台文档、对话记忆、运行记录、快照与内存状态
        products.deleteBySession(sessionId);
        skillDrafts.deleteBySession(sessionId);
        // 文件工作台的批注、快照索引与预览缓存归属会话，工作区真实文件保留给用户
        if (artifactComments != null) {
            artifactComments.deleteBySession(sessionId);
        }
        fileWorkbench.deleteBySession(sessionId);
        // 文档工作台的文档、版本、导出索引与 studio/<docId> 导出目录归属会话
        documents.deleteBySession(sessionId);
        List<String> sessionRunIds = runs.runIdsBySession(sessionId);
        conversations.delete(sessionId);
        plans.delete(sessionId);
        runs.deleteBySession(sessionId);
        if (snapshots != null) {
            snapshots.deleteRuns(sessionRunIds);
            snapshots.clearUndoPoint(sessionId);
        }
        // 队列、续跑计数与运行槽位均为内存态，必须同步释放
        runStarter.forget(sessionId);
        taskControls.delete(sessionId);
        validations.deleteBySession(sessionId);
        journals.deleteSession(sessionId);
        checkpoints.deleteBySession(sessionId);

        // 4. 会话主记录最后删：前置步骤失败时保留会话，确保可原样重试 DELETE
        boolean removed = sessions.delete(sessionId);
        cleanupSessionWorktree(workspace);
        purgeUnreferencedAttachments(sessionId);
        return removed;
    }

    /** 其他会话可能还引用这里的附件，确认没人用才删，查不清就先保留。 */
    private void purgeUnreferencedAttachments(String sessionId) {
        try {
            if (!attachmentReferences.retainedOwners().contains(AttachmentService.storageDirectory(sessionId))) {
                attachments.deleteBySession(sessionId);
            }
        } catch (RuntimeException e) {
            storageHealth.markDegraded("attachment-purge", "读取附件引用失败，已保留附件：" + e.getMessage());
        }
    }

    /** 删除绑定独立 worktree 的会话后，若已无其他会话引用同一 worktree，联动清理目录与临时分支。 */
    private void cleanupSessionWorktree(String workspace) {
        if (worktrees == null || workspace == null || workspace.isBlank()) {
            return;
        }
        Path target = Path.of(workspace);
        // 只回收登记过的工作树，普通用户目录不能跟着会话一起删。
        if (worktrees.findByPath(target).isEmpty()) {
            return;
        }
        // 同一路径可能有多种写法，统一后再判断有没有别的会话在用。
        Path normalized = target.toAbsolutePath().normalize();
        boolean sharedByAnother =
            sessions.list().stream().filter(other -> other.workspace() != null && !other.workspace().isBlank())
                .anyMatch(other -> Path.of(other.workspace()).toAbsolutePath().normalize().equals(normalized));
        if (sharedByAnother) {
            return;
        }
        try {
            worktrees.remove(target, true);
        } catch (RuntimeException e) {
            storageHealth.markDegraded("worktree-purge", "清理会话关联 worktree 失败，可稍后在工作区中手动清理：" + e.getMessage());
        }
    }

    /** 删除未完成但会话仍保留时的可重试异常，调用方可用同一个 DELETE 请求重试。 */
    public static class CleanupException extends IllegalStateException {

        private final String sessionId; // 清理未完成的会话标识

        public CleanupException(String sessionId, String message, Throwable cause) {
            super(message, cause);
            this.sessionId = sessionId;
        }

        public String sessionId() {
            return sessionId;
        }

        public boolean retryable() {
            return true;
        }
    }
}
