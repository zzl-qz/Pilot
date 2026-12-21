package com.pilot.server.agent;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 面向中文模糊需求描述的领域词提取与结构化命中上下文识别器。
 *
 * <p>纯线性字符扫描（零回溯正则），从非引号中文文本中剥离常见指令动词、虚词与泛化工程词，
 * 对全篇候选词按频次（TF）、跨子句分布、复合词特异度与正文/分点子句权重排序去重，
 * 产出高辨识度的 2–6 字业务复合词及核心子词，用于 Pre-flight 候选预定位。
 */
final class ChineseDomainAnchors {
    private static final int MIN_TERM_LEN = 2;
    private static final int MAX_COMPOUND_LEN = 6;
    private static final int MAX_STOP_PHRASE_LEN = 4;
    private static final int MIN_PREAMBLE_HAN_CHARS = 4;
    private static final int MIN_BODY_HAN_CHARS = 6;
    private static final int SCORE_LEN_4_PRIMARY = 30;
    private static final int SCORE_LEN_3_PRIMARY = 26;
    private static final int SCORE_LEN_2_PRIMARY = 22;
    private static final int SCORE_LEN_5_PRIMARY = 20;
    private static final int SCORE_LEN_6_PRIMARY = 18;
    private static final int SCORE_DERIVED_SUBTERM = 12;
    private static final int TF_REPEAT_BONUS = 10;
    private static final int MAX_TF_BONUS_STEPS = 3;
    private static final int CLAUSE_SPREAD_BONUS = 6;
    private static final int MAX_SPREAD_BONUS_STEPS = 2;
    private static final int BODY_CLAUSE_BONUS = 10;

    /** 2–4 字高频非领域停用短语（指令、口语开场白、连接词、状态词、泛化工程名词），按最长优先切分。 */
    private static final Set<String> STOP_PHRASES = Set.of(
        // 4 字短语
        "什么问题", "怎么回事", "怎么处理", "如何处理", "没有生效", "没有触发", "无法正常", "不能正常", "安全漏洞", "权限漏洞", "安全隐患",
        // 3 字短语
        "帮我看", "看一下", "一下子", "是不是", "有没有", "怎么样", "为什么", "不太好", "搜不到", "找不到", "查不到", "看不到", "打不开", "对不上", "误匹配", "不生效",
        "未生效", "不正常", "有问题", "没问题", "没办法", "不需要", "不可以", "不应该", "不存在", "配置项", "这一块", "那一块", "全修好", "都修好", "全改好", "都改好",
        "全做好", "都做好", "一次性",
        // 2 字请求/口语开场/修饰/连接词
        "我们", "你们", "他们", "咱们", "自己", "别人", "这块", "那块", "方面", "环节", "一个", "两个", "三个", "几个", "多个", "一些", "很多", "不少",
        "帮我", "帮忙", "麻烦", "请问", "请帮", "一下", "看看", "看下", "查下", "改下", "修下", "调下", "加下", "修好", "改好", "做好", "弄好", "搞定",
        "整体", "随便", "顺便", "一并", "彻底", "仔细", "重新", "直接", "尽量", "必须", "应该", "需要", "要求", "希望", "想要", "打算", "准备", "开始",
        "继续", "停止", "最近", "好像", "有点", "大家", "有些", "稍微", "大概", "可能", "基本", "主要", "具体", "相关", "对应", "其他", "另外", "此外",
        "同时", "然后", "接着", "或者", "以及", "并且", "而且", "但是", "不过", "如果", "假如", "虽然", "因为", "所以", "因此", "关于", "针对", "对于",
        "根据", "按照", "通过", "用于", "进行", "可以", "能够", "所有", "全部", "整个", "当前", "现有", "目前", "现在", "原来", "之前", "之后", "以后",
        "时候", "期间", "里面", "其中", "这里", "那里", "这边", "那边", "这个", "那个", "这些", "那些", "什么", "怎么", "哪里", "哪些", "如何", "是否",
        "不要", "不用", "不可", "不会", "不能", "无法", "没有", "不是", "还是", "就是", "也是", "都是", "是在", "的是", "已经", "正在", "将会", "会有",
        "会在", "会被", "还会", "也会", "就会", "还能", "也能", "就能", "还可", "仍能", "仍会", "依然", "仍然",
        // 2 字工程动作/状态词
        "支持", "增加", "新增", "添加", "修改", "改动", "修复", "修正", "优化", "重构", "改进", "调整", "排查", "定位", "分析", "检查", "核对", "确认",
        "验证", "测试", "避免", "确保", "保证", "防止", "解决", "处理", "实现", "完成", "开发", "编写", "补充", "完善", "升级", "迁移", "删除", "移除",
        "清理", "去掉", "关闭", "开启", "启用", "禁用", "打开", "提供", "使用", "调用", "执行", "运行", "启动", "构建", "编译", "部署", "发布", "提交",
        "反馈", "汇报", "报告", "提示", "显示", "展示", "出现", "发生", "导致", "造成", "引起", "触发", "影响", "涉及", "包含", "存在", "缺少", "丢失",
        "失效", "失败", "异常", "报错", "出错", "卡住", "超时", "不对", "不符", "不同", "整理", "梳理", "查看", "看到", "看见", "了解", "说明", "解释",
        "介绍", "总结", "点击", "按下", "选择",
        // 2 字泛化非领域名词
        "问题", "毛病", "缺陷", "错误", "漏洞", "隐患", "安全", "情况", "现象", "场景", "地方", "部分", "内容", "信息", "数据", "功能", "逻辑", "代码",
        "文件", "目录", "项目", "仓库", "系统", "模块", "页面", "界面", "按钮", "接口", "方法", "函数", "参数", "字段", "变量", "配置", "规则", "策略",
        "流程", "过程", "机制", "方案", "风格", "结构", "架构", "性能", "效果", "体验", "文档", "注释", "日志", "团队", "同事", "同学", "人员", "用户");

