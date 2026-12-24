package com.pilot.core.loop;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.pilot.core.message.Message;
import com.pilot.core.util.Texts;

import tools.jackson.databind.JsonNode;

/**
 * 元数据用户约束与历史交接提取器：负责继承旧交接元数据、识别用户禁止/硬要求约束、
 * 提取激活技能以及过滤框架内部提示消息
 */
final class ContextPinsExtractor {

    private static final String REPOSITORY_SNAPSHOT_PREFIX = "## 仓库现状"; // 仓库快照起始标识
    private static final String MODIFIED_FILES_START = "<modified_files>"; // 旧版正文中修改文件清单起止标签
    private static final String MODIFIED_FILES_END = "</modified_files>";
    private static final int PINNED_HEAD_CONSTRAINTS = 2; // 淘汰约束时优先钉住开头条数
    private static final int MAX_USER_CONSTRAINT_CHARS = 160; // 单条用户约束最大字符数
    private static final int MIN_CONSTRAINT_CHARS = 4; // 有效约束最短长度

    private static final Pattern LIST_PREFIX = Pattern.compile("^(?:[-*•]\\s+|\\d+[.)、]\\s+|[a-zA-Z]\\)\\s+)");
    private static final Pattern CLAUSE_SPLIT = Pattern.compile("(?<=[。！？；])\\s*|(?<=[.!?])\\s+");
    private static final Pattern TRAILING_DELIM = Pattern.compile("[。！；]+$");
    private static final Pattern PROHIBITION =
        Pattern.compile("(?<!要)不要|(?:^|[，,、：:\\s；])别(?:再|改|动|删|碰|加|用|破坏|修改|覆盖|提交|引入|新增|重构|升级|降级|去|把|让)|"
            + "不得|禁止|严禁|切勿|千万别|绝不(?:要|能|允许)|不允许|本轮只读|只读不改|"
            + "(?:^|[，,：:])\\s*(?:请|先|暂时|这次)?(?:取消|撤回|不再(?:做|实现|添加|需要|支持))|"
            + "(?i)\\b(?:do\\s+not|don't|must\\s+not|mustn't|never|forbid(?:den)?|prohibit(?:ed)?|read[- ]only|"
            + "avoid\\s+(?:modifying|changing|editing|touching|deleting|breaking|adding))\\b|^(?:please\\s+)?cancel\\b");
    private static final Pattern REQUIREMENT =
        Pattern.compile("只允许|仅允许|只能(?:改|修改|编辑|动|用|在)|仅限|仅修改|只修改|只改|^(?:请)?(?:改为|改成).|"
            + "^(?:请)?(?:更正|纠正|修正要求|变更要求)(?:[，,：:\\s]|.{1,30}(?:改为|改成))|"
            + "(?i)^(?:correction|change of plan|updated requirement)\\s*[:,]|"
            + "保持.{0,12}(?:不变|原样|兼容|稳定)|向后兼容|零破坏|必须(?:保持|保留|使用|遵守|满足|通过|兼容)|务必(?:保持|保留|使用|遵守)|"
            + "(?i)\\b(?:only\\s+(?:modify|edit|change|touch|update|use)|"
            + "keep\\s+\\S+(?:\\s+\\S+){0,4}\\s+(?:unchanged|intact|compatible|as-is)|"
            + "backward[- ]compatible|must\\s+(?:keep|preserve|maintain|remain|use|follow))\\b");

    private ContextPinsExtractor() {
    }

