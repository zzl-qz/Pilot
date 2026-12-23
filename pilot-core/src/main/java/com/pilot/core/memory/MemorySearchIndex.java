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

    private Map<String, Integer> computeNativeHybridBoosts(Path workspace, String scopeOrNull, String query,
            List<Entry> entries, MemoryType typeOrNull, int cap) {
        List<String> scopes = scopeOrNull != null && !scopeOrNull.isBlank()
                ? List.of(MemoryMarkdownCodec.validateScope(scopeOrNull))
                : List.of(MemoryStore.SCOPE_PROJECT, MemoryStore.SCOPE_USER);
        String filterTag = typeOrNull == null ? null : typeOrNull.wire();
        Map<String, Integer> boosts = new LinkedHashMap<>();
        int fetchCap = Math.max(cap * 2, DEFAULT_LIMIT);

        for (String scope : scopes) {
            Path indexDir = files.scopeDir(workspace, scope).resolve(SEARCH_INDEX_DIR);
            if (files.hasSymlinkUnderRoot(indexDir)) {
                continue;
            }
            if (!Files.isRegularFile(indexDir.resolve(scope).resolve("meta.json"), LinkOption.NOFOLLOW_LINKS)) {
                List<IndexDoc> seed = entries.stream()
                        .filter(entry -> scope.equals(entry.scope()))
                        .map(MemorySearchIndex::toIndexDoc)
                        .toList();
                if (!seed.isEmpty() && PilotNativeNlp.indexUpsert(indexDir, scope, seed).isEmpty()) {
                    return Map.of();
                }
            }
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

    private static Map<String, Integer> computeNativeBm25Boosts(String query, List<Entry> entries, int cap) {
        if (entries.isEmpty()) {
            return Map.of();
        }
        List<Bm25Doc> docs = new ArrayList<>(entries.size());
        for (Entry entry : entries) {
            String title = entry.slug() + " " + entry.title();
            String body = Copies.text(entry.description()) + "\n" + Copies.text(entry.body());
            docs.add(new Bm25Doc(entryKey(entry), title, body));
        }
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

    private static IndexDoc toIndexDoc(Entry entry) {
        String title = entry.slug() + " " + entry.title();
        String body = Copies.text(entry.description()) + "\n" + Copies.text(entry.body());
        String tags = entry.scope() + " " + entry.type();
        return new IndexDoc(entryKey(entry), title, body, tags, Copies.text(entry.updated()));
    }

    private static List<String> tokenizeQuery(String needle) {
        List<String> terms = new ArrayList<>();
        for (String piece : QUERY_SPLIT.split(needle)) {
            String term = piece.strip();
            if (!term.isEmpty() && !terms.contains(term)) {
                terms.add(term);
                if (terms.size() >= MAX_QUERY_TERMS) {
                    break;
                }
            }
        }
        return terms.isEmpty() ? List.of(needle) : terms;
    }

    private static int scoreEntry(Entry entry, String needle, List<String> terms) {
        String slug = lower(entry.slug());
        String title = lower(entry.title());
        String desc = lower(entry.description());
        String body = lower(entry.body());
        int score = 0;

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

    private static int scoreTerm(String term, String slug, String title, String desc, String body) {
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
        if (term.length() == 2) {
            if (matchesNearbyChars(title, term) || matchesNearbyChars(desc, term)) {
                return 8;
            }
            return matchesNearbyChars(body, term) ? 4 : 0;
        }
        if (term.length() >= 3) {
            int total = term.length() - 1;
            int hits = 0;
            for (int i = 0; i < total; i++) {
                String gram = term.substring(i, i + 2);
                if (title.contains(gram) || desc.contains(gram) || body.contains(gram)) {
                    hits++;
                }
            }
            if (hits * 2 >= total) {
                return 4 + hits * 2;
            }
        }
        return 0;
    }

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
            int limit = Math.min(field.length(), idx + 6);
            for (int j = idx + 1; j < limit; j++) {
                if (field.charAt(j) == second) {
                    return true;
                }
            }
            idx = field.indexOf(first, idx + 1);
        }
        return false;
    }

    private static String lower(String value) {
        return value == null ? "" : value.toLowerCase(Locale.ROOT);
    }
}
