package com.pilot.server.agent;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;

import com.pilot.core.message.ToolCall;
import com.pilot.core.message.ToolNames;
import com.pilot.core.quality.VerificationCheck;
import com.pilot.core.tool.ToolSchemas;
import com.pilot.core.tool.ToolSupport;
import com.pilot.core.tool.search.WebFetchTool;
import com.pilot.core.util.Texts;
import com.pilot.core.util.WireEnum;
import com.pilot.server.run.EvidenceStatus;
import com.pilot.server.run.ReviewDecision;
import com.pilot.server.run.TaskControlService;

/**
 * {@link GoalExecutionPolicy} 的无状态规则与格式工具：包含目标条件拆解、Git 撤销命令分类、
 * 核验决策结构检查、Schema 构造与通用文本提取。
 */
final class GoalExecutionSupport {

    private static final long DEFAULT_REVIEW_RETRY_BACKOFF_MS = 400L; // 核验器瞬态失败基础退避毫秒数
    private static final Pattern CRITERIA_SPLIT =
        Pattern.compile("(?m)^\\h*(?:[-*•]|\\d{1,3}[.、)])\\h+(?:\\[[ xX]]\\h*)?");
    private static final Pattern CRITERIA_HEADING = Pattern.compile("^(?:要求|验收条件|任务清单)[：:]?$");
    private static final Pattern CRITERIA_OPTIONAL =
        Pattern.compile("(?is)^(?:最好|如果方便|可选|加分项|optional\\b|nice to have\\b).*");
    private static final Pattern WHITESPACE = Pattern.compile("\\s+");

    private GoalExecutionSupport() {
    }

    /** 把用户列出的目标逐条拆成可核对的条件，并保留明确写出的验收要求。 */
    static List<TaskControlService.Criterion> explicitGoalCriteria(String explicitGoalText,
        TaskControlService.TaskContract current) {
        String target = !explicitGoalText.isBlank() ? explicitGoalText
            : current != null && !current.originalGoal().isBlank() ? current.originalGoal().strip() : "完成本轮显式目标";
        List<TaskControlService.Criterion> result = new ArrayList<>();
        // 只拆用户自己列出的清单；代码块、普通段落与句内并列项保持原样
        String[] items = target.contains("```") ? new String[] {target} : CRITERIA_SPLIT.split(target);
        for (String item : items) {
            String outcome = item.strip();
            if (outcome.isEmpty() || CRITERIA_HEADING.matcher(outcome).matches()) {
                continue;
            }
            boolean optional = items.length > 1 && CRITERIA_OPTIONAL.matcher(outcome).matches();
            result.add(new TaskControlService.Criterion(outcome, "用与该目标直接相关的工具输出、当前版本验证或实查证据核验", !optional));
        }
        // 如果拆完只剩可选项，至少还要按原目标核对一次。
        if (result.isEmpty() || result.stream().noneMatch(TaskControlService.Criterion::requiredValue)) {
            result = new ArrayList<>(List.of(new TaskControlService.Criterion(target, "核对项目实际状态", true)));
        }
        appendAcceptanceCriteria(current, target, result);
        return List.copyOf(result);
    }

    /** 用户在验收栏单独填的条件也必须满足，和目标重复的只记一次。 */
    private static void appendAcceptanceCriteria(TaskControlService.TaskContract current, String target,
        List<TaskControlService.Criterion> result) {
        if (current == null) return;
        for (TaskControlService.Acceptance item : current.acceptance()) {
            String text = item.text().strip();
            if (text.isBlank() || text.equals(target)) continue;
            if (result.stream().anyMatch(c -> c.outcome().equals(text))) continue;
            result.add(new TaskControlService.Criterion(text, "用用户验收条件要求的实际结果核验", true));
        }
    }

    /** 一条输入可能串了好几个 Git 操作，按其中撤销范围最大的那个算。 */
    static GoalExecutionPolicy.GitRevertKind classifyGitRevert(String command) {
        if (command == null || command.isBlank()) {
            return GoalExecutionPolicy.GitRevertKind.NONE;
        }
        GoalExecutionPolicy.GitRevertKind best = GoalExecutionPolicy.GitRevertKind.NONE;
        for (String segment : splitShellSegments(command)) {
            GoalExecutionPolicy.GitRevertKind kind = classifyGitSegment(segment);
            // 整批撤销已是最大范围，局部撤销则还得继续往后看。
            if (kind == GoalExecutionPolicy.GitRevertKind.BULK) {
                return GoalExecutionPolicy.GitRevertKind.BULK;
            }
            if (kind == GoalExecutionPolicy.GitRevertKind.PARTIAL) {
                best = GoalExecutionPolicy.GitRevertKind.PARTIAL;
            }
        }
        return best;
    }

