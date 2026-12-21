package com.pilot.server.agent;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 面向中文模糊需求描述的领域词提取与结构化命中上下文识别器。
 *
 * <p>纯线性字符扫描（零回溯正则），从非引号中文文本中剥离常见指令动词、虚词与泛化工程词，
 * 产出高辨识度的 2–6 字业务复合词及核心子词，用于 Pre-flight 候选预定位。
 */
final class ChineseDomainAnchors {
    private static final int MIN_TERM_LEN = 2;
    private static final int MAX_COMPOUND_LEN = 6;
    private static final int MAX_STOP_PHRASE_LEN = 4;

    /** 2–4 字高频非领域停用短语（指令、连接词、状态词、泛化工程名词），按最长优先切分。 */
    private static final Set<String> STOP_PHRASES = Set.of(
        // 4 字短语
        "什么问题", "怎么回事", "怎么处理", "如何处理", "没有生效", "没有触发", "无法正常", "不能正常",
        // 3 字短语
        "帮我看", "看一下", "一下子", "是不是", "有没有", "怎么样", "为什么", "不太好", "搜不到", "找不到", "查不到", "看不到", "打不开", "对不上", "误匹配", "不生效",
        "未生效", "不正常", "有问题", "没问题", "没办法", "不需要", "不可以", "不应该", "不存在", "配置项",
        // 2 字请求/修饰/连接词
        "帮我", "帮忙", "麻烦", "请问", "请帮", "一下", "看看", "看下", "整体", "随便", "顺便", "一并", "彻底", "仔细", "重新", "直接", "尽量", "必须",
        "应该", "需要", "要求", "希望", "想要", "打算", "准备", "开始", "继续", "停止", "最近", "好像", "有点", "大家", "有些", "稍微", "大概", "可能",
        "基本", "主要", "具体", "相关", "对应", "其他", "另外", "此外", "同时", "然后", "接着", "或者", "以及", "并且", "而且", "但是", "不过", "如果",
        "假如", "虽然", "因为", "所以", "因此", "关于", "针对", "对于", "根据", "按照", "通过", "用于", "进行", "可以", "能够", "所有", "全部", "整个",
        "当前", "现有", "目前", "现在", "原来", "之前", "之后", "以后", "时候", "期间", "里面", "其中", "这里", "那里", "这边", "那边", "这个", "那个",
        "这些", "那些", "什么", "怎么", "哪里", "哪些", "如何", "是否", "不要", "不用", "不可", "不会", "不能", "无法", "没有", "不是", "还是", "就是",
        "也是", "都是", "是在", "的是", "已经", "正在", "将会", "会有", "会在", "会被", "还会", "也会", "就会",
        // 2 字工程动作/状态词
        "支持", "增加", "新增", "添加", "修改", "改动", "修复", "修正", "优化", "重构", "改进", "调整", "排查", "定位", "分析", "检查", "核对", "确认",
        "验证", "测试", "避免", "确保", "保证", "防止", "解决", "处理", "实现", "完成", "开发", "编写", "补充", "完善", "升级", "迁移", "删除", "移除",
        "清理", "去掉", "关闭", "开启", "启用", "禁用", "打开", "提供", "使用", "调用", "执行", "运行", "启动", "构建", "编译", "部署", "发布", "提交",
        "反馈", "汇报", "报告", "提示", "显示", "展示", "出现", "发生", "导致", "造成", "引起", "触发", "影响", "涉及", "包含", "存在", "缺少", "丢失",
        "失效", "失败", "异常", "报错", "出错", "卡住", "超时", "不对", "不符", "不同", "整理", "梳理", "查看", "了解", "说明", "解释", "介绍", "总结",
        "点击", "按下", "选择",
        // 2 字泛化非领域名词
        "问题", "毛病", "缺陷", "错误", "情况", "现象", "场景", "地方", "部分", "内容", "信息", "数据", "功能", "逻辑", "代码", "文件", "目录", "项目",
        "仓库", "系统", "模块", "页面", "界面", "按钮", "接口", "方法", "函数", "参数", "字段", "变量", "配置", "规则", "策略", "流程", "过程", "机制",
        "方式", "方案", "风格", "结构", "架构", "性能", "效果", "体验", "文档", "注释", "日志", "团队", "同事", "同学", "人员", "用户");