    /** 领域词头部常见的 2–3 字范围限定前缀；后接 >=2 字主体时剥离。 */
    private static final List<String> SCOPE_PREFIXES =
        List.of("全公司", "全平台", "全系统", "全集团", "全链路", "全渠道", "本公司", "本部门", "跨部门", "跨公司", "按公司", "按部门");

    /** 2 字高泛化后缀词：保留在复合词内（如“公域邮箱”“社媒账号”“联系方式”），但不单独拆成 2 字子锚点。 */
    private static final Set<String> GENERIC_SUBTERMS = Set.of("账号", "邮箱", "管理", "中心", "服务", "列表", "详情", "记录", "状态",
        "类型", "名称", "时间", "日期", "数量", "金额", "公司", "部门", "平台", "渠道", "方式");

    /** 无歧义企业中文简称到全称前缀的轻量扩展（与原复合词共享同一语义组，不重复计共现）。 */
    private static final Map<String, String> ABBREVIATION_PREFIXES =
        Map.of("社媒", "社交", "企微", "企业微信", "电销", "电话销售", "风控", "风险控制");

    /** 中英混合短语中应忽略的纯英文虚词/通用动词前缀（避免抽出 to导出 / fix模板 等噪声）。 */
    private static final Set<String> MIXED_ASCII_STOP_WORDS = Set.of("to", "in", "on", "is", "at", "of", "by", "or",
        "an", "as", "if", "do", "no", "up", "it", "we", "he", "be", "the", "and", "for", "not", "fix", "add", "bug",
        "get", "set", "run", "new", "old", "all", "use", "has", "was", "are", "can", "may", "out", "try", "src", "app",
        "web", "dev", "com", "org", "net", "http", "https", "www", "typescript", "javascript");

    /** 单字硬切分虚词（绝少出现在核心业务复合词内部）。 */
    private static final String HARD_SPLIT_CHARS = "的了在是有把被给让和与或也都很太请说看吗呢吧啊呀着地得就才又而但却没里";

    /** 片段首部可安全裁剪的单字介词/限定词（裁剪后仍须 >=2 字）。 */
    private static final String LEADING_GLUE_CHARS = "各每某该此其再仍还已正将应须需按据由从向到对为以于";

    /** 片段尾部可安全裁剪的单字助词/方位/情态词（裁剪后仍须 >=2 字）。 */
    private static final String TRAILING_GLUE_CHARS = "会能可要将已正不未后前时里中上下内外等处";

