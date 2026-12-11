package com.pilot.server.work.products;

import java.util.List;

import org.springframework.stereotype.Service;

import com.pilot.core.plan.PlanItem;
import com.pilot.core.session.repository.PlanRepository;
import com.pilot.server.completion.CompletionBundleService;
import com.pilot.server.validation.ValidationEvidence;
import com.pilot.server.workspace.ChangeService;

import lombok.RequiredArgsConstructor;

/**
 * 自动生成并发布结构化走查文档（Walkthrough）。
 *
 * <p>基于服务端真实的完成包（改动文件清单、增删行数、真实执行过的校验命令与验证结论）和任务清单生成，
 * 不含原始工具日志噪音，既可按需点击生成，也会在有代码改动的运行结束后自动补发。
 */
@Service
@RequiredArgsConstructor
public class WalkthroughService {
    private final CompletionBundleService bundles;
    private final PlanRepository plans;
    private final WorkProductService products;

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

    private WorkProductService.Product publishFromBundle(String sessionId, String runId,
        CompletionBundleService.CompletionBundle bundle) {
        List<PlanItem> taskList = plans.load(sessionId);
        String markdown = renderMarkdown(bundle, taskList);
        String title = buildTitle(bundle);
        String summary = buildSummary(bundle, taskList);
        return products.publishInline(sessionId, runId == null ? "" : runId, "walkthrough.md", title, summary,
            WorkProductService.ARTIFACT_WALKTHROUGH, markdown);
    }

    static String renderMarkdown(CompletionBundleService.CompletionBundle bundle, List<PlanItem> taskList) {
        StringBuilder md = new StringBuilder();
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

        if (taskList != null && !taskList.isEmpty()) {
            md.append("## 任务清单完成情况\n\n");
            for (PlanItem item : taskList) {
                String mark = "completed".equalsIgnoreCase(item.status()) ? "x" : " ";
                md.append("- [").append(mark).append("] ").append(item.step());
                if (!"completed".equalsIgnoreCase(item.status())) {
                    md.append("（").append(item.status()).append("）");
                }
                md.append('\n');
            }
            md.append('\n');
        }

        md.append("## 改动文件清单\n\n");
        if (bundle.changes().isEmpty()) {
            md.append("（本轮无工作区代码文件改动）\n\n");
        } else {
            md.append("| 状态 | 文件路径 | 增删行 |\n| --- | --- | --- |\n");
            for (ChangeService.RunFileChange change : bundle.changes()) {
                md.append("| `").append(change.status()).append("` | `").append(change.path()).append("` | +")
                    .append(change.added()).append(" / -").append(change.removed()).append(" |\n");
            }
            md.append('\n');
        }

        md.append("## 如何测试与验证记录\n\n");
        if (bundle.evidence().isEmpty()) {
            md.append("- 尚未记录自动化测试命令，请根据改动模块执行对应单元测试与构建检查。\n");
        } else {
            for (ValidationEvidence ev : bundle.evidence()) {
                md.append("- 证据 `").append(ev.id()).append("`（").append(ev.status()).append("）：");
                md.append(ev.checks().isEmpty() ? "未关联命令" : String.join("；", ev.checks())).append('\n');
            }
        }
        if (bundle.policy() != null && !bundle.policy().missing().isEmpty()) {
            md.append("\n### 待补跑策略检查\n\n");
            for (String missing : bundle.policy().missing()) {
                md.append("- `").append(missing).append("`\n");
            }
        }
        if (!bundle.nextSteps().isEmpty()) {
            md.append("\n### 人工复核建议\n\n");
            for (String step : bundle.nextSteps()) {
                md.append("- ").append(step).append('\n');
            }
        }
        return md.toString().strip() + "\n";
    }

    private static String buildTitle(CompletionBundleService.CompletionBundle bundle) {
        String goal = bundle.goal();
        if (goal.isBlank()) {
            return "变更走查文档（Walkthrough）";
        }
        String compact = goal.replace('\n', ' ').strip();
        if (compact.length() > 48) {
            compact = compact.substring(0, 48) + "…";
        }
        return "走查文档：" + compact;
    }

    private static String buildSummary(CompletionBundleService.CompletionBundle bundle, List<PlanItem> taskList) {
        int done = taskList == null ? 0
            : (int)taskList.stream().filter(item -> "completed".equalsIgnoreCase(item.status())).count();
        int total = taskList == null ? 0 : taskList.size();
        String planPart = total > 0 ? "任务 " + done + "/" + total + " · " : "";
        return planPart + bundle.changes().size() + " 个文件（+" + bundle.added() + "/-" + bundle.removed() + "）· 验证状态："
            + bundle.verification().status();
    }
}