    /** 提交的调研来源必须实际读过，请求地址和跳转后的最终地址都认。 */
    static boolean matchesFetchedSource(TaskControlService.Evidence evidence, String source) {
        if (!ToolNames.WEB_FETCH.equals(evidence.tool()) || !EvidenceStatus.SUCCESS.is(evidence.status())) {
            return false;
        }
        String normalizedSource = stripTrailingSlash(source);
        if (normalizedSource.equals(stripTrailingSlash(evidence.target()))) {
            return true;
        }
        String redirected = WebFetchTool.parseFetchedSourceUrl(evidence.result());
        return !redirected.isEmpty() && normalizedSource.equals(stripTrailingSlash(redirected));
    }

    /** 只比较任务要求本身，执行进度或验收勾选变化不算用户改口。 */
    static boolean sameRequirements(TaskControlService.TaskContract before, TaskControlService.TaskContract after) {
        return before != null && after != null && before.taskId().equals(after.taskId())
            && before.originalGoal().equals(after.originalGoal()) && before.constraints().equals(after.constraints())
            && before.corrections().equals(after.corrections())
            && before.acceptance().stream().map(TaskControlService.Acceptance::text).toList()
                .equals(after.acceptance().stream().map(TaskControlService.Acceptance::text).toList());
    }

    static boolean isCodePath(String path) {
        return path != null && !path.isBlank() && VerificationCheck.touchesVerifiableCode(List.of(path));
    }

    static boolean isReviewerCitationMistake(String coverageIssue) {
        return coverageIssue.contains("证据 id 不存在") || coverageIssue.contains("计划声明或非验证命令")
            || coverageIssue.contains("缺少必需条件") || coverageIssue.contains("条件索引") || coverageIssue.contains("重复提交")
            || coverageIssue.contains("未满足或没有证据引用") || coverageIssue.contains("证据对应旧文件版本")
            || coverageIssue.contains("工具未成功执行");
    }

    /** 结束时要能给出覆盖情况，继续时还要说出下一步具体做什么。 */
    static boolean validDecisionShape(Map<String, Object> args) {
        String decision = string(args, "decision");
        if (WireEnum.parse(ReviewDecision.class, decision).isEmpty() || !(args.get("coverage") instanceof List<?>)) {
            return false;
        }
        if (ReviewDecision.COMPLETE.is(decision)) {
            return true;
        }
        if (string(args, "gap").isBlank() || string(args, "expected_observation").isBlank()) {
            return false;
        }
        return !ReviewDecision.CONTINUE.is(decision) || !string(args, "next_action").isBlank();
    }

