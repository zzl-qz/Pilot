package com.pilot.core.flow;

import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * 基于用户目标文本的轻量意图判定，供工作流、收尾门与执行策略共享同一口径；
 * 调用方应优先使用会话模式与只读标志等结构性信号，仅在未锁定时回退到此工具
 */
public final class GoalIntent {

    // 仅匹配明确禁止本轮修改任何仓库文件的全局声明，不匹配窄范围限制或业务名词「只读」
    private static final List<String> EXPLICIT_READ_ONLY_HINTS = List.of(
            "本轮只读", "本次只读", "本任务只读", "仅做只读", "只分析不修改", "只看不改", "只读分析", "只读模式",
            "先别修", "先不修", "先不动手", "暂不动手", "先别动手", "别动手", "不要直接动手", "先不要落地",
            "不要动手", "只规划", "只做规划", "只出方案", "只给方案", "不改代码", "不要改代码", "先不改代码",
            "先不改任何文件", "不改任何文件", "不要修改任何仓库文件", "不得修改任何仓库文件", "不要修改任何文件",
            "不得修改任何文件", "do not modify any files", "do not change any files", "do not edit any files",
            "don't modify any files", "don't edit any files", "do not modify the code", "don't modify the code",
            "do not edit the code", "don't edit the code", "do not make any changes", "don't make any changes",
            "without modifying any files", "without editing any files", "plan only", "no code changes",
            "this task is read-only", "read-only task", "read-only mode", "fix nothing");

    // 排除同一分句内的催促或反问式否定（例如「别光说不动手」「为什么不动手」）
    private static final Pattern NEGATED_NO_ACTION_CN = Pattern.compile(
            "(?:别|不要|不能|为何|为什么|怎么|老是|一直|光说|只说)[^，。！？,.!?\\r\\n]{0,4}不动手");
    // 排除疑问句中被否定或询问原理的动作词与复合名词（例如「为什么这里没有修复」「怎么实现」「解决方案」）
    private static final Pattern NON_IMPERATIVE_ACTION_CN = Pattern.compile(
            "(?:没(?:有)?|未)(?:修复|修改|实现|添加|增加|重构|更新|解决|处理|删除|移除)|(?:怎么|如何|为何|为什么)实现|解决(?:方案|思路|办法|方式)");
    private static final Pattern PURE_INTERROGATIVE_EN = Pattern.compile(
            "(?i)^\\s*(?:why|how)\\s+(?:does|do|did|is|are|would|can)\\b[^?!\\r\\n]{0,200}\\?\\s*$");
    private static final Pattern IMPERATIVE_FOLLOWUP_EN = Pattern.compile(
            "(?i)(?:\\b(?:please|and\\s+(?:then\\s+)?(?:fix|patch|update|resolve|implement|change|refactor|remove|delete|hide|mask|revoke|clean\\s+up|make\\s+sure))\\b)");

    private static final List<String> ACTION_HINTS = List.of(
            "修复", "修好", "修一下", "修掉", "修完", "修改", "改完整", "改一下", "改好", "改完", "改掉", "改对",
            "改成", "改为", "实现", "添加", "增加", "新增", "重构", "改造", "优化", "开发", "落地", "补上", "补齐",
            "补全", "补测", "补写", "处理掉", "处理一下", "顺手处理", "顺便处理", "顺手修", "顺便修", "搞定", "弄好",
            "解决", "收回", "回收", "删除", "删掉", "移除", "去掉", "清理", "调整", "替换", "更新", "加上", "加个",
            "加一下", "编写", "写个", "写一个", "写一下", "做脱敏", "进行脱敏", "脱敏处理");
    private static final Pattern ACTION_MASK_CN = Pattern.compile("把[^，。！？,.!?\\r\\n]{0,20}脱敏");
    private static final Pattern ACTION_HINTS_EN = Pattern.compile(
            "(?i)\\b(?:fix|implement|add|change|refactor|update|build|patch|resolve|remove|delete|hide|mask|revoke|correct|replace|edit|rewrite|clean\\s+up|make\\s+sure)\\b");

    private static final List<String> CODE_HINTS = List.of(
            "代码", "函数", "方法", "接口", "模块", "文件", "仓库", "页面", "组件", "测试", "脚本", "配置",
            "依赖", "构建", "部署", "报错", "异常", "性能", "数据库", "sql", "前端", "后端", "服务", "日志",
            "样式", "工程", "分支", "提交", "路由", "bug", "500", "编译", "漏洞", "单测", "权限");
    private static final List<String> CODE_HINTS_EN = List.of(
            "code", "function", "method", "api", "module", "file", "repo", "page", "component", "test", "script",
            "config", "build", "deploy", "error", "database", "service", "log", "style", "bug", "npe", "endpoint");

    private static final List<String> CONSULT_HINTS = List.of(
            "建议", "看看", "评估", "分析", "意见", "思路", "方案", "规划", "怎么做", "如何做", "你会怎么",
            "如何优化", "怎么优化", "对比", "解释", "为什么", "是否", "值不值", "有什么", "怎么看", "判断一下", "调研");
    private static final List<String> CONSULT_HINTS_EN = List.of(
            "suggest", "advice", "opinion", "evaluate", "compare", "explain", "review");

    private static final List<String> RESEARCH_HINTS = List.of(
            "分析", "梳理", "说明", "解释", "为什么", "怎么实现", "如何实现", "调用链", "流程", "审查", "评估",
            "调研", "研究", "看一下", "读一下", "哪些", "对比", "定位");
    private static final List<String> RESEARCH_HINTS_EN = List.of(
            "explain", "analyze", "analyse", "research", "review", "how does", "why", "walk through");

