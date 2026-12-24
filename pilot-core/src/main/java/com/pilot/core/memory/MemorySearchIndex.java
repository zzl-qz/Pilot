package com.pilot.core.memory;

import com.pilot.core.memory.MemoryStore.Entry;
import com.pilot.core.nativebridge.PilotNativeLibrary;
import com.pilot.core.nativebridge.PilotNativeNlp;
import com.pilot.core.nativebridge.PilotNativeNlp.Bm25Doc;
import com.pilot.core.nativebridge.PilotNativeNlp.Bm25Hit;
import com.pilot.core.nativebridge.PilotNativeNlp.HybridHit;
import com.pilot.core.nativebridge.PilotNativeNlp.IndexDoc;
import com.pilot.kit.util.Copies;
import lombok.Getter;

import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * 记忆检索打分与本地原生索引同步协作者
 * <p>
 * 结合多词中英文词法权重、中文简称近邻匹配、2-gram 召回以及原生 Tantivy 混合检索/BM25 加权排序。
 */
class MemorySearchIndex {

    private static final String SEARCH_INDEX_DIR = ".search-index"; // 作用域内原生索引子目录
    private static final int DEFAULT_LIMIT = 20; // 默认返回条数
    private static final int MAX_LIMIT = 50; // 单次检索最大返回条数
    private static final int MAX_QUERY_TERMS = 12; // 单次查询最多保留的分词数
    private static final Pattern QUERY_SPLIT = Pattern.compile("[\\s,，。、;；:：/\\\\|()\\[\\]{}\"']+");

    private final MemoryFileSupport files; // 路径定位与符号链接守卫

    /**
     * 带综合相关性分数的记忆候选项
     */
    @Getter
    private static class ScoredEntry {
        private final Entry entry; // 候选记忆条目
        private final int score; // 词法分与原生加权总分

        ScoredEntry(Entry entry, int score) {
            this.entry = entry;
            this.score = score;
        }
    }

    MemorySearchIndex(MemoryFileSupport files) {
        this.files = files;
    }

    /**
     * 过滤并按相关性对候选记忆条目打分排序
     */
    List<Entry> search(Path workspace, String scopeOrNull, String query, MemoryType typeOrNull, int limit,
            List<Entry> candidates) {
        String needle = Copies.trimmed(query).toLowerCase(Locale.ROOT);
        int cap = Math.max(1, Math.min(limit <= 0 ? DEFAULT_LIMIT : limit, MAX_LIMIT));
        List<Entry> typed = candidates.stream()
                .filter(entry -> typeOrNull == null || typeOrNull.wire().equals(entry.type()))
                .toList();
        if (needle.isEmpty()) {
            return typed.stream().limit(cap).toList();
        }

        // 1. 拆分检索词并按需计算原生混合/BM25 相关性加权
        List<String> terms = tokenizeQuery(needle);
        Map<String, Integer> nativeBoosts = computeNativeSearchBoosts(workspace, scopeOrNull, needle, typed,
                typeOrNull, cap);

        // 2. 合并词法分与原生加权分，按分数降序、项目优先、更新时间降序输出
        return typed.stream()
                .map(entry -> new ScoredEntry(entry,
                        scoreEntry(entry, needle, terms) + nativeBoosts.getOrDefault(entryKey(entry), 0)))
                .filter(item -> item.getScore() > 0)
                .sorted(Comparator.comparingInt(ScoredEntry::getScore).reversed()
                        .thenComparing(item -> MemoryStore.SCOPE_PROJECT.equals(item.getEntry().scope()) ? 0 : 1)
                        .thenComparing(item -> item.getEntry().updated(), Comparator.reverseOrder()))
                .limit(cap)
                .map(ScoredEntry::getEntry)
                .toList();
    }

    /**
     * 将新增或更新的记忆条目同步写入原生搜索索引
     */
    void syncUpsert(Path scopeDir, String scope, Entry entry) {
        Path indexDir = scopeDir.resolve(SEARCH_INDEX_DIR);
        if (!PilotNativeLibrary.isAvailable() || files.hasSymlinkUnderRoot(indexDir)) {
            return;
        }
        PilotNativeNlp.indexUpsert(indexDir, scope, List.of(toIndexDoc(entry)));
    }

    /**
     * 从原生搜索索引删除指定记忆文档
     */
    void syncDelete(Path scopeDir, String scope, String docId) {
        Path indexDir = scopeDir.resolve(SEARCH_INDEX_DIR);
        if (!PilotNativeLibrary.isAvailable() || files.hasSymlinkUnderRoot(indexDir)) {
            return;
        }
        PilotNativeNlp.indexDelete(indexDir, scope, List.of(docId));
    }