    /** 领域词头部常见的 2–3 字范围限定前缀；后接 >=2 字主体时剥离。 */
    private static final List<String> SCOPE_PREFIXES =
        List.of("全公司", "全平台", "全系统", "全集团", "全链路", "全渠道", "本公司", "本部门", "跨部门", "跨公司", "按公司", "按部门");

    /** 2 字高泛化后缀词：保留在复合词内（如“公域邮箱”“社媒账号”），但不单独拆成 2 字子锚点。 */
    private static final Set<String> GENERIC_SUBTERMS = Set.of("账号", "邮箱", "管理", "中心", "服务", "列表", "详情", "记录", "状态",
        "类型", "名称", "时间", "日期", "数量", "金额", "公司", "部门", "平台", "渠道");

    /** 无歧义企业中文简称到全称前缀的轻量扩展（与原复合词共享同一语义组，不重复计共现）。 */
    private static final Map<String, String> ABBREVIATION_PREFIXES =
        Map.of("社媒", "社交", "企微", "企业微信", "电销", "电话销售", "风控", "风险控制");

    /** 单字硬切分虚词（绝少出现在核心业务复合词内部）。 */
    private static final String HARD_SPLIT_CHARS = "的了在是有把被给让和与或也都很太请说看吗呢吧啊呀着地得就才又而但却没";

    /** 片段首部可安全裁剪的单字介词/限定词（裁剪后仍须 >=2 字）。 */
    private static final String LEADING_GLUE_CHARS = "各每某该此其再仍还已正将应须需按据由从向到对为以于";

    /** 片段尾部可安全裁剪的单字助词/方位/情态词（裁剪后仍须 >=2 字）。 */
    private static final String TRAILING_GLUE_CHARS = "会能可要将已正不未后前时里中上下内外等处";

    /** Swagger / OpenAPI 注解关键字（带括号或空格边界以避开 @Target 等无关注解）。 */
    private static final List<String> SWAGGER_MARKERS = List.of("@Tag(", "@Tag ", "@Operation(", "@Operation ",
        "@Schema(", "@Schema ", "@Api(", "@ApiOperation(", "@ApiModel(", "@ApiModelProperty(", "@Parameter(");

    /** MyBatis XML 映射与注释标记。 */
    private static final List<String> MYBATIS_MARKERS =
        List.of("<!--", "-->", "<mapper", "<select", "<insert", "<update", "<delete", "<sql", "<resultMap");

    /** 前端 JSX/模板中常见的 UI 文案标签特征。 */
    private static final List<String> UI_LINE_MARKERS = List.of("label=", "title=", "placeholder=", "message:", "<p>",
        "<span>", "<button", "<label", "<h1", "<h2", "<h3");

    record DomainTerm(String text, String groupKey) {
    }

    private ChineseDomainAnchors() {
    }

