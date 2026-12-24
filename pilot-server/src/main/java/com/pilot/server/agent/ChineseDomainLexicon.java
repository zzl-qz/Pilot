package com.pilot.server.agent;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 哪些词适合用来拆句、哪些缩写值得展开、哪些位置的中文更可能是界面文案或接口说明，都在这里判断。
 */
final class ChineseDomainLexicon {

    static final int MIN_TERM_LEN = 2; // 最小有效中文词长
    static final int MAX_COMPOUND_LEN = 6; // 复合领域词最大长度
    private static final int MAX_STOP_PHRASE_LEN = 4; // 最长停用短语长度
    private static final int MIN_PREAMBLE_HAN_CHARS = 4; // 冒号开场白最小汉字数
    private static final int MIN_BODY_HAN_CHARS = 6; // 冒号正文最小汉字数

    // 2–4 字高频非领域停用短语（指令、口语开场白、连接词、状态词、泛化工程名词），按最长优先切分
    static final Set<String> STOP_PHRASES = Set.of(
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

    // 领域词头部常见的 2–3 字范围限定前缀；后接 >=2 字主体时剥离
    static final List<String> SCOPE_PREFIXES =
        List.of("全公司", "全平台", "全系统", "全集团", "全链路", "全渠道", "本公司", "本部门", "跨部门", "跨公司", "按公司", "按部门");

    // 2 字高泛化后缀词：保留在复合词内，但不单独拆成 2 字子锚点
    static final Set<String> GENERIC_SUBTERMS = Set.of("账号", "邮箱", "管理", "中心", "服务", "列表", "详情", "记录", "状态",
        "类型", "名称", "时间", "日期", "数量", "金额", "公司", "部门", "平台", "渠道", "方式");

    // 无歧义企业中文简称到全称前缀的轻量扩展（与原复合词共享同一语义组，不重复计共现）
    static final Map<String, String> ABBREVIATION_PREFIXES =
        Map.of("社媒", "社交", "企微", "企业微信", "电销", "电话销售", "风控", "风险控制");

    // 中英混合短语中应忽略的纯英文虚词/通用动词前缀（避免抽出 to导出 / fix模板 等噪声）
    static final Set<String> MIXED_ASCII_STOP_WORDS = Set.of("to", "in", "on", "is", "at", "of", "by", "or",
        "an", "as", "if", "do", "no", "up", "it", "we", "he", "be", "the", "and", "for", "not", "fix", "add", "bug",
        "get", "set", "run", "new", "old", "all", "use", "has", "was", "are", "can", "may", "out", "try", "src", "app",
        "web", "dev", "com", "org", "net", "http", "https", "www", "typescript", "javascript");

    static final String HARD_SPLIT_CHARS = "的了在是有把被给让和与或也都很太请说看吗呢吧啊呀着地得就才又而但却没里"; // 单字硬切分虚词
    static final String LEADING_GLUE_CHARS = "各每某该此其再仍还已正将应须需按据由从向到对为以于"; // 首部可裁剪单字介词/限定词
    static final String TRAILING_GLUE_CHARS = "会能可要将已正不未后前时里中上下内外等处"; // 尾部可裁剪单字助词/方位词
    static final String CLAUSE_DELIMITERS = "\n\r。；;，,：:？！?!"; // 子句边界标点

    // Swagger / OpenAPI 注解关键字（带括号或空格边界以避开 @Target 等无关注解）
    private static final List<String> SWAGGER_MARKERS = List.of("@Tag(", "@Tag ", "@Operation(", "@Operation ",
        "@Schema(", "@Schema ", "@Api(", "@ApiOperation(", "@ApiModel(", "@ApiModelProperty(", "@Parameter(");
    private static final List<String> MYBATIS_MARKERS =
        List.of("<!--", "-->", "<mapper", "<select", "<insert", "<update", "<delete", "<sql", "<resultMap"); // MyBatis XML 标记
    private static final List<String> UI_LINE_MARKERS = List.of("label=", "title=", "placeholder=", "message:", "<p>",
        "<span>", "<button", "<label", "<h1", "<h2", "<h3", "message.info", "message.success", "message.warning",
        "message.error", "moduleText(", "toast(", "notification."); // 前端 UI 文案标签特征

    private ChineseDomainLexicon() {
    }

    /** 判定命中行或路径是否处于高信息密度结构化上下文（Swagger / Javadoc / MyBatis XML / i18n / UI / README）。 */
    static boolean isStructuralHit(String displayPath, String lineContent, boolean inDocComment) {
        String lowerPath = displayPath.toLowerCase(Locale.ROOT);
        // 翻译文件和项目说明里的文字本身就有意义，不必再看这一行的写法。
        if (isI18nOrUiPath(lowerPath) || isReadmeOrModuleFile(lowerPath)) {
            return true;
        }
        String trimmed = lineContent == null ? "" : lineContent.strip();
        if (trimmed.isEmpty()) {
            return false;
        }
        // 普通源码则看这行是不是文档、接口说明或页面展示的文字。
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

    static boolean isMixedTechPhrase(String text) {
        return !text.isEmpty() && isAsciiLetter(text.charAt(0));
    }

    static boolean isAsciiLetter(char ch) {
        return (ch >= 'A' && ch <= 'Z') || (ch >= 'a' && ch <= 'z');
    }

    static boolean isMixedBoundaryBlockChar(char ch) {
        return isAsciiLetter(ch) || (ch >= '0' && ch <= '9') || "_-./\\".indexOf(ch) >= 0;
    }

    static boolean isHan(char ch) {
        return Character.UnicodeScript.of(ch) == Character.UnicodeScript.HAN;
    }

    /** 优先匹配长词，免得先截走第一个字，留下半个无用词。 */
    static int matchStopLengthAt(String span, int index) {
        int maxLen = Math.min(MAX_STOP_PHRASE_LEN, span.length() - index);
        for (int len = maxLen; len >= MIN_TERM_LEN; len--) {
            if (STOP_PHRASES.contains(span.substring(index, index + len))) {
                return len;
            }
        }
        return HARD_SPLIT_CHARS.indexOf(span.charAt(index)) >= 0 ? 1 : 0;
    }

    /** 去掉范围描述后至少要留下一个能搜索的词。 */
    static String stripScopePrefix(String raw) {
        for (String prefix : SCOPE_PREFIXES) {
            if (raw.startsWith(prefix) && raw.length() - prefix.length() >= MIN_TERM_LEN) {
                return raw.substring(prefix.length());
            }
        }
        return raw;
    }

    /** 只修剪两头的连接字，词里面的字保留原样。 */
    static String trimGlueChars(String text) {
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

    static boolean startsWithScopeChar(String text) {
        return text.charAt(0) == '全' || text.charAt(0) == '本' || text.charAt(0) == '跨';
    }

    static boolean startsWithGenericSubterm(String text) {
        return text.length() >= MIN_TERM_LEN && GENERIC_SUBTERMS.contains(text.substring(0, MIN_TERM_LEN));
    }

    /** 定位分点列表或“开场白：具体需求”冒号之后的正文起点；平铺单句返回最大值。 */
    static int findBodyClauseStart(String text) {
        // 先数整段的汉字，后面才能判断冒号两边的文字够不够长。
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
            // 编号可以直接提示正文开始，冒号还要排除过短的说明。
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

    /** 用常见套话和连接词把句子分段，只留下够长的片段。 */
    static List<String> splitSpanByStopWords(String span) {
        List<String> fragments = new ArrayList<>();
        int start = 0;
        int i = 0;
        while (i < span.length()) {
            int stopLen = matchStopLengthAt(span, i);
            if (stopLen <= 0) {
                i++;
                continue;
            }
            // 一次跳过整个分隔词，下一段从它后面开始。
            if (i - start >= MIN_TERM_LEN) fragments.add(span.substring(start, i));
            i += stopLen;
            start = i;
        }
        // 最后一段后面不一定还有分隔词。
        if (span.length() - start >= MIN_TERM_LEN) {
            fragments.add(span.substring(start));
        }
        return fragments;
    }

    /** 识别正文前的列表编号，避免把夹在标识符里的数字也当成分段。 */
    private static boolean isEnumerationMarkerAt(String text, int index) {
        char ch = text.charAt(index);
        if (ch == '①' || ch == '②' || ch == '③') {
            return true;
        }
        // 带圈序号可以直接识别，普通数字要看前面是否有明显的分隔。
        if (index > 0 && !isEnumerationBoundary(text.charAt(index - 1))) return false;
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

    private static boolean isEnumerationBoundary(char ch) {
        return Character.isWhitespace(ch) || CLAUSE_DELIMITERS.indexOf(ch) >= 0;
    }

    static boolean isStopTerm(String term) {
        return STOP_PHRASES.contains(term) || SCOPE_PREFIXES.contains(term);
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
}