    // 优先调原生 Tantivy 混合检索算相关性加权分，不可用或无命中时退回原生 BM25
    private Map<String, Integer> computeNativeSearchBoosts(Path workspace, String scopeOrNull, String query,
            List<Entry> entries, MemoryType typeOrNull, int cap) {
        if (entries.isEmpty() || !PilotNativeLibrary.isAvailable()) {
            return Map.of();
        }
        Map<String, Integer> hybrid = computeNativeHybridBoosts(workspace, scopeOrNull, query, entries, typeOrNull, cap);
        if (!hybrid.isEmpty()) {
            return hybrid;
        }
        return computeNativeBm25Boosts(query, entries, cap);
    }

    // 遍历目标作用域的原生混合索引并把浮点分放大为整型加权，任一作用域建索引失败则整体放弃混合路径
    private Map<String, Integer> computeNativeHybridBoosts(Path workspace, String scopeOrNull, String query,
            List<Entry> entries, MemoryType typeOrNull, int cap) {
        // 1. 决定要搜的作用域（未指定时项目记忆 + 用户记忆一起查）
        List<String> scopes = scopeOrNull != null && !scopeOrNull.isBlank()
                ? List.of(MemoryMarkdownCodec.validateScope(scopeOrNull))
                : List.of(MemoryStore.SCOPE_PROJECT, MemoryStore.SCOPE_USER);
        String filterTag = typeOrNull == null ? null : typeOrNull.wire();
        Map<String, Integer> boosts = new LinkedHashMap<>();
        int fetchCap = Math.max(cap * 2, DEFAULT_LIMIT);

        // 2. 逐作用域懒初始化索引并汇总命中分（放大 40 倍与词法打分对齐量级）
        for (String scope : scopes) {
            Path indexDir = files.scopeDir(workspace, scope).resolve(SEARCH_INDEX_DIR);
            if (files.hasSymlinkUnderRoot(indexDir)) {
                continue;
            }
            if (!ensureNativeIndexSeeded(indexDir, scope, entries)) return Map.of();
            Optional<List<HybridHit>> searched = PilotNativeNlp.hybridSearch(indexDir, scope, query, fetchCap, filterTag);
            if (searched.isEmpty()) {
                return Map.of();
            }
            for (HybridHit hit : searched.get()) {
                int scaled = Math.max(1, (int) Math.round(hit.score() * 40.0));
                boosts.merge(hit.id(), scaled, Math::max);
            }
        }
        return boosts;
    }

    // 首次搜索某作用域时如果还没建 meta.json，就把现有条目全量灌进原生索引
    private static boolean ensureNativeIndexSeeded(Path indexDir, String scope, List<Entry> entries) {
        if (Files.isRegularFile(indexDir.resolve(scope).resolve("meta.json"), LinkOption.NOFOLLOW_LINKS)) {
            return true;
        }
        List<IndexDoc> seed = entries.stream()
                .filter(entry -> scope.equals(entry.scope()))
                .map(MemorySearchIndex::toIndexDoc)
                .toList();
        return seed.isEmpty() || !PilotNativeNlp.indexUpsert(indexDir, scope, seed).isEmpty();
    }

    // 混合索引不可用时的降级打分：把候选条目直接送进无状态原生 BM25 排序器
    private static Map<String, Integer> computeNativeBm25Boosts(String query, List<Entry> entries, int cap) {
        if (entries.isEmpty()) {
            return Map.of();
        }

        // 1. 组装内存文档列表，把 slug+标题放标题域，描述+正文放正文域
        List<Bm25Doc> docs = new ArrayList<>(entries.size());
        for (Entry entry : entries) {
            String title = entry.slug() + " " + entry.title();
            String body = Copies.text(entry.description()) + "\n" + Copies.text(entry.body());
            docs.add(new Bm25Doc(entryKey(entry), title, body));
        }

        // 2. 调原生 BM25 排序，把结果分值放大 8 倍后返回
        Optional<List<Bm25Hit>> ranked = PilotNativeNlp.bm25Rank(query, docs, Math.max(cap * 2, DEFAULT_LIMIT));
        if (ranked.isEmpty() || ranked.get().isEmpty()) {
            return Map.of();
        }
        Map<String, Integer> boosts = new LinkedHashMap<>();
        for (Bm25Hit hit : ranked.get()) {
            int scaled = Math.max(1, (int) Math.round(hit.score() * 8.0));
            boosts.put(hit.id(), scaled);
        }
        return boosts;
    }

    private static String entryKey(Entry entry) {
        return entry.scope() + ":" + entry.slug();
    }

