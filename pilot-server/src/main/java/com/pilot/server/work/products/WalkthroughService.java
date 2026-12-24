package com.pilot.server.work.products;

import java.util.List;

import org.springframework.stereotype.Service;

import com.pilot.core.plan.PlanItem;
import com.pilot.core.session.repository.PlanRepository;
import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;
import com.pilot.server.completion.CompletionBundleService;
import com.pilot.server.validation.ValidationEvidence;
import com.pilot.server.workspace.ChangeService;

/**
 * 走查文档（Walkthrough）自动生成与发布服务：
 * 基于服务端真实完成包（文件改动、增删行数、校验命令与验证结论）和任务清单生成，支持按需触发及有改动轮次自动补发。
 */
@Service
public class WalkthroughService {

    private static final int MAX_TITLE_GOAL_CHARS = 48; // 标题中任务目标的截断长度
    private static final String WALKTHROUGH_FILENAME = "walkthrough.md"; // 默认内联走查文档文件名

    private final CompletionBundleService bundles; // 会话完成包汇总服务
    private final PlanRepository plans; // 会话任务清单仓储
    private final WorkProductService products; // 成果发布服务

    public WalkthroughService(CompletionBundleService bundles, PlanRepository plans, WorkProductService products) {
        this.bundles = Checks.isNotNull(bundles, "CompletionBundleService 不能为空");
        this.plans = Checks.isNotNull(plans, "PlanRepository 不能为空");
        this.products = Checks.isNotNull(products, "WorkProductService 不能为空");
    }

    /** 生成并发布当前会话的最新走查文档。 */
    public WorkProductService.Product generate(String sessionId, String runId) {
        return publishFromBundle(sessionId, runId, bundles.build(sessionId));
    }

    /** 若本轮产生了代码改动且模型尚未主动发布走查文档，则自动补发一份结构化 Walkthrough。 */
    public WorkProductService.Product autoPublishIfChanged(String sessionId, String runId) {
        boolean alreadyPublished = products.list(sessionId).stream()
            .anyMatch(item -> WorkProductService.ARTIFACT_WALKTHROUGH.equals(item.kind())
                && (runId == null || runId.isBlank() || runId.equals(item.runId())));
        if (alreadyPublished) {
            return null;
        }
        CompletionBundleService.CompletionBundle bundle = bundles.build(sessionId);
        if (bundle.changes().isEmpty()) {
            return null;
        }
        return publishFromBundle(sessionId, runId, bundle);
    }

    /** 把对话里的计划和本轮实际改动放到同一份走查文档，直接作为 Markdown 成果发布。 */
    private WorkProductService.Product publishFromBundle(String sessionId, String runId,
        CompletionBundleService.CompletionBundle bundle) {
        List<PlanItem> taskList = plans.load(sessionId);
        String markdown = renderMarkdown(bundle, taskList);
        String title = buildTitle(bundle);
        String summary = buildSummary(bundle, taskList);
        return products.publishInline(sessionId, Copies.text(runId), WALKTHROUGH_FILENAME, title, summary,
            WorkProductService.ARTIFACT_WALKTHROUGH, markdown);
    }

    static String renderMarkdown(CompletionBundleService.CompletionBundle bundle, List<PlanItem> taskList) {
        StringBuilder md = new StringBuilder();
        appendSummary(md, bundle);
        appendTaskList(md, taskList);
        appendChanges(md, bundle);
        appendVerification(md, bundle);
        return md.toString().strip() + "\n";
    }

    private static void appendSummary(StringBuilder md, CompletionBundleService.CompletionBundle bundle) {
        md.append("# 变更走查文档（Walkthrough）\n\n");
        md.append("## 变更摘要\n\n");
        md.append("- **任务目标**：").append(bundle.goal().isBlank() ? "本轮代码变更与验证" : bundle.goal()).append('\n');
        md.append("- **验证结论**：`").append(bundle.verification().status()).append('`');
        if (!bundle.verification().reason().isBlank()) {
            md.append(" — ").append(bundle.verification().reason());
        }
        md.append('\n');
        md.append("- **改动统计**：").append(bundle.changes().size()).append(" 个文件（+").append(bundle.added()).append(" / -")
            .append(bundle.removed()).append("）\n\n");
    }