    /**
     * 合并历史交接摘要中的元数据字段，跨多轮压缩保留请求、约束、已改文件、验证结论与死路黑名单
     */
    static void mergeHandoff(String text, ContextPinsState state) {
        JsonNode metadata = ContextPinsBudgetSlots.parsedMetadata(text);
        if (metadata == null) {
            if (!isInternal(text)) {
                state.getRequests().add(text);
            }
            return;
        }
        inheritStatus(metadata, state.getTruncatedFields(), state.getPendingCommands());
        metadata.path("evidence_refs").forEach(
            item -> ContextPinsState.addSlidingSet(state.getReferences(), item.asString(""),
                ContextPinsState.MAX_EVIDENCE_REFS));
        if (metadata.path("environment_constraints").isArray()) {
            metadata.path("environment_constraints").forEach(
                item -> ContextPinsState.addBoundedSet(item.asString(""), state.getEnvConstraints(),
                    ContextPinsState.MAX_ENVIRONMENT_CONSTRAINTS));
        }
        if (metadata.path("active_skills").isArray()) {
            metadata.path("active_skills").forEach(
                item -> ContextPinsState.addBoundedSet(item.asString(""), state.getSkills(),
                    ContextPinsState.MAX_ACTIVE_SKILLS));
        }
        if (metadata.path("user_constraints").isArray()) {
            metadata.path("user_constraints")
                .forEach(item -> addUserConstraint(item.asString(""), state.getUserConstraints()));
        }
        inheritModifiedFiles(metadata.path("modified_files"), state.getModifiedFiles());
        // 旧版文件清单只在正文中查找，避免元数据里的用户原文恰好提及同名标签
        inheritModifiedFilesFromBody(text.substring(0, text.lastIndexOf(ContextPins.MARKER)), state.getModifiedFiles());
        if (metadata.path("dead_ends").isArray()) {
            metadata.path("dead_ends")
                .forEach(item -> ContextPinsDeadEnds.inheritDeadEnd(item.asString(""), state.getDeadEnds()));
        }
        JsonNode verification = metadata.path("verification_state");
        if (verification.isObject() && verification.path("checks").isArray()) {
            verification.path("checks").forEach(
                item -> ContextPinsToolTracker.inheritVerificationCheck(item.asString(""),
                    state.getVerificationChecks()));
        }

        // 手动摘要的旧格式包含界面上仍然保留的前缀，只跳过相同前缀，不对用户重复确认的指令全局去重
        int prefix = text.startsWith(ContextPins.MANUAL_HANDOFF_PREFIX) ? state.getRequests().size() : 0;
        int index = 0;
        for (JsonNode item : metadata.path("user_requests")) {
            String request = item.asString("");
            if (index < prefix && request.equals(state.getRequests().get(index++))) {
                continue;
            }
            prefix = 0;
            if (!isInternal(request)) {
                state.getRequests().add(request);
            }
        }
    }

    // 继承旧元数据里的已截断字段标记和活跃后台命令表
    static void inheritStatus(JsonNode metadata, Set<String> truncated, LinkedHashMap<String, String> pending) {
        metadata.path("truncated_fields").forEach(field -> truncated.add(field.asString("")));
        JsonNode commands = metadata.path("pending_commands");
        if (commands.isObject()) {
            commands.properties().forEach(entry -> pending.putLast(entry.getKey(), entry.getValue().asString("")));
        }
    }

    /**
     * 从用户消息中提取禁止项与明确要求约束，自动跳过代码块、引用/堆栈噪声行和问句
     */
    static void extractUserConstraints(String text, LinkedHashMap<String, String> constraints) {
        if (text == null || text.isBlank()) {
            return;
        }

        // 逐行扫描并跟踪 ``` / ~~~ 代码围栏状态，避免把粘贴的代码或堆栈报错误当成用户约束
        String normalized = ToolOutputPresenter.normalizeLineEndings(text);
        boolean inFence = false;
        for (String rawLine : normalized.split("\n", -1)) {
            String line = rawLine.strip();
            if (line.startsWith("```") || line.startsWith("~~~")) {
                inFence = !inFence;
                continue;
            }
            if (inFence || line.isEmpty() || isNoiseLine(line)) {
                continue;
            }
            String cleanLine = LIST_PREFIX.matcher(line).replaceFirst("").strip();
            extractLineConstraints(cleanLine, constraints);
        }
    }

    // 从元数据数组里逐条校验并追加合法的已改文件路径
    private static void inheritModifiedFiles(JsonNode array, LinkedHashSet<String> target) {
        if (!array.isArray()) return;
        for (JsonNode item : array) {
            String path = item.asString("").strip();
            if (ToolCallPaths.validTrackedPath(path)) target.addLast(path);
        }
    }

    // 把单行拆成子句，跳过疑问句，命中禁止词或硬要求词才收进约束表
    private static void extractLineConstraints(String cleanLine, LinkedHashMap<String, String> constraints) {
        for (String rawClause : CLAUSE_SPLIT.split(cleanLine)) {
            String rawTrimmed = rawClause.strip();
            if (rawTrimmed.endsWith("?") || rawTrimmed.endsWith("？")) continue;
            String clause = TRAILING_DELIM.matcher(rawTrimmed).replaceFirst("");
            int matchStart = findConstraintSignalStart(clause);
            if (matchStart < 0) continue;
            addUserConstraint(sliceAroundMatch(clause, matchStart), constraints);
        }
    }

    // 查找子句中首个禁止类或强制要求类关键词的位置，都没命中返回 -1
    private static int findConstraintSignalStart(String clause) {
        Matcher prohibition = PROHIBITION.matcher(clause);
        if (prohibition.find()) return prohibition.start();
        Matcher requirement = REQUIREMENT.matcher(clause);
        return requirement.find() ? requirement.start() : -1;
    }

