package com.pilot.server.memory;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Supplier;
import java.util.regex.Pattern;

import com.pilot.core.memory.MemoryStore;
import com.pilot.server.memory.MemoryIndexStore.EpisodicMemory;
import com.pilot.server.memory.MemoryIndexStore.MemoryHit;

/**
 * 记忆检索分词、词法打分、新近度衰减与联合排序工具：
 * 为 {@link MemoryIndexStore} 提供 SQLite 提炼记忆与外置 Markdown 记忆的统一检索打分、淘汰保留分与文本裁剪能力。
 */
final class MemorySearchRanker {

    private static final int DEFAULT_LIMIT = 5; // 默认检索返回条数
    private static final int MAX_LIMIT = 20; // 单次检索最大返回条数
    private static final int MAX_QUERY_TOKENS = 24; // 查询分词上限，控制长句打分开销
    private static final int MAX_MARKDOWN_CONTENT_CHARS = 600; // 外置 Markdown 命中正文裁剪上限
    private static final int MIN_LEXICAL_THRESHOLD = 3; // 有查询词时的最低词法命中分
    private static final int MAX_PITFALL_BONUS = 4; // 踩坑类型加分上限
    private static final int MAX_OCCURRENCE_BONUS = 4; // 重复出现次数加分上限
    private static final int MARKDOWN_BASE_BONUS = 2; // 外置人工审阅 Markdown 记忆基础加权

    private static final Pattern QUERY_SPLIT = Pattern.compile("[^\\p{IsAlphabetic}\\p{IsDigit}\\p{IsHan}_.-]+"); // 查询切词分隔符
    private static final Pattern WHITESPACE = Pattern.compile("\\s+"); // 空白压缩正则

    private static final Set<String> STOP_WORDS = Set.of("请帮", "帮我", "一下", "修复", "问题", "修改", "调整", "看看", "检查", "实现",
        "功能", "代码", "文件", "按钮", "页面", "这个", "那个", "我们", "需要", "可以", "应该", "处理", "一下吧", "怎么", "什么", "为什么", "进行", "一个",
        "现在", "当前", "已经", "没有", "以及", "相关", "the", "and", "for", "with", "this", "that", "from", "into", "help",
        "please", "fix", "bug", "issue", "code", "file", "update", "change", "check", "button", "page");
    private static final String CJK_FILLER_CHARS = "的了着过是在有把被给让帮请这那个一下么吗呢啊吧呀哦就也都还又并和与或而";

    private MemorySearchRanker() {
    }

    /** 联合检索 SQLite 提炼记忆与外置 Markdown 记忆主题，按词法相关性、踩坑权重与新近度降序返回。 */
    static List<MemoryHit> search(Supplier<List<EpisodicMemory>> episodicLoader, Path workspace,
        MemoryStore markdownStore, String query, int limit, Instant now) {
        int cap = limit <= 0 ? DEFAULT_LIMIT : Math.min(limit, MAX_LIMIT);
        Instant clock = now == null ? Instant.now() : now;
        boolean hasQuery = query != null && !query.isBlank();
        List<String> terms = tokenizeQuery(query);
        if (hasQuery && terms.isEmpty()) {
            // 全停用词或泛化问句直接短路返回空，避免无差别误召回与冗余磁盘读取
            return List.of();
        }
        int minLexical = hasQuery ? MIN_LEXICAL_THRESHOLD : 0;
        List<MemoryHit> hits = new ArrayList<>();

        // 1. 检索并打分 SQLite 提炼记忆
        List<EpisodicMemory> episodic = episodicLoader == null ? List.of() : episodicLoader.get();
        appendEpisodicHits(episodic, terms, hasQuery, minLexical, clock, hits);

        // 2. 联合检索外置 Markdown 项目记忆与用户记忆
        if (markdownStore != null && workspace != null) {
            List<MemoryStore.Entry> entries = new ArrayList<>();
            entries.addAll(markdownStore.listEntries(workspace, MemoryStore.SCOPE_PROJECT));
            entries.addAll(markdownStore.listEntries(workspace, MemoryStore.SCOPE_USER));
            appendMarkdownHits(entries, terms, hasQuery, minLexical, clock, hits);
        }

        // 3. 按综合得分降序、更新时间降序截断返回
        hits.sort(Comparator.comparingInt(MemoryHit::score).reversed().thenComparing(MemoryHit::updatedAt,
            Comparator.reverseOrder()));
        return hits.size() <= cap ? List.copyOf(hits) : List.copyOf(hits.subList(0, cap));
    }

    /** 计算记忆淘汰保留分：综合新近度、出现次数及踩坑/决策重要度，越低越先淘汰。 */
    static int retentionScore(EpisodicMemory mem, Instant now) {
        int score = recencyAdjustment(mem.updatedAt(), now);
        score += Math.min(MAX_OCCURRENCE_BONUS, Math.max(0, mem.occurrences() - 1));
        if (MemoryIndexStore.TYPE_PITFALL.equals(mem.kind()) || MemoryIndexStore.TYPE_DECISION.equals(mem.kind())) {
            score += 2;
        }
        return score;
    }

    /** 按新近度调整记忆排序分：7 天内加权，30 天以上逐步衰减，防止陈旧经验压过近期事实。 */
    static int recencyAdjustment(Instant updatedAt, Instant now) {
        if (updatedAt == null || now == null) {
            return 0;
        }
        // 时钟有偏差时把未来时间当今天，避免算出负的天数。
        long ageDays = Math.max(0L, Duration.between(updatedAt, now).toDays());
        if (ageDays <= 7L) {
            return 3;
        }
        if (ageDays <= 30L) {
            return 1;
        }
        if (ageDays <= 90L) {
            return -2;
        }
        return -5;
    }

