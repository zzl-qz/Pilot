package com.pilot.server.completion;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.springframework.stereotype.Service;

import com.pilot.core.message.Message;
import com.pilot.core.project.Project;
import com.pilot.core.project.ProjectRepository;
import com.pilot.core.prompt.PromptLibrary;
import com.pilot.core.session.SessionService;
import com.pilot.core.session.model.Session;
import com.pilot.core.session.repository.ConversationRepository;
import com.pilot.core.util.Texts;
import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;
import com.pilot.server.run.TaskControlService;
import com.pilot.server.run.TaskControlStatus;
import com.pilot.server.workspace.ChangeService;

/**
 * 任务胶囊服务：打包任务契约、验证证据、文件改动与下一步供跨模型/跨机器交接。
 * 导入仅恢复任务契约与交接说明，不自动应用来源 diff，避免绕过人工审阅落盘。
 */
@Service
public class TaskCapsuleService {

    private static final int CAPSULE_VERSION = 1; // 当前支持的胶囊协议版本号
    private static final int MAX_TITLE_GOAL_CHARS = 60; // 交接会话标题中保留的目标最大字符数

    private final CompletionBundleService completion; // 完成包构建服务
    private final SessionService sessions; // 会话创建服务
    private final TaskControlService tasks; // 任务契约恢复服务
    private final ProjectRepository projects; // 项目仓储（校验导入目标项目）
    private final ConversationRepository conversations; // 对话仓储（写入首条交接说明）

    public TaskCapsuleService(CompletionBundleService completion, SessionService sessions, TaskControlService tasks,
        ProjectRepository projects, ConversationRepository conversations) {
        this.completion = Checks.isNotNull(completion, "CompletionBundleService 不能为空");
        this.sessions = Checks.isNotNull(sessions, "SessionService 不能为空");
        this.tasks = Checks.isNotNull(tasks, "TaskControlService 不能为空");
        this.projects = Checks.isNotNull(projects, "ProjectRepository 不能为空");
        this.conversations = Checks.isNotNull(conversations, "ConversationRepository 不能为空");
    }

    public record Capsule(int version, String exportedAt, String sourceSessionId,
        CompletionBundleService.CompletionBundle completion) {
        public Capsule {
            version = version <= 0 ? 1 : version;
            exportedAt = Copies.text(exportedAt);
            sourceSessionId = Copies.text(sourceSessionId);
        }
    }

    public record ImportResult(String sessionId, String title, String workspace, String taskId, String status,
        String note, List<String> warnings) {
        public ImportResult {
            note = Copies.text(note);
            warnings = Copies.list(warnings);
        }
    }

    /** 导出指定会话的任务交接胶囊。 */
    public Capsule export(String sessionId) {
        return new Capsule(CAPSULE_VERSION, Instant.now().toString(), sessionId, completion.build(sessionId));
    }

    /** 将任务胶囊导入目标项目，恢复契约与交接上下文但不应用来源差异。 */
    public ImportResult importCapsule(Capsule capsule, String projectId, String workspaceOverride) {
        Checks.isTrue(capsule != null && capsule.completion() != null, "胶囊缺少 completion 内容");
        Checks.isTrue(capsule.version() == CAPSULE_VERSION, "不支持的胶囊版本：" + capsule.version());
        CompletionBundleService.CompletionBundle bundle = capsule.completion();
        Checks.isNotBlank(bundle.goal(), "胶囊缺少原始目标");

        // 来源目录只用来提示差异，新会话要在用户选中的目标项目里创建。
        Project project =
            projects.find(projectId).orElseThrow(() -> new IllegalArgumentException("项目不存在：" + projectId));
        String workspace = resolveWorkspace(project, workspaceOverride);
        String title = "交接：" + Texts.oneLine(bundle.goal(), MAX_TITLE_GOAL_CHARS);

        // 创建交接会话、恢复任务契约并写入只读交接上下文
        Session session = sessions.createSession(title, workspace, project.id(), false);
        TaskControlService.TaskContract task =
            tasks.start(session.id(), bundle.goal(), bundle.constraints(), bundle.acceptance());
        // 就算来源已完成，换了工作区也先等用户核对，不自动继续执行。
        tasks.status(session.id(), TaskControlStatus.WAITING);
        conversations.save(session.id(), List.of(Message.user(handoffText(capsule))));

        // 汇总风险提示，显式提醒未应用差异、工作区变更与未完成状态
        List<String> warnings = new ArrayList<>();
        if (!bundle.changes().isEmpty()) {
            warnings.add("交接包含 " + bundle.changes().size() + " 个文件差异，未自动应用；请在新工作区审阅后再决定是否落盘。");
        }
        if (bundle.workspace() != null && !bundle.workspace().isBlank() && !samePath(bundle.workspace(), workspace)) {
            warnings.add("来源工作区是 " + bundle.workspace() + "，目标工作区是 " + workspace + "。");
        }
        if (!TaskControlStatus.COMPLETED.is(bundle.status())) {
            warnings.add("来源任务状态是 " + bundle.status() + "，导入后先保持 WAITING。");
        }
        return new ImportResult(session.id(), title, workspace, task == null ? "" : task.taskId(),
            TaskControlStatus.WAITING.name(), "已恢复任务契约与交接说明；差异未自动应用。", warnings);
    }