    // 超长子句围绕命中关键词向前后切片，既保住主语也不把双字代理对切碎
    private static String sliceAroundMatch(String clause, int matchStart) {
        // 禁止项可能埋在长句中间：围绕命中位置截取，保留前文适用对象并避免切破代理对
        if (clause.length() <= MAX_USER_CONSTRAINT_CHARS) return clause;
        int start = Math.max(0, matchStart - MAX_USER_CONSTRAINT_CHARS / 4);
        if (Character.isLowSurrogate(clause.charAt(start))) start++;
        int end = Math.min(clause.length(), start + MAX_USER_CONSTRAINT_CHARS);
        if (Character.isHighSurrogate(clause.charAt(end - 1))) end--;
        return clause.substring(start, end);
    }

    // 从技能激活消息里抠出技能名称并记入活跃技能集合（带上限）
    static void addActivatedSkill(String text, LinkedHashSet<String> skills) {
        if (text == null) {
            return;
        }
        String trimmed = text.stripLeading();
        if (!trimmed.startsWith(Message.SKILL_ACTIVATION_PREFIX)) {
            return;
        }

        // 技能名在前缀后到首个中英文逗号或换行之间
        String rest = trimmed.substring(Message.SKILL_ACTIVATION_PREFIX.length());
        int comma = rest.indexOf('，');
        if (comma < 0) {
            comma = rest.indexOf(',');
        }
        if (comma < 0) {
            comma = rest.indexOf('\n');
        }
        String name = (comma > 0 ? rest.substring(0, comma) : rest).strip();
        ContextPinsState.addBoundedSet(name, skills, ContextPinsState.MAX_ACTIVE_SKILLS);
    }

    /** 框架以 user 角色注入的提醒、截图、模型切换提醒和仓库快照都不是用户目标 */
    static boolean isInternal(String content) {
        return Message.isInternalUserText(content) || content.stripLeading().startsWith(REPOSITORY_SNAPSHOT_PREFIX);
    }

    /** 优先淘汰一般要求，保留用户的禁止项和取消指令；同级别保留开头两条与最新一次纠偏 */
    static void evictConstraint(List<String> constraints) {
        int middle = constraints.size() > PINNED_HEAD_CONSTRAINTS + 1 ? PINNED_HEAD_CONSTRAINTS : 0;
        for (int i = 0; i < constraints.size(); i++) {
            int index = (middle + i) % constraints.size();
            if (!PROHIBITION.matcher(constraints.get(index)).find()) {
                constraints.remove(index);
                return;
            }
        }
        constraints.remove(middle);
    }

    /** 兼容旧版未将 modified_files 写入 JSON 元数据的交接摘要，从正文标签补齐 */
    private static void inheritModifiedFilesFromBody(String text, LinkedHashSet<String> modifiedFiles) {
        // 先找成对的 <modified_files> 标签，缺任意一端说明不是旧版清单块
        int start = text.indexOf(MODIFIED_FILES_START);
        if (start < 0) {
            return;
        }
        int end = text.indexOf(MODIFIED_FILES_END, start + MODIFIED_FILES_START.length());
        if (end < 0) {
            return;
        }

        // 逐行校验路径合法性再合并，防脏数据混进已改文件集合
        String block = text.substring(start + MODIFIED_FILES_START.length(), end);
        for (String line : block.lines().toList()) {
            String path = line.strip();
            if (ToolCallPaths.validTrackedPath(path)) {
                modifiedFiles.addLast(path);
            }
        }
    }

    // 过滤引用行、diff 片段、异常栈、代码行和闭合标签，避免把粘贴文本误识别成用户约束
    private static boolean isNoiseLine(String line) {
        return line.startsWith(">") || line.startsWith("@@ ") || line.startsWith("+++ ") || line.startsWith("--- ")
            || line.startsWith("diff --git ") || line.startsWith("at ") || line.startsWith("Caused by:")
            || line.startsWith("import ") || line.startsWith("package ") || line.startsWith("{") || line.startsWith("}")
            || line.startsWith("</");
    }

    // 清洗、去重后写入约束表：忽略过短碎片，去标点归一后重复的不重复加
    private static void addUserConstraint(String raw, LinkedHashMap<String, String> constraints) {
        String clause = Texts.oneLine(raw, MAX_USER_CONSTRAINT_CHARS);
        if (clause.length() < MIN_CONSTRAINT_CHARS) {
            return;
        }
        String key = normalizeConstraintKey(clause);
        if (key.isEmpty() || constraints.containsKey(key)) {
            return;
        }
        constraints.put(key, clause);
    }

    // 去掉空白、引号和常见标点后转小写，专门拿来做约束语义去重键
    private static String normalizeConstraintKey(String clause) {
        return clause.toLowerCase(Locale.ROOT).replaceAll("[\\s`\"'“”‘’.,;:!?，。！？；：、()（）\\[\\]]+", "");
    }
}
