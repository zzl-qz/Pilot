package com.pilot.core.loop;

import java.util.Collection;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * 收尾门文本分类与格式化规则：识别多诉求任务、未动手/口头承诺继续、外部阻塞声明与确认提问。
 */
final class CompletionGateTextRules {

    static final int RECONCILE_GOAL_MAX_CHARS = 1_200; // 核对提示回灌原始目标的字符上限

    private static final int MULTI_REQ_GOAL_MIN_LENGTH = 180; // 达到该长度即视为偏复杂的多诉求目标
    private static final int EXPLICIT_MULTI_ITEM_MIN_LENGTH = 260; // 长段落配合多处断句也算显式多条款
    private static final int EXPLICIT_MULTI_ITEM_MIN_BULLETS = 3; // 显式多条款最少无序列表项数
    private static final int EXPLICIT_MULTI_ITEM_MIN_BREAKS = 2; // 长段落最少换行/分号断点数

    /** 识别带编号条款（如 1. / 2) / 一、）用于低成本判断多诉求任务 */
    private static final Pattern NUMBERED_CLAUSE_MARKER =
        Pattern.compile("(?:^|[\\r\\n\\s(（])(?:[1-9]\\d?[.)）\\]、]|[一二三四五六七八九十]+、)");
    /** 识别显式编号条款（如 1. / 2、 / (1) / （2） / ① / ② / 一、），排除版本号或小数（如 1.2.3） */
    private static final Pattern EXPLICIT_NUMBERED_CLAUSE =
        Pattern.compile("(?:^|[\\r\\n\\s:：;；,，、])(?:[1-9]\\d?(?:\\.(?!\\d)|[)）\\]、])|[一二三四五六七八九十]+、)"
            + "|(?:^|[^A-Za-z0-9_])[(（][1-9]\\d?[)）]|[\\u2460-\\u2473]");
    /** 识别中英文常见多诉求并列连接词 */
    private static final Pattern MULTI_CLAUSE_CONNECTOR = Pattern
        .compile("(?i)(?:同时|并且|以及|另外|此外|还要|并确保|\\b(?:additionally|furthermore|in\\s+addition|as\\s+well\\s+as)\\b)");
    /** 识别英文分句分号（两侧均为字母，避免代码字面量误匹配） */
    private static final Pattern CLAUSE_SEMICOLON = Pattern.compile("\\p{L};\\s+\\p{L}");
    /** 识别模型未调用工具却口头承诺“接下来继续执行”的半途停顿文案 */
    private static final Pattern PROMISE_TO_CONTINUE = Pattern.compile(
        "(?i)(?:(?:我将|我会|我准备|下面我|接下来(?:我|会|将|继续)|随后(?:我|会|将)|下一步(?:我|会|将)).{0,24}(?:继续|修改|改动|实现|编写|补|运行|验证|测试|处理|完成|落地|排查)"
            + "|\\b(?:i will|i'll|i am going to|i'm going to|next,?\\s*i(?:'ll| will)|let me now)\\s+(?:now\\s+)?(?:continue|proceed|implement|edit|modify|update|write|fix|run|verify|test)\\b)");
    /** 识别“尚未修改文件/尚未运行测试”的半途状态说明（若同时明确声明阻塞或停止，则不得误触发续推） */
    private static final Pattern UNSTARTED_STATUS = Pattern.compile("(?:当前|目前|暂时)?(?:还|尚)没有(?:修改|改动|开始|运行|执行)");
    /** 识别明确声明“修复未完成/不能交付”等未完成交付状态（避免误匹配「无未完成项」） */
    private static final Pattern UNFINISHED_DECLARATION =
        Pattern.compile("(?i)(?:(?:修复|改动|修改|实现|任务|本轮|功能|代码|测试|验证)(?:仍|还|尚)?(?:未|没有|未能)(?:完成|修复|修改|实现|落地|通过)"
            + "|(?:当前|目前|暂时)?(?:还|尚)没有(?:修改|改动|开始|运行|执行)" + "|(?:不能|无法|暂不能|暂无法)交付"
            + "|\\b(?:not\\s+yet\\s+(?:fixed|implemented|modified|completed|done)|cannot\\s+deliver|unable\\s+to\\s+deliver|fix\\s+is\\s+incomplete|work\\s+is\\s+incomplete|left\\s+unimplemented)\\b)");
    /** 识别模型明确声明停手或阻塞的词句，避免它合理止损时还被误推继续 */
    private static final Pattern EXPLICIT_STOP_OR_BLOCK =
        Pattern.compile("(?i)(?:无法继续|不能继续|已阻塞|存在阻塞|外部阻塞|已停止|停止继续|不再继续|暂不修改|没有继续|没有完成修复|未完成修复|放弃修改"
            + "|\\b(?:cannot proceed|unable to proceed|blocked by|stopping here)\\b)");
    /** 识别模型在正文里陈述的外部环境阻塞（缺凭据/网络/权限/沙箱限制等） */
    private static final Pattern EXTERNAL_ENV_BLOCKER_CLAIM =
        Pattern.compile("(?i)(?:缺少(?:外部)?(?:证书|凭据|密钥|token|权限|环境|账号|密码)|没有(?:网络|外网|浏览器|权限|凭据|账号)|无(?:网络|外网|浏览器|权限)"
            + "|外部(?:证书|凭据|依赖|服务|账号|权限)|权限(?:不足|受限|拒绝)|沙箱(?:限制|拒绝)|需要(?:人工|外部)(?:环境|介入|授权|凭据)"
            + "|\\b(?:missing\\s+(?:credentials?|certificates?|tokens?|api\\s+keys?|permissions?)"
            + "|no\\s+(?:network|internet|access|permission)|external\\s+(?:dependency|blocker|service|credentials?)|sandbox\\s+restriction)\\b)");
    /** 识别模型向用户反问或请确认的文案，防止把正常澄清提问当成“半途偷懒” */
    private static final Pattern USER_CONFIRMATION_PROMPT = Pattern.compile(
        "(?i)(?:[?？]\\s*$|请确认|请告诉我|请提供|是否继续|请选择|需要你确认|请问|能否告知|请补充|please confirm|would you like|please clarify|could you clarify|please provide)");