    private static final List<String> SYMPTOM_HINTS = List.of(
            "不对", "有问题", "报错", "报500", "报 500", "异常", "失败", "不生效", "没生效", "失效", "崩溃",
            "卡死", "泄漏", "泄露", "漏洞", "明文", "露出来", "编译不过", "跑不通", "不工作", "bug");
    private static final Pattern SYMPTOM_HINTS_EN = Pattern.compile(
            "(?i)\\b(?:bug|broken|fails?|failing|failure|crash(?:es|ing)?|exception|npe|not\\s+working|doesn't\\s+work|wrong|incorrect|leak(?:s|ing)?|500)\\b");

    private static final List<String> SERVICE_OPS_HINTS = List.of(
            "启动", "跑起来", "运行起来", "拉起", "重启", "停止服务", "停掉服务", "起服务", "起一下", "把服务",
            "把项目跑", "部署到本地");
    private static final List<String> SERVICE_OPS_HINTS_EN = List.of(
            "start the ", "start server", "start service", "start app", "boot ", "run the app", "run the server",
            "run the project", "bring up", "spin up", "launch the ", "restart ");

    private static final List<String> DIAGNOSTIC_HINTS = List.of("报错", "异常", "失败", "为什么", "怎么", "排查", "慢");
    private static final List<String> DIAGNOSTIC_HINTS_EN = List.of("error", "exception", "fail", "why", "debug", "slow");

    private GoalIntent() {
    }

    /**
     * 判断用户原话有没有明说“这轮只看不改”，防止后续流程误开写权限
     */
    public static boolean isExplicitReadOnly(String goal) {
        if (goal == null || goal.isBlank()) {
            return false;
        }
        String lower = goal.toLowerCase(Locale.ROOT);
        if (EXPLICIT_READ_ONLY_HINTS.stream().anyMatch(lower::contains)) {
            return true;
        }
        // “不动手”要排除反问催促（如“为什么不动手”“别光说不动手”），免得把催着改代码的句子误判成只读
        return goal.contains("不动手") && !NEGATED_NO_ACTION_CN.matcher(goal).find();
    }

    /**
     * 判断句子里有没有明显的调研/分析类措辞
     */
    public static boolean looksLikeResearch(String goal) {
        if (goal == null || goal.isBlank()) {
            return false;
        }
        String lower = goal.toLowerCase(Locale.ROOT);
        return RESEARCH_HINTS.stream().anyMatch(goal::contains)
                || RESEARCH_HINTS_EN.stream().anyMatch(lower::contains);
    }

    /**
     * 识别缺陷或异常现象反馈（例如「脱敏好像不对，导出和接待单都有问题」），避免被误判为只读调研
     */
    public static boolean looksLikeSymptomReport(String goal) {
        if (goal == null || goal.isBlank()) {
            return false;
        }
        String lower = goal.toLowerCase(Locale.ROOT);
        return SYMPTOM_HINTS.stream().anyMatch(lower::contains) || SYMPTOM_HINTS_EN.matcher(goal).find();
    }

    /**
     * 判断原话里是否带有明确的修改/实现动作词，同时过滤掉问原理或否定句里的伪动作词
     */
    public static boolean hasActionVerb(String goal) {
        if (goal == null || goal.isBlank()) {
            return false;
        }
        // 先抹掉“为什么没有修复”“怎么实现”“解决方案”这类非祈使短语，防止误命中动作词
        String strippedCn = NON_IMPERATIVE_ACTION_CN.matcher(goal).replaceAll(" ");
        if (ACTION_HINTS.stream().anyMatch(strippedCn::contains) || ACTION_MASK_CN.matcher(strippedCn).find()) {
            return true;
        }
        // 纯英文 why/how 问句且后面没跟祈使动作的，不算要动手改代码
        if (PURE_INTERROGATIVE_EN.matcher(goal).matches() && !IMPERATIVE_FOLLOWUP_EN.matcher(goal).find()) {
            return false;
        }
        return ACTION_HINTS_EN.matcher(goal).find();
    }

    /**
     * 判断是不是要真正动手改代码：既要有动作词，又不能被显式只读或纯咨询语气拦下
     */
    public static boolean looksLikeAction(String goal) {
        if (isExplicitReadOnly(goal) || !hasActionVerb(goal)) {
            return false;
        }
        String lower = goal.toLowerCase(Locale.ROOT);
        // 只要明确点到了代码/接口/报错等工程对象，直接算动手任务
        boolean codeTarget = CODE_HINTS.stream().anyMatch(lower::contains)
                || CODE_HINTS_EN.stream().anyMatch(lower::contains);
        if (codeTarget) {
            return true;
        }
        // 没点具体代码对象时，如果语气偏向“给个建议/评估一下”，就先当咨询不当动手
        boolean consult = CONSULT_HINTS.stream().anyMatch(goal::contains)
                || CONSULT_HINTS_EN.stream().anyMatch(lower::contains);
        return !consult;
    }

    /**
     * 综合判断本轮是否属于纯只读调研：明说只读直接认，带改动动作或报故障现象的不能算纯调研
     */
    public static boolean isResearchOnly(String goal) {
        if (isExplicitReadOnly(goal)) {
            return true;
        }
        if (hasActionVerb(goal) || looksLikeSymptomReport(goal)) {
            return false;
        }
        return looksLikeResearch(goal);
    }

    /**
     * 判断目标是否属于纯本地服务构建/启动/重启/停止等运维动作（不含修改源码或排查报错意图）
     */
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
        // 如果同时提了报错、排查、为什么，说明是在查问题而不是单纯拉服务
        boolean diagnostic = DIAGNOSTIC_HINTS.stream().anyMatch(goal::contains)
                || DIAGNOSTIC_HINTS_EN.stream().anyMatch(lower::contains);
        return !diagnostic;
    }
}