    /** 子句边界标点，用于统计跨子句分布。 */
    private static final String CLAUSE_DELIMITERS = "\n\r。；;，,：:？！?!";

    /** Swagger / OpenAPI 注解关键字（带括号或空格边界以避开 @Target 等无关注解）。 */
    private static final List<String> SWAGGER_MARKERS = List.of("@Tag(", "@Tag ", "@Operation(", "@Operation ",
        "@Schema(", "@Schema ", "@Api(", "@ApiOperation(", "@ApiModel(", "@ApiModelProperty(", "@Parameter(");

    /** MyBatis XML 映射与注释标记。 */
    private static final List<String> MYBATIS_MARKERS =
        List.of("<!--", "-->", "<mapper", "<select", "<insert", "<update", "<delete", "<sql", "<resultMap");

    /** 前端 JSX/模板/消息组件中常见的 UI 文案标签特征。 */
    private static final List<String> UI_LINE_MARKERS = List.of("label=", "title=", "placeholder=", "message:", "<p>",
        "<span>", "<button", "<label", "<h1", "<h2", "<h3", "message.info", "message.success", "message.warning",
        "message.error", "moduleText(", "toast(", "notification.");

    record DomainTerm(String text, String groupKey) {
    }

    private record HanSpan(String text, boolean inBodyClause, int clauseIndex) {
    }

    @FunctionalInterface
    private interface TermSink {
        void accept(String text, String groupKey, boolean primary, boolean abbreviationExpansion);
    }

    private static final class TermCandidate {
        final String text;
        final String groupKey;
        final int firstOrder;
        final boolean abbreviationExpansion;
        boolean primary;
        boolean inBodyClause;
        int occurrences;
        int lastClauseIndex = -1;
        int clauseSpread;

        TermCandidate(String text, String groupKey, int firstOrder, boolean primary, boolean abbreviationExpansion) {
            this.text = text;
            this.groupKey = groupKey;
            this.firstOrder = firstOrder;
            this.primary = primary;
            this.abbreviationExpansion = abbreviationExpansion;
        }

        void record(boolean primaryHit, boolean bodyClause, int clauseIndex) {
            this.occurrences++;
            if (primaryHit) {
                this.primary = true;
            }
            if (bodyClause) {
                this.inBodyClause = true;
            }
            if (clauseIndex != this.lastClauseIndex) {
                this.lastClauseIndex = clauseIndex;
                this.clauseSpread++;
            }
        }

        int score() {
            int base = isMixedTechPhrase(text) ? SCORE_LEN_4_PRIMARY : baseSpecificityScore(text.length(), primary);
            int tfBonus = Math.min(Math.max(0, occurrences - 1), MAX_TF_BONUS_STEPS) * TF_REPEAT_BONUS;
            int spreadBonus = Math.min(Math.max(0, clauseSpread - 1), MAX_SPREAD_BONUS_STEPS) * CLAUSE_SPREAD_BONUS;
            int bodyBonus = inBodyClause ? BODY_CLAUSE_BONUS : 0;
            return base + tfBonus + spreadBonus + bodyBonus;
        }

        DomainTerm toDomainTerm() {
            return new DomainTerm(text, groupKey);
        }
    }

    private ChineseDomainAnchors() {
    }

    /** 从已剔除引号字面量的中文查询中全篇抽取候选词，按 TF + 复合词特异度 + 正文权重排序并按语义组去重返回前 {@code maxTerms} 个。 */
    static List<DomainTerm> extract(String unquotedQuery, int maxTerms) {
        if (unquotedQuery == null || unquotedQuery.isBlank() || maxTerms <= 0) {
            return List.of();
        }
        Map<String, TermCandidate> candidates = new LinkedHashMap<>();
        int[] order = {0};
        extractMixedTechHanPhrases(unquotedQuery, candidates, order);
        for (HanSpan span : extractHanSpans(unquotedQuery)) {
            TermSink sink = (text, groupKey, primary, abbrev) -> recordCandidate(candidates, order, text, groupKey,
                primary, abbrev, span);
            for (String fragment : splitSpanByStopWords(span.text())) {
                collectTermsFromFragment(fragment, sink);
            }
        }
        if (candidates.isEmpty()) {
            return List.of();
        }
        List<TermCandidate> ranked = new ArrayList<>(candidates.values());
        ranked.sort(Comparator.comparingInt(TermCandidate::score).reversed()
            .thenComparing(Comparator.comparing((TermCandidate c) -> c.primary).reversed())
            .thenComparingInt(c -> c.firstOrder));
        return selectTopByGroup(ranked, maxTerms);
    }