    private CompletionGateTextRules() {
    }

    /**
     * 判断目标是否包含多条显式需求条款（而非单句或简短双文件改动）：
     * 含至少 2 个显式编号条款、至少 3 条无序列表项，或正文不少于 260 字符且存在多处分句断点
     */
    static boolean hasExplicitMultiItemGoal(String goal) {
        if (goal == null || goal.isBlank()) {
            return false;
        }
        String text = goal.strip();

        // 1. 至少出现 2 个显式编号（如 1. / 2.、一、 / 二、）即命中
        var numbered = EXPLICIT_NUMBERED_CLAUSE.matcher(text);
        if (numbered.find() && numbered.find()) {
            return true;
        }

        // 2. 至少 3 行无序列表，或者长文本里包含 >=2 处分句断点也算显式多条款
        if (countBulletLines(text) >= EXPLICIT_MULTI_ITEM_MIN_BULLETS) {
            return true;
        }
        return text.length() >= EXPLICIT_MULTI_ITEM_MIN_LENGTH
            && countClauseBreaks(text) >= EXPLICIT_MULTI_ITEM_MIN_BREAKS;
    }

    /** 比 hasExplicitMultiItemGoal 更宽松：长度、分号、并列连接词或 2 条列表即视为多诉求目标 */
    static boolean hasMultiRequirementGoal(String goal) {
        if (goal == null || goal.isBlank()) {
            return false;
        }
        if (hasExplicitMultiItemGoal(goal)) {
            return true;
        }

        // 长文本、中英文分句分号或“同时/并且/另外”这类并列词都说明不止一件事
        String text = goal.strip();
        if (text.length() >= MULTI_REQ_GOAL_MIN_LENGTH || text.indexOf('；') >= 0
            || CLAUSE_SEMICOLON.matcher(text).find() || MULTI_CLAUSE_CONNECTOR.matcher(text).find()) {
            return true;
        }

        // 兜底检查 2 个编号条款或 2 行无序列表
        var numbered = NUMBERED_CLAUSE_MARKER.matcher(text);
        if (numbered.find() && numbered.find()) {
            return true;
        }
        return countBulletLines(text) >= 2;
    }

