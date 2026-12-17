package com.pilot.core.flow;

import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * 基于用户目标文本的轻量意图判定，供工作流、收尾门与执行策略共享同一口径。
 *
 * <p>调用方应优先使用结构性信号（显式会话模式 {@code mode="plan"}、{@code readOnlySession} 标志、
 * 工作流已确认的只读/规划阶段、可用工具能力集等）；只有在写工具可用且尚未经结构性信号锁定时，
 * 才回退到这里区分「显式全局只读/只读规划」「纯调研或咨询」与「实现类动作」。
 */
public final class GoalIntent {
    /** 仅匹配明确禁止本轮修改任何仓库文件的全局范围声明，不匹配窄范围文件限制或业务名词「只读」。 */
    private static final List<String> EXPLICIT_READ_ONLY_HINTS = List.of("本轮只读", "本次只读", "本任务只读", "仅做只读", "只分析不修改",
        "先不动手", "暂不动手", "先别动手", "别动手", "不要直接动手", "先不要落地", "不要动手", "只规划", "只做规划", "只出方案", "只给方案", "不改代码", "不要改代码",
        "先不改代码", "先不改任何文件", "不改任何文件", "不要修改任何仓库文件", "不得修改任何仓库文件", "不要修改任何文件", "不得修改任何文件", "do not modify any files",
        "do not change any files", "do not edit any files", "don't modify any files", "don't edit any files",
        "do not make any changes", "don't make any changes", "without modifying any files", "without editing any files",
        "plan only", "no code changes", "this task is read-only", "read-only task");
    /** 排除同一分句内的催促或反问式否定（例如「别光说不动手」「为什么不动手」）。 */
    private static final Pattern NEGATED_NO_ACTION_CN =
        Pattern.compile("(?:别|不要|不能|为何|为什么|怎么|老是|一直|光说|只说)[^，。！？,.!?\\r\\n]{0,4}不动手");
    private static final List<String> ACTION_HINTS =
        List.of("修复", "修改", "实现", "添加", "增加", "新增", "重构", "改造", "优化", "改成", "改为", "开发", "落地");
    private static final List<String> ACTION_HINTS_EN =
        List.of("fix", "implement", "add ", "change", "refactor", "update", "build");
    private static final List<String> CODE_HINTS =
        List.of("代码", "函数", "方法", "接口", "模块", "文件", "仓库", "页面", "组件", "测试", "脚本", "配置", "依赖", "构建", "部署", "报错", "异常",
            "性能", "数据库", "sql", "前端", "后端", "服务", "日志", "样式", "工程", "分支", "提交", "路由", "bug");
    private static final List<String> CODE_HINTS_EN =
        List.of("code", "function", "method", "api", "module", "file", "repo", "page", "component", "test", "script",
            "config", "build", "deploy", "error", "database", "service", "log", "style", "bug");
    private static final List<String> CONSULT_HINTS = List.of("建议", "看看", "评估", "分析", "意见", "思路", "方案", "规划", "怎么做",
        "如何做", "你会怎么", "如何优化", "怎么优化", "对比", "解释", "为什么", "是否", "值不值", "有什么", "怎么看", "判断一下", "调研");
    private static final List<String> CONSULT_HINTS_EN =
        List.of("suggest", "advice", "opinion", "evaluate", "compare", "explain", "review");
    private static final List<String> RESEARCH_HINTS = List.of("分析", "梳理", "说明", "解释", "为什么", "怎么实现", "如何实现", "调用链",
        "流程", "审查", "评估", "调研", "研究", "看一下", "读一下", "哪些", "对比", "定位");
    private static final List<String> RESEARCH_HINTS_EN =
        List.of("explain", "analyze", "analyse", "research", "review", "how does", "why", "walk through");
    private static final List<String> SERVICE_OPS_HINTS =
        List.of("启动", "跑起来", "运行起来", "拉起", "重启", "停止服务", "停掉服务", "起服务", "起一下", "把服务", "把项目跑", "部署到本地");
    private static final List<String> SERVICE_OPS_HINTS_EN =
        List.of("start the ", "start server", "start service", "start app", "boot ", "run the app", "run the server",
            "run the project", "bring up", "spin up", "launch the ", "restart ");
    private static final List<String> DIAGNOSTIC_HINTS = List.of("报错", "异常", "失败", "为什么", "怎么", "排查", "慢");
    private static final List<String> DIAGNOSTIC_HINTS_EN =
        List.of("error", "exception", "fail", "why", "debug", "slow");

    private GoalIntent() {
    }

    public static boolean isExplicitReadOnly(String goal) {
        if (goal == null || goal.isBlank()) {
            return false;
        }
        String lower = goal.toLowerCase(Locale.ROOT);
        if (EXPLICIT_READ_ONLY_HINTS.stream().anyMatch(lower::contains)) {
            return true;
        }
        return goal.contains("不动手") && !NEGATED_NO_ACTION_CN.matcher(goal).find();
    }

    public static boolean looksLikeResearch(String goal) {
        if (goal == null || goal.isBlank()) {
            return false;
        }
        String lower = goal.toLowerCase(Locale.ROOT);
        return RESEARCH_HINTS.stream().anyMatch(goal::contains) || RESEARCH_HINTS_EN.stream().anyMatch(lower::contains);
    }

    public static boolean hasActionVerb(String goal) {
        if (goal == null || goal.isBlank()) {
            return false;
        }
        String lower = goal.toLowerCase(Locale.ROOT);
        return ACTION_HINTS.stream().anyMatch(goal::contains) || ACTION_HINTS_EN.stream().anyMatch(lower::contains);
    }

    public static boolean looksLikeAction(String goal) {
        if (!hasActionVerb(goal)) {
            return false;
        }
        String lower = goal.toLowerCase(Locale.ROOT);
        boolean codeTarget =
            CODE_HINTS.stream().anyMatch(lower::contains) || CODE_HINTS_EN.stream().anyMatch(lower::contains);
        if (codeTarget) {
            return true;
        }
        boolean consult =
            CONSULT_HINTS.stream().anyMatch(goal::contains) || CONSULT_HINTS_EN.stream().anyMatch(lower::contains);
        return !consult;
    }

    public static boolean isResearchOnly(String goal) {
        if (isExplicitReadOnly(goal)) {
            return true;
        }
        return looksLikeResearch(goal) && !hasActionVerb(goal);
    }

    /** 判断目标是否属于纯本地服务构建/启动/重启/停止等运维动作（不含修改源码或排查报错意图）。 */
    public static boolean isServiceOpsGoal(String goal) {
        if (goal == null || goal.isBlank() || isExplicitReadOnly(goal) || hasActionVerb(goal)) {
            return false;
        }
        String lower = goal.toLowerCase(Locale.ROOT);
        boolean mentionsOps = SERVICE_OPS_HINTS.stream().anyMatch(goal::contains)
            || SERVICE_OPS_HINTS_EN.stream().anyMatch(lower::contains);
        if (!mentionsOps) {
            return false;
        }
        boolean diagnostic = DIAGNOSTIC_HINTS.stream().anyMatch(goal::contains)
            || DIAGNOSTIC_HINTS_EN.stream().anyMatch(lower::contains);
        return !diagnostic;
    }
}