    private static void recordCandidate(Map<String, TermCandidate> candidates, int[] order, String text,
        String groupKey, boolean primary, boolean abbreviationExpansion, HanSpan span) {
        TermCandidate existing = candidates.get(text);
        if (existing == null) {
            TermCandidate created = new TermCandidate(text, groupKey, order[0]++, primary, abbreviationExpansion);
            created.record(primary, span.inBodyClause(), span.clauseIndex());
            candidates.put(text, created);
            return;
        }
        // 仅主词或独立出现才累加 TF/子句分布，避免 4 字复合词派生尾词反向抬高泛化 2 字词得分
        if (primary || !existing.primary) {
            existing.record(primary, span.inBodyClause(), span.clauseIndex());
        }
    }

    private static List<DomainTerm> selectTopByGroup(List<TermCandidate> ranked, int maxTerms) {
        List<DomainTerm> selected = new ArrayList<>(Math.min(ranked.size(), maxTerms));
        Set<String> selectedTexts = new LinkedHashSet<>();
        Set<String> selectedGroups = new LinkedHashSet<>();
        for (TermCandidate c : ranked) {
            if (selected.size() < maxTerms && !c.abbreviationExpansion && selectedGroups.add(c.groupKey)) {
                selected.add(c.toDomainTerm());
                selectedTexts.add(c.text);
            }
        }
        for (TermCandidate c : ranked) {
            if (selected.size() < maxTerms && c.abbreviationExpansion && selectedGroups.contains(c.groupKey)
                && selectedTexts.add(c.text)) {
                selected.add(c.toDomainTerm());
            }
        }
        for (TermCandidate c : ranked) {
            if (selected.size() < maxTerms && selectedTexts.add(c.text)) {
                selected.add(c.toDomainTerm());
            }
        }
        return List.copyOf(selected);
    }

    private static int baseSpecificityScore(int length, boolean primary) {
        if (!primary) {
            return SCORE_DERIVED_SUBTERM;
        }
        return switch (length) {
            case 4 -> SCORE_LEN_4_PRIMARY;
            case 3 -> SCORE_LEN_3_PRIMARY;
            case 2 -> SCORE_LEN_2_PRIMARY;
            case 5 -> SCORE_LEN_5_PRIMARY;
            default -> SCORE_LEN_6_PRIMARY;
        };
    }

    /** 判定命中行或路径是否处于高信息密度结构化上下文（Swagger / Javadoc / MyBatis XML / i18n / UI / README）。 */
    static boolean isStructuralHit(String displayPath, String lineContent, boolean inDocComment) {
        String lowerPath = displayPath.toLowerCase(Locale.ROOT);
        if (isI18nOrUiPath(lowerPath) || isReadmeOrModuleFile(lowerPath)) {
            return true;
        }
        String trimmed = lineContent == null ? "" : lineContent.strip();
        if (trimmed.isEmpty()) {
            return false;
        }
        if (inDocComment || trimmed.startsWith("/**") || trimmed.startsWith("* ")
            || containsAny(trimmed, SWAGGER_MARKERS)) {
            return true;
        }
        if (lowerPath.endsWith(".xml") && (lowerPath.contains("mapper") || lowerPath.contains("mybatis")
            || containsAny(trimmed, MYBATIS_MARKERS))) {
            return true;
        }
        return isUiCodeFile(lowerPath) && containsAny(trimmed, UI_LINE_MARKERS);
    }

    static boolean isI18nOrUiPath(String lowerPath) {
        return lowerPath.contains("/i18n/") || lowerPath.startsWith("i18n/") || lowerPath.contains("/locales/")
            || lowerPath.startsWith("locales/") || lowerPath.contains("/lang/") || lowerPath.endsWith(".properties")
            || lowerPath.endsWith(".vue") || lowerPath.endsWith(".html") || lowerPath.endsWith(".ftl");
    }