    /** 对查询文本进行中英文混合切词与中文二元切分，过滤停用词和虚词。 */
    static List<String> tokenizeQuery(String query) {
        if (query == null || query.isBlank()) return List.of();
        String lower = query.strip().toLowerCase(Locale.ROOT);
        LinkedHashSet<String> tokens = new LinkedHashSet<>();
        for (String part : QUERY_SPLIT.split(lower)) {
            if (part.length() < 2) continue;
            if (containsCjk(part)) {
                appendCjkTokens(part, tokens);
                continue;
            }
            if (!isStopTerm(part)) tokens.add(part);
        }
        return List.copyOf(tokens);
    }

    /** 中文通常不靠空格分词，短词整体保留，长句再按相邻两个字找匹配。 */
    private static void appendCjkTokens(String part, LinkedHashSet<String> tokens) {
        if (part.length() <= 4 && !isStopTerm(part)) tokens.add(part);
        if (part.length() < 3) return;
        for (int i = 0; i + 2 <= part.length() && tokens.size() < MAX_QUERY_TOKENS; i++) {
            String bigram = part.substring(i, i + 2);
            if (!isStopTerm(bigram)) tokens.add(bigram);
        }
    }

    /** 压缩空白并按字符上限安全裁剪文本。 */
    static String clip(String text, int max) {
        if (text == null) {
            return "";
        }
        String clean = WHITESPACE.matcher(text.strip()).replaceAll(" ");
        return clean.length() <= max ? clean : clean.substring(0, max) + "…";
    }

    /** 有查询词时先看内容是否相关，再按时间、踩坑经历和出现次数调分。 */
    private static void appendEpisodicHits(List<EpisodicMemory> memories, List<String> terms, boolean hasQuery,
        int minLexical, Instant clock, List<MemoryHit> hits) {
        for (EpisodicMemory mem : memories) {
            int lexical = score(mem.title() + "\n" + mem.content() + "\n" + String.join(" ", mem.tags()), terms);
            if (hasQuery && lexical < minLexical) {
                continue;
            }
            int total = lexical + recencyAdjustment(mem.updatedAt(), clock);
            if (MemoryIndexStore.TYPE_PITFALL.equals(mem.kind())) {
                // 踩坑加权受词法相关性封顶，避免弱命中旧踩坑压过高相关的新鲜决策或规则
                total += !hasQuery ? MAX_PITFALL_BONUS : Math.min(MAX_PITFALL_BONUS, lexical);
            }
            total += Math.min(MAX_OCCURRENCE_BONUS, Math.max(0, mem.occurrences() - 1));
            int bounded = hasQuery ? Math.max(1, total) : total;
            hits.add(new MemoryHit(mem.id(), "episodic", mem.kind(), mem.title(), mem.content(),
                mem.updatedAt().toString(), bounded));
        }
    }

    /** Markdown 记忆用全文参与匹配，展示时才截短正文。 */
    private static void appendMarkdownHits(List<MemoryStore.Entry> entries, List<String> terms, boolean hasQuery,
        int minLexical, Instant clock, List<MemoryHit> hits) {
        for (MemoryStore.Entry entry : entries) {
            int lexical = score(entry.title() + "\n" + entry.description() + "\n" + entry.body(), terms);
            if (hasQuery && lexical < minLexical) {
                continue;
            }
            int total = lexical + MARKDOWN_BASE_BONUS + recencyAdjustment(parseUpdatedTimestamp(entry.updated()), clock);
            int bounded = hasQuery ? Math.max(1, total) : total;
            hits.add(new MemoryHit(entry.slug(), "markdown:" + entry.scope(), entry.type(), entry.title(),
                clip(entry.body(), MAX_MARKDOWN_CONTENT_CHARS), entry.updated(), bounded));
        }
    }

    /** 同时认完整时间和只写了年月日的旧记录。 */
    private static Instant parseUpdatedTimestamp(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String text = raw.strip();
        try {
            return Instant.parse(text);
        } catch (DateTimeParseException ignored) {
            // 只有日期时统一按 UTC 零点算，换台机器不会因为时区改变排序。
            try {
                return LocalDate.parse(text).atStartOfDay(ZoneOffset.UTC).toInstant();
            } catch (DateTimeParseException ignoredDate) {
                return null;
            }
        }
    }

    /** 去掉太短的词和常见语气词，免得几乎每条记忆都能匹配。 */
    private static boolean isStopTerm(String term) {
        if (term == null || term.length() < 2 || STOP_WORDS.contains(term)) return true;
        if (!containsCjk(term)) return false;
        for (int i = 0; i < term.length(); i++) {
            if (CJK_FILLER_CHARS.indexOf(term.charAt(i)) >= 0) return true;
        }
        return false;
    }

    /** 同一个词出现很多次也只记一次，较长的词命中时多加一点分。 */
    private static int score(String haystack, List<String> terms) {
        if (terms.isEmpty()) {
            return 1;
        }
        String lower = haystack == null ? "" : haystack.toLowerCase(Locale.ROOT);
        int total = 0;
        for (String term : terms) {
            if (lower.contains(term)) {
                total += term.length() >= 4 ? 5 : 3;
            }
        }
        return total;
    }

    private static boolean containsCjk(String text) {
        for (int i = 0; i < text.length(); i++) {
            if (Character.UnicodeScript.of(text.charAt(i)) == Character.UnicodeScript.HAN) {
                return true;
            }
        }
        return false;
    }
}