    /** 生成给模型阅读的交接说明；控制在可读完的长度，完整差异以胶囊 JSON 为准。 */
    public String handoffText(Capsule capsule) {
        Checks.isTrue(capsule != null && capsule.completion() != null, "胶囊缺少 completion 内容");
        CompletionBundleService.CompletionBundle bundle = capsule.completion();
        StringBuilder sections = new StringBuilder();
        if (!bundle.constraints().isEmpty()) {
            sections.append("约束：\n");
            bundle.constraints().forEach(item -> sections.append("- ").append(item).append('\n'));
        }
        appendAcceptance(sections, bundle);
        // 把做过的检查和结果一起交给接手的人，便于决定哪些需要再跑。
        if (!bundle.evidence().isEmpty()) {
            sections.append("已有证据：\n");
            bundle.evidence().forEach(item -> sections.append("- ").append(item.id()).append(" / ")
                .append(item.status()).append(" / ").append(String.join("；", item.checks())).append('\n'));
        }
        appendChanges(sections, bundle.changes());
        if (!bundle.nextSteps().isEmpty()) {
            sections.append("下一步：\n");
            bundle.nextSteps().forEach(item -> sections.append("- ").append(item).append('\n'));
        }
        // 这段文字会进入提问历史，用模板标明它只是上次任务留下的背景。
        Map<String, String> vars = Map.of("goal", Copies.text(bundle.goal()), "sourceSessionId",
            Copies.text(capsule.sourceSessionId()), "status", Copies.text(bundle.status()), "sections",
            sections.toString().stripTrailing());
        return PromptLibrary.standard().render("context/task-capsule-handoff", vars).strip() + "\n";
    }

    private static void appendAcceptance(StringBuilder text, CompletionBundleService.CompletionBundle bundle) {
        if (bundle.acceptance().isEmpty()) return;
        text.append("验收：\n");
        bundle.acceptance()
            .forEach(item -> text.append("- [").append(Boolean.TRUE.equals(item.checked()) ? "x" : " ").append("] ")
                .append(item.text())
                .append(item.evidence() == null || item.evidence().isBlank() ? "" : " — " + item.evidence())
                .append('\n'));
    }

    /** 这里只列来源改过的文件，避免读者以为补丁已写进目标目录。 */
    private static void appendChanges(StringBuilder text, List<ChangeService.RunFileChange> changes) {
        if (changes.isEmpty()) return;
        text.append("来源改动（未自动应用）：\n");
        for (ChangeService.RunFileChange change : changes) {
            text.append("- ").append(change.status()).append(' ').append(change.path()).append(" (+")
                .append(change.added()).append("/-").append(change.removed()).append(")\n");
        }
    }

    /** 用户没指定目录时用目标项目的主目录，两者都没有就明确报错。 */
    private static String resolveWorkspace(Project project, String workspaceOverride) {
        String workspace = workspaceOverride;
        if (workspace == null || workspace.isBlank()) {
            workspace = project.primaryFolder();
        }
        String resolved = Checks.isNotBlank(workspace, "目标项目没有绑定工作区，请显式传 workspace");
        Path path = Path.of(resolved).toAbsolutePath().normalize();
        Checks.isTrue(Files.isDirectory(path), "目标工作区不是目录：" + path);
        return path.toString();
    }

    /** 路径写法可能来自另一台机器，当前系统解析不了时保留工作区不同的提醒。 */
    private static boolean samePath(String left, String right) {
        try {
            return Path.of(left).toAbsolutePath().normalize().equals(Path.of(right).toAbsolutePath().normalize());
        } catch (RuntimeException e) {
            return false;
        }
    }
}