    private static boolean isReadmeOrModuleFile(String lowerPath) {
        int slash = lowerPath.lastIndexOf('/');
        String name = slash < 0 ? lowerPath : lowerPath.substring(slash + 1);
        return name.startsWith("readme") || "pom.xml".equals(name) || "package.json".equals(name);
    }

    private static boolean isUiCodeFile(String lowerPath) {
        return lowerPath.endsWith(".tsx") || lowerPath.endsWith(".jsx") || lowerPath.endsWith(".ts")
            || lowerPath.endsWith(".js");
    }

    private static boolean containsAny(String text, List<String> markers) {
        return markers.stream().anyMatch(text::contains);
    }

    /** 线性扫描紧邻的中英混合业务短语（如 {@code PDF导出}、{@code mail模板}、{@code CRM商机}），零正则回溯。 */
    private static void extractMixedTechHanPhrases(String text, Map<String, TermCandidate> candidates, int[] order) {
        int bodyStart = findBodyClauseStart(text);
        int clauseIndex = 0;
        int len = text.length();
        int i = 0;
        while (i < len) {
            char ch = text.charAt(i);
            if (CLAUSE_DELIMITERS.indexOf(ch) >= 0) {
                clauseIndex++;
                i++;
                continue;
            }
            if (!isAsciiLetter(ch) || (i > 0 && isMixedBoundaryBlockChar(text.charAt(i - 1)))) {
                i++;
                continue;
            }
            int asciiEnd = i + 1;
            while (asciiEnd < len && (isAsciiLetter(text.charAt(asciiEnd))
                || (text.charAt(asciiEnd) >= '0' && text.charAt(asciiEnd) <= '9'))) {
                asciiEnd++;
            }
            int asciiLen = asciiEnd - i;
            if (asciiLen < 2 || asciiLen > 10 || asciiEnd >= len || !isHan(text.charAt(asciiEnd))) {
                i = asciiEnd;
                continue;
            }
            String ascii = text.substring(i, asciiEnd);
            int hanEnd = asciiEnd;
            while (hanEnd < len && isHan(text.charAt(hanEnd))) {
                hanEnd++;
            }
            if (!MIXED_ASCII_STOP_WORDS.contains(ascii.toLowerCase(Locale.ROOT))) {
                recordMixedCandidates(ascii, text.substring(asciiEnd, hanEnd), i >= bodyStart, clauseIndex, candidates,
                    order);
            }
            i = hanEnd;
        }
    }

    private static void recordMixedCandidates(String ascii, String rawHan, boolean inBody, int clauseIndex,
        Map<String, TermCandidate> candidates, int[] order) {
        List<String> frags = splitSpanByStopWords(rawHan);
        String han = frags.isEmpty() ? "" : trimGlueChars(frags.getFirst());
        if (han.length() < MIN_TERM_LEN || isStopTerm(han)) {
            return;
        }
        String primaryHan = han.length() <= 4 ? han : han.substring(0, 4);
        String phrase = ascii + primaryHan;
        String group = phrase.toLowerCase(Locale.ROOT);
        HanSpan span = new HanSpan(phrase, inBody, clauseIndex);
        recordCandidate(candidates, order, phrase, group, true, false, span);
        if (primaryHan.length() > 2 && !isStopTerm(primaryHan.substring(0, 2))) {
            recordCandidate(candidates, order, ascii + primaryHan.substring(0, 2), group, true, false, span);
        }
    }

    private static boolean isMixedTechPhrase(String text) {
        return !text.isEmpty() && isAsciiLetter(text.charAt(0));
    }

    private static boolean isAsciiLetter(char ch) {
        return (ch >= 'A' && ch <= 'Z') || (ch >= 'a' && ch <= 'z');
    }

    private static boolean isMixedBoundaryBlockChar(char ch) {
        return isAsciiLetter(ch) || (ch >= '0' && ch <= '9') || "_-./\\".indexOf(ch) >= 0;
    }