    /** 重试前逐次延长等待，中途收到停止信号就不再请求核验。 */
    static boolean sleepReviewBackoff(int retryAttempt) {
        long base = Long.getLong("pilot.review.retry-backoff-ms", DEFAULT_REVIEW_RETRY_BACKOFF_MS);
        long delayMs = Math.max(0L, base) * retryAttempt;
        if (delayMs <= 0L) {
            return true;
        }
        try {
            Thread.sleep(delayMs);
            return true;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /** 约定核验回复中每条条件都要标出编号、是否满足和引用的证据。 */
    static Map<String, Object> reviewSchema() {
        return object(
            Map.of("decision", Map.of("type", "string", "enum", ReviewDecision.names()), "gap", str(), "next_action",
                str(), "expected_observation", str(), "coverage",
                array(object(Map.of("criterion", Map.of("type", "integer"), "satisfied", Map.of("type", "boolean"),
                    "evidence", array(str())), "criterion", "satisfied", "evidence"))),
            "decision", "gap", "next_action", "expected_observation", "coverage");
    }

    static Map<String, Object> object(Map<String, Object> properties, String... required) {
        return ToolSchemas.object(properties, List.of(required));
    }

    static Map<String, Object> str() {
        return Map.of("type", "string");
    }

    static Map<String, Object> array(Object items) {
        return Map.of("type", "array", "items", items);
    }

    static String string(Map<String, Object> value, String key) {
        return Objects.toString(value == null ? null : value.get(key), "").strip();
    }

    static List<String> strings(Object value) {
        return value instanceof List<?> list ? list.stream().filter(Objects::nonNull).map(Object::toString).toList()
            : List.of();
    }

    static String detail(String gap, String expected) {
        return (gap.isBlank() ? "当前无法继续" : gap) + (expected.isBlank() ? "" : "；恢复条件：" + expected);
    }

    static String clip(String value, int max) {
        String text = value == null ? "" : value;
        return text.length() <= max ? text : text.substring(0, max) + "\n[展示已截断，可按目标定向补查]";
    }

    static String operationKey(ToolCall call) {
        return call.name() + ToolSupport.argumentSignature(call.args() == null ? Map.of() : call.args(), "");
    }

    static String normalizeReviewKey(String text) {
        return WHITESPACE.matcher(Objects.toString(text, "").strip()).replaceAll(" ");
    }

    private static String stripTrailingSlash(String value) {
        if (value == null) {
            return "";
        }
        String text = value.strip();
        while (text.endsWith("/") && text.length() > "https://a".length()) {
            text = text.substring(0, text.length() - 1);
        }
        return text;
    }

    /** 按命令分隔符拆开输入，避免把引号里的说明文字误判成另一个操作。 */
    private static List<String> splitShellSegments(String command) {
        List<String> segments = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        char quote = 0;
        for (int i = 0; i < command.length(); i++) {
            char ch = command.charAt(i);
            if (quote != 0 && ch == quote) {
                current.append(ch);
                quote = 0;
                continue;
            }
            // 引号还没闭合，里面的管道符和分号都只是参数内容。
            if (quote != 0) {
                current.append(ch);
                continue;
            }
            if (ch == '\'' || ch == '"') {
                quote = ch;
                current.append(ch);
                continue;
            }
            // 连续分隔符也可能只隔开两条命令，空段不用留下。
            if (ch == ';' || ch == '\n' || ch == '\r' || ch == '|' || ch == '&') {
                flushSegment(segments, current);
                continue;
            }
            current.append(ch);
        }
        flushSegment(segments, current);
        return segments;
    }

    private static void flushSegment(List<String> segments, StringBuilder current) {
        if (current.isEmpty()) return;
        segments.add(current.toString());
        current.setLength(0);
    }

    /** 找到真正的 Git 子命令，再按各自的参数判断会不会撤销工作区改动。 */
    private static GoalExecutionPolicy.GitRevertKind classifyGitSegment(String segment) {
        List<String> tokens = Texts.splitQuotedWords(segment);
        // 命令前面可能先临时设置了一组环境变量。
        int idx = skipEnvPrefix(tokens);
        if (idx >= tokens.size() || !isGitExecutable(tokens.get(idx))) {
            return GoalExecutionPolicy.GitRevertKind.NONE;
        }
        // 跳过 -C 等选项连同它们的值，后面才是具体操作。
        idx = skipGitGlobalOptions(tokens, idx + 1);
        if (idx >= tokens.size()) {
            return GoalExecutionPolicy.GitRevertKind.NONE;
        }
        String sub = tokens.get(idx).toLowerCase(Locale.ROOT);
        List<String> args = tokens.subList(idx + 1, tokens.size());
        return switch (sub) {
            case "checkout" -> classifyGitCheckout(args);
            case "restore" -> classifyGitRestore(args);
            case "reset" -> args.contains("--hard") ? GoalExecutionPolicy.GitRevertKind.BULK
                : GoalExecutionPolicy.GitRevertKind.NONE;
            case "stash" -> isGitStashSave(args) ? GoalExecutionPolicy.GitRevertKind.BULK
                : GoalExecutionPolicy.GitRevertKind.NONE;
            case "clean" -> isGitCleanForce(args) ? GoalExecutionPolicy.GitRevertKind.BULK
                : GoalExecutionPolicy.GitRevertKind.NONE;
            default -> GoalExecutionPolicy.GitRevertKind.NONE;
        };
    }

    private static int skipEnvPrefix(List<String> tokens) {
        int idx = 0;
        while (idx < tokens.size() && (tokens.get(idx).contains("=") || "env".equals(tokens.get(idx)))) {
            idx++;
        }
        return idx;
    }

    /** -C 后面跟目录，-c 后面跟配置值，不能把它们误认成子命令。 */
    private static int skipGitGlobalOptions(List<String> tokens, int start) {
        int idx = start;
        while (idx < tokens.size()) {
            String tok = tokens.get(idx);
            if ("-C".equals(tok) || "-c".equals(tok) || "--git-dir".equals(tok) || "--work-tree".equals(tok)) {
                idx += 2;
            } else if (tok.startsWith("-")) {
                idx++;
            } else {
                break;
            }
        }
        return idx;
    }

    /** 同样是 checkout，切分支和把文件恢复到旧版本要分开判断。 */
    private static GoalExecutionPolicy.GitRevertKind classifyGitCheckout(List<String> args) {
        if (args.isEmpty()) {
            return GoalExecutionPolicy.GitRevertKind.NONE;
        }
        // 强制切换可能丢掉整批改动，先单独处理。
        if (args.contains("-f") || args.contains("--force")) {
            return GoalExecutionPolicy.GitRevertKind.BULK;
        }
        boolean hasHead = false;
        for (int i = 0; i < args.size(); i++) {
            String arg = args.get(i);
            // 双横线后面写的是路径，看它指向整个目录还是个别文件。
            if ("--".equals(arg)) {
                return hasWholeTreeAfter(args, i + 1) ? GoalExecutionPolicy.GitRevertKind.BULK
                    : GoalExecutionPolicy.GitRevertKind.PARTIAL;
            }
            if ("HEAD".equalsIgnoreCase(arg)) hasHead = true;
            else if (isWholeTreePathspec(arg)) return GoalExecutionPolicy.GitRevertKind.BULK;
        }
        return hasHead ? GoalExecutionPolicy.GitRevertKind.PARTIAL : GoalExecutionPolicy.GitRevertKind.NONE;
    }

    private static boolean hasWholeTreeAfter(List<String> args, int start) {
        for (int j = start; j < args.size(); j++) {
            if (isWholeTreePathspec(args.get(j))) return true;
        }
        return false;
    }

    /** 指定单个文件的恢复和整个目录一起恢复分开计。 */
    private static GoalExecutionPolicy.GitRevertKind classifyGitRestore(List<String> args) {
        if (args.isEmpty()) {
            return GoalExecutionPolicy.GitRevertKind.NONE;
        }
        for (String arg : args) {
            if (!arg.startsWith("-") && isWholeTreePathspec(arg)) {
                return GoalExecutionPolicy.GitRevertKind.BULK;
            }
        }
        return GoalExecutionPolicy.GitRevertKind.PARTIAL;
    }

    /** stash 不带参数默认保存改动，列出或取回旧记录不算撤销。 */
    private static boolean isGitStashSave(List<String> args) {
        if (args.isEmpty()) {
            return true;
        }
        String first = args.getFirst().toLowerCase(Locale.ROOT);
        return "push".equals(first) || "save".equals(first) || first.startsWith("-");
    }

    /** 遇到 git clean 先区分实际删除和预演。 */
    private static boolean isGitCleanForce(List<String> args) {
        boolean force = false;
        boolean dryRun = false;
        for (String arg : args) {
            if ("--force".equals(arg)) {
                force = true;
            } else if ("--dry-run".equals(arg)) {
                dryRun = true;
            } else if (arg.startsWith("-") && !arg.startsWith("--")) {
                // 短选项可以连写，强制和预演标志可能在同一个参数里。
                force |= arg.indexOf('f') >= 0;
                dryRun |= arg.indexOf('n') >= 0;
            }
        }
        // 即使带了强制标志，只要是预演就不会真的删除文件。
        return force && !dryRun;
    }

    private static boolean isWholeTreePathspec(String arg) {
        return ".".equals(arg) || "./".equals(arg) || ":/".equals(arg) || "*".equals(arg);
    }

    /** 命令可能写成可执行文件的完整路径，Windows 上还可能带 .exe。 */
    private static boolean isGitExecutable(String token) {
        String normalized = token.replace('\\', '/');
        int slash = normalized.lastIndexOf('/');
        String base = (slash >= 0 ? normalized.substring(slash + 1) : normalized).toLowerCase(Locale.ROOT);
        return "git".equals(base) || "git.exe".equals(base);
    }
}