    /** 有计划才展示清单，沿用用户看到的任务顺序。 */
    private static void appendTaskList(StringBuilder md, List<PlanItem> taskList) {
        if (taskList == null || taskList.isEmpty()) {
            return;
        }
        md.append("## 任务清单完成情况\n\n");
        for (PlanItem item : taskList) {
            boolean completed = "completed".equalsIgnoreCase(item.status());
            md.append("- [").append(completed ? "x" : " ").append("] ").append(item.step());
            // 进行中和未开始在清单里都没打勾，补上状态才能分清。
            if (!completed) {
                md.append("（").append(item.status()).append("）");
            }
            md.append('\n');
        }
        md.append('\n');
    }

    /** 没有改文件也明确写出来，免得读者以为漏了清单。 */
    private static void appendChanges(StringBuilder md, CompletionBundleService.CompletionBundle bundle) {
        md.append("## 改动文件清单\n\n");
        if (bundle.changes().isEmpty()) {
            md.append("（本轮无工作区代码文件改动）\n\n");
            return;
        }
        md.append("| 状态 | 文件路径 | 增删行 |\n| --- | --- | --- |\n");
        for (ChangeService.RunFileChange change : bundle.changes()) {
            md.append("| `").append(change.status()).append("` | `").append(change.path()).append("` | +")
                .append(change.added()).append(" / -").append(change.removed()).append(" |\n");
        }
        md.append('\n');
    }

    /** 先列出有记录的检查，再单列待补跑的检查和人工复核建议。 */
    private static void appendVerification(StringBuilder md, CompletionBundleService.CompletionBundle bundle) {
        md.append("## 如何测试与验证记录\n\n");
        if (bundle.evidence().isEmpty()) {
            md.append("- 尚未记录自动化测试命令，请根据改动模块执行对应单元测试与构建检查。\n");
        } else {
            for (ValidationEvidence ev : bundle.evidence()) {
                md.append("- 证据 `").append(ev.id()).append("`（").append(ev.status()).append("）：");
                md.append(ev.checks().isEmpty() ? "未关联命令" : String.join("；", ev.checks())).append('\n');
            }
        }
        // 有验证记录也可能漏掉项目要求的命令。
        appendMissingPolicyChecks(md, bundle);
        if (bundle.nextSteps().isEmpty()) return;
        md.append("\n### 人工复核建议\n\n");
        for (String step : bundle.nextSteps()) {
            md.append("- ").append(step).append('\n');
        }
    }

    private static void appendMissingPolicyChecks(StringBuilder md, CompletionBundleService.CompletionBundle bundle) {
        if (bundle.policy() == null || bundle.policy().missing().isEmpty()) return;
        md.append("\n### 待补跑策略检查\n\n");
        for (String missing : bundle.policy().missing()) {
            md.append("- `").append(missing).append("`\n");
        }
    }

    /** 从任务目标截一行作标题，全文留在正文里。 */
    private static String buildTitle(CompletionBundleService.CompletionBundle bundle) {
        String goal = bundle.goal();
        if (goal.isBlank()) {
            return "变更走查文档（Walkthrough）";
        }
        String compact = goal.replace('\n', ' ').strip();
        if (compact.length() > MAX_TITLE_GOAL_CHARS) {
            compact = compact.substring(0, MAX_TITLE_GOAL_CHARS) + "…";
        }
        return "走查文档：" + compact;
    }

    /** 摘要里列出改动和验证状态，有计划时再带上完成进度。 */
    private static String buildSummary(CompletionBundleService.CompletionBundle bundle, List<PlanItem> taskList) {
        int done = taskList == null ? 0
            : (int)taskList.stream().filter(item -> "completed".equalsIgnoreCase(item.status())).count();
        int total = taskList == null ? 0 : taskList.size();
        String planPart = total > 0 ? "任务 " + done + "/" + total + " · " : "";
        return planPart + bundle.changes().size() + " 个文件（+" + bundle.added() + "/-" + bundle.removed() + "）· 验证状态："
            + bundle.verification().status();
    }
}