    /** 判断回复是不是“嘴上说接下来继续、实际没调工具”，排除正常向用户确认与明确声明阻塞的情况 */
    static boolean looksLikeDeferredContinuation(String text) {
        if (text == null || text.isBlank()) {
            return false;
        }
        String trimmed = text.strip();
        if (isUserConfirmationPrompt(trimmed)) {
            return false;
        }
        if (PROMISE_TO_CONTINUE.matcher(trimmed).find()) {
            return true;
        }
        return UNSTARTED_STATUS.matcher(trimmed).find() && !EXPLICIT_STOP_OR_BLOCK.matcher(trimmed).find();
    }

    static boolean looksLikeUnfinishedOrDeferred(String text) {
        return looksLikeDeferredContinuation(text) || looksLikeUnfinishedStatus(text);
    }

    /** 判断回复是否明确自称“尚未完成/不能交付”（排除向用户发问） */
    static boolean looksLikeUnfinishedStatus(String text) {
        if (text == null || text.isBlank()) {
            return false;
        }
        String trimmed = text.strip();
        return !isUserConfirmationPrompt(trimmed) && UNFINISHED_DECLARATION.matcher(trimmed).find();
    }

    static boolean isUserConfirmationPrompt(String text) {
        return text != null && !text.isBlank() && USER_CONFIRMATION_PROMPT.matcher(text.strip()).find();
    }

    static boolean citesExternalEnvironmentBlocker(String text) {
        return text != null && !text.isBlank()
            && (EXTERNAL_ENV_BLOCKER_CLAIM.matcher(text).find() || RuntimeGuidance.isExternalBlockerText(text));
    }

    /** 截断超长文本并附带中文截断标记 */
    static String capText(String text, int maxChars) {
        if (text.length() <= maxChars) {
            return text;
        }
        return text.substring(0, maxChars) + "…（已截断）";
    }

    static String bullets(Collection<String> values) {
        return values.stream().map(value -> "- " + value).collect(Collectors.joining("\n"));
    }

    /** 统计以 - / * / • / · 开头的无序列表行数 */
    private static int countBulletLines(String text) {
        int bulletLines = 0;
        for (String line : text.lines().toList()) {
            String trimmed = line.stripLeading();
            if (trimmed.startsWith("- ") || trimmed.startsWith("* ") || trimmed.startsWith("• ")
                || trimmed.startsWith("· ")) {
                bulletLines++;
            }
        }
        return bulletLines;
    }

    /** 统计文本中的有效换行断句数与分号数之和，用于估算长目标的条款密度 */
    private static int countClauseBreaks(String text) {
        int nonBlankLines = 0;
        int semicolons = 0;
        for (String line : text.lines().toList()) {
            String trimmed = line.strip();
            if (trimmed.isEmpty()) continue;
            nonBlankLines++;
            semicolons += countLineSemicolons(trimmed);
        }
        return Math.max(0, nonBlankLines - 1) + semicolons;
    }

    /** 统计单行里的中文分号以及作为自然语言断句的英文分号（后接空白或行尾） */
    private static int countLineSemicolons(String trimmed) {
        int count = 0;
        int len = trimmed.length();
        for (int i = 0; i < len; i++) {
            char ch = trimmed.charAt(i);
            if (ch == '；' || (ch == ';' && (i + 1 >= len || Character.isWhitespace(trimmed.charAt(i + 1))))) count++;
        }
        return count;
    }
}