    // 把记忆条目打包成原生搜索索引文档格式
    private static IndexDoc toIndexDoc(Entry entry) {
        String title = entry.slug() + " " + entry.title();
        String body = Copies.text(entry.description()) + "\n" + Copies.text(entry.body());
        String tags = entry.scope() + " " + entry.type();
        return new IndexDoc(entryKey(entry), title, body, tags, Copies.text(entry.updated()));
    }

    // 按空白与中英文标点拆分查询词并去重，最多留 12 个词防长查询拖慢打分
    private static List<String> tokenizeQuery(String needle) {
        List<String> terms = new ArrayList<>();
        for (String piece : QUERY_SPLIT.split(needle)) {
            String term = piece.strip();
            if (term.isEmpty() || terms.contains(term)) continue;
            terms.add(term);
            if (terms.size() >= MAX_QUERY_TERMS) break;
        }
        return terms.isEmpty() ? List.of(needle) : terms;
    }

    // 计算单条记忆的本地词法总分：整句命中权重最高，再累加各分词得分，多词全中额外奖励
    private static int scoreEntry(Entry entry, String needle, List<String> terms) {
        String slug = lower(entry.slug());
        String title = lower(entry.title());
        String desc = lower(entry.description());
        String body = lower(entry.body());
        int score = 0;

        // 1. 整串精确/包含匹配：按 slug > 标题 > 描述 > 正文递减给分
        if (slug.equals(needle)) {
            score += 100;
        }
        if (slug.contains(needle)) {
            score += 40;
        }
        if (title.contains(needle)) {
            score += 30;
        }
        if (desc.contains(needle)) {
            score += 20;
        }
        if (body.contains(needle)) {
            score += 10;
        }

        // 2. 逐词打分，多个查询词全部命中的条目额外加 25 分拉开区分度
        int matchedTerms = 0;
        for (String term : terms) {
            int termScore = scoreTerm(term, slug, title, desc, body);
            if (termScore > 0) {
                matchedTerms++;
                score += termScore;
            }
        }
        if (matchedTerms == terms.size() && terms.size() > 1) {
            score += 25;
        }
        return score;
    }

    // 计算单个分词的相关性分：先做直接包含匹配，未命中且为纯汉字时降级到简称近邻或 2-gram 召回
    private static int scoreTerm(String term, String slug, String title, String desc, String body) {
        // 1. 常规子串包含打分
        int score = 0;
        if (slug.contains(term)) {
            score += 20;
        }
        if (title.contains(term)) {
            score += 15;
        }
        if (desc.contains(term)) {
            score += 10;
        }
        if (body.contains(term)) {
            score += 5;
        }
        if (score > 0) {
            return score;
        }
        if (!isCjk(term)) {
            return 0;
        }

        // 2. 2 字纯中文词尝试近邻匹配（例如“单测”命中“单元测试”）
        if (term.length() == 2) {
            if (matchesNearbyChars(title, term) || matchesNearbyChars(desc, term)) {
                return 8;
            }
            return matchesNearbyChars(body, term) ? 4 : 0;
        }

        // 3. 3 字及以上中文词走 2-gram 召回，至少命中一半切片才给分，防止无意义单字偶合
        if (term.length() < 3) return 0;
        int total = term.length() - 1;
        int hits = 0;
        for (int i = 0; i < total; i++) {
            String gram = term.substring(i, i + 2);
            if (title.contains(gram) || desc.contains(gram) || body.contains(gram)) hits++;
        }
        return hits * 2 >= total ? 4 + hits * 2 : 0;
    }

    // 判断词条是否全部由汉字组成（只有纯汉字才走简称近邻和 2-gram 模糊召回）
    private static boolean isCjk(String text) {
        if (text.isEmpty()) {
            return false;
        }
        for (int i = 0; i < text.length(); i++) {
            if (Character.UnicodeScript.of(text.charAt(i)) != Character.UnicodeScript.HAN) {
                return false;
            }
        }
        return true;
    }

    // 2 字中文简称（如「单测」匹配「单元测试」）：两字按序出现且间隔不超过 4 个字符
    private static boolean matchesNearbyChars(String field, String twoChars) {
        char first = twoChars.charAt(0);
        char second = twoChars.charAt(1);
        int idx = field.indexOf(first);
        while (idx >= 0) {
            int hit = field.indexOf(second, idx + 1);
            if (hit >= 0 && hit < Math.min(field.length(), idx + 6)) return true;
            idx = field.indexOf(first, idx + 1);
        }
        return false;
    }

    private static String lower(String value) {
        return value == null ? "" : value.toLowerCase(Locale.ROOT);
    }
}