    /** 从已剔除引号字面量的中文查询中抽取最多 {@code maxTerms} 个去重领域词。 */
    static List<DomainTerm> extract(String unquotedQuery, int maxTerms) {
        if (unquotedQuery == null || unquotedQuery.isBlank() || maxTerms <= 0) {
            return List.of();
        }
        List<DomainTerm> compounds = new ArrayList<>();
        List<DomainTerm> subTerms = new ArrayList<>();
        for (String span : extractHanSpans(unquotedQuery)) {
            for (String fragment : splitSpanByStopWords(span)) {
                collectTermsFromFragment(fragment, compounds, subTerms);
            }
        }
        Map<String, DomainTerm> merged = new LinkedHashMap<>();
        appendUnique(merged, compounds, maxTerms);
        appendUnique(merged, subTerms, maxTerms);
        return List.copyOf(merged.values());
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
        if (inDocComment || trimmed.startsWith("/**") || trimmed.startsWith("* ")) {
            return true;
        }
        if (containsAny(trimmed, SWAGGER_MARKERS)) {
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
        for (String marker : markers) {
            if (text.contains(marker)) {
                return true;
            }
        }
        return false;
    }

    private static List<String> extractHanSpans(String text) {
        List<String> spans = new ArrayList<>();
        int start = -1;
        for (int i = 0; i < text.length(); i++) {
            boolean han = Character.UnicodeScript.of(text.charAt(i)) == Character.UnicodeScript.HAN;
            if (han && start < 0) {
                start = i;
            } else if (!han && start >= 0) {
                if (i - start >= MIN_TERM_LEN) {
                    spans.add(text.substring(start, i));
                }
                start = -1;
            }
        }
        if (start >= 0 && text.length() - start >= MIN_TERM_LEN) {
            spans.add(text.substring(start));
        }
        return spans;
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

    private static void collectTermsFromFragment(String raw, List<DomainTerm> compounds, List<DomainTerm> subTerms) {
        String frag = trimGlueChars(stripScopePrefix(raw));
        if (frag.length() < MIN_TERM_LEN || isStopTerm(frag)) {
            return;
        }
        int len = frag.length();
        if (len == MIN_TERM_LEN) {
            if (!GENERIC_SUBTERMS.contains(frag)) {
                subTerms.add(new DomainTerm(frag, frag));
            }
            return;
        }
        if (len <= MAX_COMPOUND_LEN) {
            emitBoundedCompound(frag, compounds, subTerms);
            return;
        }
        emitLongPhraseCompounds(frag, compounds, subTerms);
    }

    private static void emitBoundedCompound(String compound, List<DomainTerm> compounds, List<DomainTerm> subTerms) {
        String group = compound;
        compounds.add(new DomainTerm(compound, group));
        addAbbreviationExpansion(compound, group, compounds);
        int len = compound.length();
        if (len == 4) {
            addInformativeTail(compound.substring(2), group, subTerms);
        } else if (len == 5) {
            String tail3 = compound.substring(2);
            if (!isStopTerm(tail3) && !GENERIC_SUBTERMS.contains(tail3)) {
                compounds.add(new DomainTerm(tail3, group));
            }
        } else if (len == 6) {
            String tail4 = compound.substring(2);
            if (!isStopTerm(tail4)) {
                compounds.add(new DomainTerm(tail4, group));
            }
            addInformativeTail(compound.substring(4), group, subTerms);
        }
    }

    private static void emitLongPhraseCompounds(String phrase, List<DomainTerm> compounds, List<DomainTerm> subTerms) {
        int len = phrase.length();
        String tail4 = phrase.substring(len - 4);
        String tailGroup = tail4;
        if (!isStopTerm(tail4)) {
            compounds.add(new DomainTerm(tail4, tailGroup));
            addAbbreviationExpansion(tail4, tailGroup, compounds);
        }
        addInformativeTail(phrase.substring(len - 2), tailGroup, subTerms);
        String head4 = phrase.substring(0, 4);
        if (!isStopTerm(head4) && !startsWithScopeChar(head4)) {
            compounds.add(new DomainTerm(head4, head4));
            addAbbreviationExpansion(head4, head4, compounds);
        }
    }

    private static void addAbbreviationExpansion(String compound, String group, List<DomainTerm> compounds) {
        if (compound.length() < 4) {
            return;
        }
        for (Map.Entry<String, String> entry : ABBREVIATION_PREFIXES.entrySet()) {
            String abbr = entry.getKey();
            if (compound.startsWith(abbr)) {
                String expanded = entry.getValue() + compound.substring(abbr.length());
                if (expanded.length() <= MAX_COMPOUND_LEN) {
                    compounds.add(new DomainTerm(expanded, group));
                }
                return;
            }
        }
    }

    private static void addInformativeTail(String tail, String group, List<DomainTerm> subTerms) {
        if (tail.length() >= MIN_TERM_LEN && !isStopTerm(tail) && !GENERIC_SUBTERMS.contains(tail)) {
            subTerms.add(new DomainTerm(tail, group));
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
        char first = text.charAt(0);
        return first == '全' || first == '本' || first == '跨';
    }

    private static boolean isStopTerm(String term) {
        return STOP_PHRASES.contains(term) || SCOPE_PREFIXES.contains(term);
    }

    private static void appendUnique(Map<String, DomainTerm> target, List<DomainTerm> source, int limit) {
        for (DomainTerm term : source) {
            if (target.size() >= limit) {
                return;
            }
            target.putIfAbsent(term.text(), term);
        }
    }
}