    private static List<HanSpan> extractHanSpans(String text) {
        List<HanSpan> spans = new ArrayList<>();
        int bodyStart = findBodyClauseStart(text);
        int start = -1;
        int clauseIndex = 0;
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            boolean han = isHan(ch);
            if (han && start < 0) {
                start = i;
            } else if (!han && start >= 0) {
                if (i - start >= MIN_TERM_LEN) {
                    spans.add(new HanSpan(text.substring(start, i), start >= bodyStart, clauseIndex));
                }
                start = -1;
            }
            if (!han && CLAUSE_DELIMITERS.indexOf(ch) >= 0) {
                clauseIndex++;
            }
        }
        if (start >= 0 && text.length() - start >= MIN_TERM_LEN) {
            spans.add(new HanSpan(text.substring(start), start >= bodyStart, clauseIndex));
        }
        return spans;
    }

    /** 定位分点列表或“开场白：具体需求”冒号之后的正文起点；平铺单句返回 {@link Integer#MAX_VALUE}。 */
    private static int findBodyClauseStart(String text) {
        int totalHan = 0;
        for (int i = 0; i < text.length(); i++) {
            if (isHan(text.charAt(i))) {
                totalHan++;
            }
        }
        int seenHan = 0;
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (isHan(ch)) {
                seenHan++;
                continue;
            }
            if (isEnumerationMarkerAt(text, i)) {
                return i;
            }
            if ((ch == '：' || ch == ':') && seenHan >= MIN_PREAMBLE_HAN_CHARS
                && totalHan - seenHan >= MIN_BODY_HAN_CHARS) {
                return i + 1;
            }
        }
        return Integer.MAX_VALUE;
    }

    private static boolean isEnumerationMarkerAt(String text, int index) {
        char ch = text.charAt(index);
        if (ch == '①' || ch == '②' || ch == '③') {
            return true;
        }
        if (index > 0) {
            char prev = text.charAt(index - 1);
            if (!Character.isWhitespace(prev) && CLAUSE_DELIMITERS.indexOf(prev) < 0) {
                return false;
            }
        }
        if ((ch == '(' || ch == '（') && index + 2 < text.length() && text.charAt(index + 1) == '1'
            && (text.charAt(index + 2) == ')' || text.charAt(index + 2) == '）')) {
            return true;
        }
        if (ch >= '1' && ch <= '9' && index + 1 < text.length()) {
            char next = text.charAt(index + 1);
            return next == '.' || next == '、' || next == ')' || next == '）';
        }
        return false;
    }

    private static boolean isHan(char ch) {
        return Character.UnicodeScript.of(ch) == Character.UnicodeScript.HAN;
    }

    private static List<String> splitSpanByStopWords(String span) {
        List<String> fragments = new ArrayList<>();
        int start = 0;
        int i = 0;
        while (i < span.length()) {
            int stopLen = matchStopLengthAt(span, i);
            if (stopLen > 0) {
                if (i - start >= MIN_TERM_LEN) {
                    fragments.add(span.substring(start, i));
                }
                i += stopLen;
                start = i;
            } else {
                i++;
            }
        }
        if (span.length() - start >= MIN_TERM_LEN) {
            fragments.add(span.substring(start));
        }
        return fragments;
    }

    private static int matchStopLengthAt(String span, int index) {
        int maxLen = Math.min(MAX_STOP_PHRASE_LEN, span.length() - index);
        for (int len = maxLen; len >= MIN_TERM_LEN; len--) {
            if (STOP_PHRASES.contains(span.substring(index, index + len))) {
                return len;
            }
        }
        return HARD_SPLIT_CHARS.indexOf(span.charAt(index)) >= 0 ? 1 : 0;
    }

    private static void collectTermsFromFragment(String raw, TermSink sink) {
        String frag = trimGlueChars(stripScopePrefix(raw));
        if (frag.length() < MIN_TERM_LEN || isStopTerm(frag)) {
            return;
        }
        int len = frag.length();
        if (len == MIN_TERM_LEN) {
            if (!GENERIC_SUBTERMS.contains(frag)) {
                sink.accept(frag, frag, true, false);
            }
            return;
        }
        if (len <= MAX_COMPOUND_LEN) {
            emitBoundedCompound(frag, sink);
            return;
        }
        emitLongPhraseCompounds(frag, sink);
    }

    private static void emitBoundedCompound(String compound, TermSink sink) {
        String group = compound;
        sink.accept(compound, group, true, false);
        addAbbreviationExpansion(compound, group, sink);
        int len = compound.length();
        if (len == 4) {
            addInformativeTail(compound.substring(2), group, false, sink);
        } else if (len == 5) {
            String tail3 = compound.substring(2);
            if (!isStopTerm(tail3) && !GENERIC_SUBTERMS.contains(tail3)) {
                sink.accept(tail3, group, true, false);
            }
        } else if (len == 6) {
            emitSixCharParts(compound, group, sink);
        }
    }

    private static void emitSixCharParts(String compound, String group, TermSink sink) {
        String head4 = compound.substring(0, 4);
        if (!isStopTerm(head4) && !startsWithScopeChar(head4)) {
            sink.accept(head4, head4, true, false);
            addAbbreviationExpansion(head4, head4, sink);
        }
        String tail4 = compound.substring(2);
        if (!isStopTerm(tail4) && !startsWithGenericSubterm(tail4)) {
            sink.accept(tail4, group, true, false);
        }
        String tail2 = compound.substring(4);
        addInformativeTail(tail2, tail2, true, sink);
    }

    private static void emitLongPhraseCompounds(String phrase, TermSink sink) {
        int len = phrase.length();
        String head4 = phrase.substring(0, 4);
        if (!isStopTerm(head4) && !startsWithScopeChar(head4)) {
            sink.accept(head4, head4, true, false);
            addAbbreviationExpansion(head4, head4, sink);
        }
        if (len >= 10) {
            String mid4 = phrase.substring(4, 8);
            if (!isStopTerm(mid4) && !startsWithScopeChar(mid4) && !startsWithGenericSubterm(mid4)) {
                sink.accept(mid4, mid4, true, false);
                addAbbreviationExpansion(mid4, mid4, sink);
            }
        }
        String tail4 = phrase.substring(len - 4);
        if (!isStopTerm(tail4) && !startsWithGenericSubterm(tail4)) {
            sink.accept(tail4, tail4, true, false);
            addAbbreviationExpansion(tail4, tail4, sink);
        }
        addInformativeTail(phrase.substring(len - 2), tail4, false, sink);
    }

    private static void addAbbreviationExpansion(String compound, String group, TermSink sink) {
        if (compound.length() < 4) {
            return;
        }
        for (Map.Entry<String, String> entry : ABBREVIATION_PREFIXES.entrySet()) {
            String abbr = entry.getKey();
            if (compound.startsWith(abbr)) {
                String expanded = entry.getValue() + compound.substring(abbr.length());
                if (expanded.length() <= MAX_COMPOUND_LEN) {
                    sink.accept(expanded, group, true, true);
                }
                return;
            }
        }
    }

    private static void addInformativeTail(String tail, String group, boolean primary, TermSink sink) {
        if (tail.length() >= MIN_TERM_LEN && !isStopTerm(tail) && !GENERIC_SUBTERMS.contains(tail)) {
            sink.accept(tail, group, primary, false);
        }
    }

    private static String stripScopePrefix(String raw) {
        for (String prefix : SCOPE_PREFIXES) {
            if (raw.startsWith(prefix) && raw.length() - prefix.length() >= MIN_TERM_LEN) {
                return raw.substring(prefix.length());
            }
        }
        return raw;
    }

    private static String trimGlueChars(String text) {
        int start = 0;
        int end = text.length();
        while (end - start > MIN_TERM_LEN && LEADING_GLUE_CHARS.indexOf(text.charAt(start)) >= 0) {
            start++;
        }
        while (end - start > MIN_TERM_LEN && TRAILING_GLUE_CHARS.indexOf(text.charAt(end - 1)) >= 0) {
            end--;
        }
        return text.substring(start, end);
    }

    private static boolean startsWithScopeChar(String text) {
        return text.charAt(0) == '全' || text.charAt(0) == '本' || text.charAt(0) == '跨';
    }

    private static boolean startsWithGenericSubterm(String text) {
        return text.length() >= MIN_TERM_LEN && GENERIC_SUBTERMS.contains(text.substring(0, MIN_TERM_LEN));
    }

    private static boolean isStopTerm(String term) {
        return STOP_PHRASES.contains(term) || SCOPE_PREFIXES.contains(term);
    }
}
