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
import java.util.Optional;
import java.util.Set;

import org.springframework.stereotype.Service;

import com.pilot.core.memory.MemoryStore;
import com.pilot.core.util.Sha256;
import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;
import com.pilot.server.store.AutomationStore;

import tools.jackson.databind.ObjectMapper;

import lombok.extern.slf4j.Slf4j;

/**
 * 持久化可搜索记忆索引仓库：把会话结束自动提炼的发现、决策、踩坑记录与跨会话重复流程模式
 * 统一持久化到 SQLite（{@link AutomationStore}），并与外置 Markdown 记忆库联合检索排序。
 */
@Service
@Slf4j
public class MemoryIndexStore {
    private static final String MEMORY_KIND = "episodic-memory";
    private static final String WORKFLOW_KIND = "workflow-pattern";
    private static final String LEGACY_MEMORY_PREFIX = "mem_";
    private static final int MAX_WORKFLOW_COMMANDS = 8;
    private static final int MAX_WORKFLOW_GOALS = 5;
    private static final int MAX_WORKFLOW_PITFALLS = 10;
    private static final int MAX_CONFLICT_RETRIES = 3;
    private static final long RETRY_BACKOFF_MS = 15L;
    public static final int MAX_MEMORIES_PER_PROJECT = 200;
    private static final int MIN_LEXICAL_THRESHOLD = 3;
    private static final Set<String> STOP_WORDS = Set.of("请帮", "帮我", "一下", "修复", "问题", "修改", "调整", "看看", "检查", "实现",
        "功能", "代码", "文件", "按钮", "页面", "这个", "那个", "我们", "需要", "可以", "应该", "处理", "一下吧", "怎么", "什么", "为什么", "进行", "一个",
        "现在", "当前", "已经", "没有", "以及", "相关", "the", "and", "for", "with", "this", "that", "from", "into", "help",
        "please", "fix", "bug", "issue", "code", "file", "update", "change", "check", "button", "page");
    private static final String CJK_FILLER_CHARS = "的了着过是在有把被给让帮请这那个一下么吗呢啊吧呀哦就也都还又并和与或而";

    public static final String TYPE_FINDING = "finding";
    public static final String TYPE_DECISION = "decision";
    public static final String TYPE_PITFALL = "pitfall";

    public record EpisodicMemory(String id, String projectKey, String sessionId, String kind, String title,
        String content, List<String> tags, int occurrences, Instant updatedAt) {
        public EpisodicMemory {
            kind = kind == null || kind.isBlank() ? TYPE_FINDING : kind.strip().toLowerCase(Locale.ROOT);
            title = Copies.trimmed(title);
            content = Copies.trimmed(content);
            tags = Copies.list(tags);
            occurrences = Math.max(1, occurrences);
            updatedAt = updatedAt == null ? Instant.now() : updatedAt;
        }
    }

    public record WorkflowPattern(String id, String projectKey, String fingerprint, String slug, String title,
        List<String> toolSequence, List<String> sampleCommands, List<String> sampleGoals, List<String> sessionIds,
        List<String> pitfalls, String skillPath, Instant updatedAt) {
        public WorkflowPattern {
            toolSequence = Copies.list(toolSequence);
            sampleCommands = Copies.list(sampleCommands);
            sampleGoals = Copies.list(sampleGoals);
            sessionIds = Copies.list(sessionIds);
            pitfalls = Copies.list(pitfalls);
            skillPath = Copies.trimmed(skillPath);
            updatedAt = updatedAt == null ? Instant.now() : updatedAt;
        }
    }

    public record MemoryHit(String id, String source, String kind, String title, String content, String updatedAt,
        int score) {
    }

    private final AutomationStore store;
    private final ObjectMapper mapper;

    public MemoryIndexStore(AutomationStore store, ObjectMapper mapper) {
        this.store = Checks.isNotNull(store, () -> new IllegalArgumentException("AutomationStore 不能为空"));
        this.mapper = Checks.isNotNull(mapper, () -> new IllegalArgumentException("ObjectMapper 不能为空"));
    }

    /** 幂等写入或累计一条提炼记忆（同项目同标题/内容指纹自动去重并递增出现次数，写冲突自动退避重试）。 */
    public EpisodicMemory upsertMemory(Path workspace, String sessionId, String kind, String title, String content,
        List<String> tags) {
        String projectKey = MemoryStore.projectKey(workspace);
        String normalizedKind = kind == null || kind.isBlank() ? TYPE_FINDING : kind.strip().toLowerCase(Locale.ROOT);
        String cleanTitle = clip(title, 120);
        String cleanContent = clip(content, 1_200);
        String suffix = memorySuffix(projectKey, normalizedKind, cleanTitle);
        String prefixedId = projectKey + ":" + suffix;

        for (int attempt = 0; attempt <= MAX_CONFLICT_RETRIES; attempt++) {
            Optional<AutomationStore.Document> existingDoc = store.get(MEMORY_KIND, prefixedId);
            Optional<AutomationStore.Document> legacyDoc =
                existingDoc.isEmpty() ? findLegacyMemory(projectKey, suffix) : Optional.empty();
            long version = existingDoc.map(AutomationStore.Document::version).orElse(0L);
            EpisodicMemory previous =
                existingDoc.map(this::readMemory).orElseGet(() -> legacyDoc.map(this::readMemory).orElse(null));
            int occurrences = previous == null ? 1 : previous.occurrences() + 1;
            EpisodicMemory next = new EpisodicMemory(prefixedId, projectKey, Copies.trimmed(sessionId), normalizedKind,
                cleanTitle, cleanContent, tags, occurrences, Instant.now());
            if (store.put(MEMORY_KIND, prefixedId, version, mapper.writeValueAsString(next))) {
                cleanupLegacyMemory(legacyDoc);
                if (previous == null) {
                    evictExcessMemories(workspace, prefixedId);
                }
                return next;
            }
            backoffOrFail(MEMORY_KIND, prefixedId, attempt);
        }
        throw new IllegalStateException("记忆索引并发更新冲突：" + prefixedId);
    }

    public List<EpisodicMemory> listMemories(Path workspace) {
        String projectKey = MemoryStore.projectKey(workspace);
        String prefix = projectKey + ":";
        List<EpisodicMemory> out = new ArrayList<>();
        LinkedHashSet<String> seenSuffixes = new LinkedHashSet<>();
        for (AutomationStore.Document doc : store.list(MEMORY_KIND, prefix)) {
            EpisodicMemory parsed = readMemory(doc);
            if (parsed != null && projectKey.equals(parsed.projectKey())) {
                out.add(parsed);
                seenSuffixes.add(stripProjectPrefix(doc.id(), prefix));
            }
        }
        // 兼容历史未加 projectKey 前缀的 episodic 记忆，避免升级后旧记录丢失
        for (AutomationStore.Document doc : store.list(MEMORY_KIND, LEGACY_MEMORY_PREFIX)) {
            if (seenSuffixes.contains(doc.id())) {
                continue;
            }
            EpisodicMemory parsed = readMemory(doc);
            if (parsed != null && projectKey.equals(parsed.projectKey())) {
                out.add(parsed);
            }
        }
        out.sort(Comparator.comparing(EpisodicMemory::updatedAt).reversed());
        return List.copyOf(out);
    }

    /** 按工作区隔离删除一条自动提炼记忆（兼容带 projectKey 前缀与历史无前缀 ID），冲突时自动重试。 */
    public boolean deleteMemory(Path workspace, String memoryId) {
        String cleanId = Checks.isNotBlank(memoryId, () -> new IllegalArgumentException("记忆 id 不能为空")).strip();
        String projectKey = MemoryStore.projectKey(workspace);
        for (int attempt = 0; attempt <= MAX_CONFLICT_RETRIES; attempt++) {
            Optional<AutomationStore.Document> target = findScopedMemory(projectKey, cleanId);
            if (target.isEmpty()) {
                return false;
            }
            AutomationStore.Document doc = target.get();
            if (store.delete(MEMORY_KIND, doc.id(), doc.version())) {
                return true;
            }
            backoffOrFail(MEMORY_KIND, doc.id(), attempt);
        }
        throw new IllegalStateException("记忆索引并发删除冲突：" + cleanId);
    }

    public record WorkflowObservation(String fingerprint, String slug, String title, List<String> toolSequence,
        List<String> commands, String goal, String sessionId, List<String> pitfalls) {
        public WorkflowObservation {
            toolSequence = Copies.list(toolSequence);
            commands = Copies.list(commands);
            pitfalls = Copies.list(pitfalls);
        }

        public WorkflowObservation(String fingerprint, String slug, String title, List<String> toolSequence,
            List<String> commands, String goal, String sessionId) {
            this(fingerprint, slug, title, toolSequence, commands, goal, sessionId, List.of());
        }
    }

    public WorkflowPattern upsertWorkflow(Path workspace, WorkflowObservation observation) {
        String projectKey = MemoryStore.projectKey(workspace);
        String id = "wf_" + Sha256.hex(projectKey + "\0" + observation.fingerprint()).substring(0, 20);
        for (int attempt = 0; attempt <= MAX_CONFLICT_RETRIES; attempt++) {
            Optional<AutomationStore.Document> existingDoc = store.get(WORKFLOW_KIND, id);
            long version = existingDoc.map(AutomationStore.Document::version).orElse(0L);
            WorkflowPattern existing = existingDoc.map(this::readWorkflow).orElse(null);
            WorkflowPattern next = mergeWorkflow(id, projectKey, existing, observation);
            if (store.put(WORKFLOW_KIND, id, version, mapper.writeValueAsString(next))) {
                return next;
            }
            backoffOrFail(WORKFLOW_KIND, id, attempt);
        }
        throw new IllegalStateException("工作流模式并发更新冲突：" + id);
    }

    public void markWorkflowSkill(WorkflowPattern pattern, String skillPath) {
        for (int attempt = 0; attempt <= MAX_CONFLICT_RETRIES; attempt++) {
            Optional<AutomationStore.Document> existingDoc = store.get(WORKFLOW_KIND, pattern.id());
            if (existingDoc.isEmpty()) {
                return;
            }
            WorkflowPattern current = readWorkflow(existingDoc.get());
            WorkflowPattern base = current == null ? pattern : current;
            WorkflowPattern updated = new WorkflowPattern(base.id(), base.projectKey(), base.fingerprint(), base.slug(),
                base.title(), base.toolSequence(), base.sampleCommands(), base.sampleGoals(), base.sessionIds(),
                base.pitfalls(), skillPath, Instant.now());
            if (store.put(WORKFLOW_KIND, base.id(), existingDoc.get().version(), mapper.writeValueAsString(updated))) {
                return;
            }
            backoffOrFail(WORKFLOW_KIND, base.id(), attempt);
        }
        throw new IllegalStateException("工作流技能标记并发更新冲突：" + pattern.id());
    }

    /** 联合检索 SQLite 提炼记忆与外置 Markdown 记忆主题，按关键词相关性、踩坑权重与新近度排序。 */
    public List<MemoryHit> search(Path workspace, MemoryStore markdownStore, String query, int limit) {
        return search(workspace, markdownStore, query, limit, Instant.now());
    }

    List<MemoryHit> search(Path workspace, MemoryStore markdownStore, String query, int limit, Instant now) {
        int cap = limit <= 0 ? 5 : Math.min(limit, 20);
        Instant clock = now == null ? Instant.now() : now;
        boolean hasQuery = query != null && !query.isBlank();
        List<String> terms = tokenizeQuery(query);
        if (hasQuery && terms.isEmpty()) {
            // 全停用词/泛化问句直接返回空，避免无差别误召回
            return List.of();
        }
        int minLexical = !hasQuery ? 0 : MIN_LEXICAL_THRESHOLD;
        List<MemoryHit> hits = new ArrayList<>();

        for (EpisodicMemory mem : listMemories(workspace)) {
            int lexical = score(mem.title() + "\n" + mem.content() + "\n" + String.join(" ", mem.tags()), terms);
            if (hasQuery && lexical < minLexical) {
                continue;
            }
            int total = lexical + recencyAdjustment(mem.updatedAt(), clock);
            if (TYPE_PITFALL.equals(mem.kind())) {
                // 踩坑加权受词法相关性封顶，避免弱命中旧踩坑压过高相关的新鲜决策或规则。
                total += !hasQuery ? 4 : Math.min(4, lexical);
            }
            total += Math.min(4, Math.max(0, mem.occurrences() - 1));
            int bounded = hasQuery ? Math.max(1, total) : total;
            hits.add(new MemoryHit(mem.id(), "episodic", mem.kind(), mem.title(), mem.content(),
                mem.updatedAt().toString(), bounded));
        }

        if (markdownStore != null && workspace != null) {
            List<MemoryStore.Entry> entries = new ArrayList<>();
            entries.addAll(markdownStore.listEntries(workspace, MemoryStore.SCOPE_PROJECT));
            entries.addAll(markdownStore.listEntries(workspace, MemoryStore.SCOPE_USER));
            for (MemoryStore.Entry entry : entries) {
                int lexical = score(entry.title() + "\n" + entry.description() + "\n" + entry.body(), terms);
                if (hasQuery && lexical < minLexical) {
                    continue;
                }
                int total = lexical + 2 + recencyAdjustment(parseUpdatedTimestamp(entry.updated()), clock);
                int bounded = hasQuery ? Math.max(1, total) : total;
                hits.add(new MemoryHit(entry.slug(), "markdown:" + entry.scope(), entry.type(), entry.title(),
                    clip(entry.body(), 600), entry.updated(), bounded));
            }
        }

        hits.sort(Comparator.comparingInt(MemoryHit::score).reversed().thenComparing(MemoryHit::updatedAt,
            Comparator.reverseOrder()));
        return hits.size() <= cap ? List.copyOf(hits) : List.copyOf(hits.subList(0, cap));
    }

    private void evictExcessMemories(Path workspace, String keepId) {
        List<EpisodicMemory> all = listMemories(workspace);
        if (all.size() <= MAX_MEMORIES_PER_PROJECT) {
            return;
        }
        Instant now = Instant.now();
        List<EpisodicMemory> evictable = new ArrayList<>();
        for (EpisodicMemory mem : all) {
            if (!mem.id().equals(keepId)) {
                evictable.add(mem);
            }
        }
        evictable.sort(Comparator.comparingInt((EpisodicMemory mem) -> retentionScore(mem, now))
            .thenComparing(EpisodicMemory::updatedAt));
        int toRemove = all.size() - MAX_MEMORIES_PER_PROJECT;
        for (int i = 0; i < toRemove && i < evictable.size(); i++) {
            try {
                deleteMemory(workspace, evictable.get(i).id());
            } catch (RuntimeException e) {
                log.debug("淘汰超限记忆 {} 跳过：{}", evictable.get(i).id(), e.getMessage());
            }
        }
    }

    private static int retentionScore(EpisodicMemory mem, Instant now) {
        int score = recencyAdjustment(mem.updatedAt(), now);
        score += Math.min(4, Math.max(0, mem.occurrences() - 1));
        if (TYPE_PITFALL.equals(mem.kind()) || TYPE_DECISION.equals(mem.kind())) {
            score += 2;
        }
        return score;
    }

    /** 按新近度调整记忆排序分：7 天内加权，30 天以上逐步衰减，防止陈旧经验压过近期事实。 */
    static int recencyAdjustment(Instant updatedAt, Instant now) {
        if (updatedAt == null || now == null) {
            return 0;
        }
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

    private static Instant parseUpdatedTimestamp(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String text = raw.strip();
        try {
            return Instant.parse(text);
        } catch (DateTimeParseException ignored) {
            try {
                return LocalDate.parse(text).atStartOfDay(ZoneOffset.UTC).toInstant();
            } catch (DateTimeParseException ignoredDate) {
                return null;
            }
        }
    }

    private WorkflowPattern mergeWorkflow(String id, String projectKey, WorkflowPattern existing,
        WorkflowObservation observation) {
        LinkedHashSet<String> sessions = new LinkedHashSet<>(existing == null ? List.of() : existing.sessionIds());
        if (observation.sessionId() != null && !observation.sessionId().isBlank()) {
            sessions.add(observation.sessionId().strip());
        }
        LinkedHashSet<String> mergedCommands =
            new LinkedHashSet<>(existing == null ? List.of() : existing.sampleCommands());
        for (String cmd : observation.commands()) {
            if (mergedCommands.size() < MAX_WORKFLOW_COMMANDS && cmd != null && !cmd.isBlank()) {
                mergedCommands.add(cmd.strip());
            }
        }
        LinkedHashSet<String> mergedGoals = new LinkedHashSet<>(existing == null ? List.of() : existing.sampleGoals());
        if (observation.goal() != null && !observation.goal().isBlank() && mergedGoals.size() < MAX_WORKFLOW_GOALS) {
            mergedGoals.add(clip(observation.goal(), 140));
        }
        LinkedHashSet<String> mergedPitfalls = new LinkedHashSet<>(existing == null ? List.of() : existing.pitfalls());
        for (String pitfall : observation.pitfalls()) {
            if (pitfall != null && !pitfall.isBlank()) {
                mergedPitfalls.add(clip(pitfall, 200));
            }
        }
        String skillPath = existing == null ? "" : existing.skillPath();
        return new WorkflowPattern(id, projectKey, observation.fingerprint(),
            existing == null ? observation.slug() : existing.slug(),
            existing == null ? observation.title() : existing.title(), observation.toolSequence(),
            List.copyOf(mergedCommands), List.copyOf(mergedGoals), List.copyOf(sessions),
            boundTail(mergedPitfalls, MAX_WORKFLOW_PITFALLS), skillPath, Instant.now());
    }

    private Optional<AutomationStore.Document> findLegacyMemory(String projectKey, String legacyId) {
        return store.get(MEMORY_KIND, legacyId).filter(doc -> {
            EpisodicMemory parsed = readMemory(doc);
            return parsed != null && projectKey.equals(parsed.projectKey());
        });
    }

    private void cleanupLegacyMemory(Optional<AutomationStore.Document> legacyDoc) {
        if (legacyDoc.isEmpty()) {
            return;
        }
        AutomationStore.Document doc = legacyDoc.get();
        if (!store.delete(MEMORY_KIND, doc.id(), doc.version())) {
            log.debug("清理历史未前缀记忆文档 {} 时版本已变更，跳过", doc.id());
        }
    }

    private Optional<AutomationStore.Document> findScopedMemory(String projectKey, String cleanId) {
        String prefix = projectKey + ":";
        if (cleanId.startsWith(prefix)) {
            return store.get(MEMORY_KIND, cleanId).filter(doc -> {
                EpisodicMemory parsed = readMemory(doc);
                return parsed == null || projectKey.equals(parsed.projectKey());
            });
        }
        if (cleanId.indexOf(':') >= 0) {
            return Optional.empty();
        }
        Optional<AutomationStore.Document> prefixed = store.get(MEMORY_KIND, prefix + cleanId);
        if (prefixed.isPresent()) {
            return prefixed;
        }
        return findLegacyMemory(projectKey, cleanId);
    }

    private void backoffOrFail(String kind, String id, int attempt) {
        if (attempt >= MAX_CONFLICT_RETRIES) {
            throw new IllegalStateException("记忆索引并发更新冲突（" + kind + "/" + id + "），已重试 " + MAX_CONFLICT_RETRIES + " 次");
        }
        long delayMs = RETRY_BACKOFF_MS * (attempt + 1L);
        log.debug("记忆索引写入发生版本冲突，{}ms 后进行第 {} 次重试: kind={}, id={}", delayMs, attempt + 1, kind, id);
        try {
            Thread.sleep(delayMs);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("记忆索引并发冲突退避等待被中断", e);
        }
    }

    private static List<String> boundTail(LinkedHashSet<String> items, int max) {
        if (items.size() <= max) {
            return List.copyOf(items);
        }
        List<String> list = new ArrayList<>(items);
        return List.copyOf(list.subList(list.size() - max, list.size()));
    }

    private static String memorySuffix(String projectKey, String kind, String cleanTitle) {
        return LEGACY_MEMORY_PREFIX
            + Sha256.hex(projectKey + "\0" + kind + "\0" + cleanTitle.toLowerCase(Locale.ROOT)).substring(0, 20);
    }

    private static String stripProjectPrefix(String id, String prefix) {
        return id.startsWith(prefix) ? id.substring(prefix.length()) : id;
    }

    private EpisodicMemory readMemory(AutomationStore.Document doc) {
        try {
            return mapper.readValue(doc.payload(), EpisodicMemory.class);
        } catch (RuntimeException e) {
            log.debug("忽略无法解析的记忆文档 {}: {}", doc.id(), e.getMessage());
            return null;
        }
    }

    private WorkflowPattern readWorkflow(AutomationStore.Document doc) {
        try {
            return mapper.readValue(doc.payload(), WorkflowPattern.class);
        } catch (RuntimeException e) {
            log.debug("忽略无法解析的流程模式文档 {}: {}", doc.id(), e.getMessage());
            return null;
        }
    }

    static List<String> tokenizeQuery(String query) {
        if (query == null || query.isBlank()) {
            return List.of();
        }
        String lower = query.strip().toLowerCase(Locale.ROOT);
        LinkedHashSet<String> tokens = new LinkedHashSet<>();
        for (String part : lower.split("[^\\p{IsAlphabetic}\\p{IsDigit}\\p{IsHan}_.-]+")) {
            if (part.length() < 2) {
                continue;
            }
            if (containsCjk(part)) {
                if (part.length() <= 4 && !isStopTerm(part)) {
                    tokens.add(part);
                }
                if (part.length() >= 3) {
                    for (int i = 0; i + 2 <= part.length() && tokens.size() < 24; i++) {
                        String bigram = part.substring(i, i + 2);
                        if (!isStopTerm(bigram)) {
                            tokens.add(bigram);
                        }
                    }
                }
            } else if (!isStopTerm(part)) {
                tokens.add(part);
            }
        }
        return List.copyOf(tokens);
    }

    private static boolean isStopTerm(String term) {
        if (term == null || term.length() < 2 || STOP_WORDS.contains(term)) {
            return true;
        }
        if (containsCjk(term)) {
            for (int i = 0; i < term.length(); i++) {
                if (CJK_FILLER_CHARS.indexOf(term.charAt(i)) >= 0) {
                    return true;
                }
            }
        }
        return false;
    }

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

    private static String clip(String text, int max) {
        if (text == null) {
            return "";
        }
        String clean = text.strip().replaceAll("\\s+", " ");
        return clean.length() <= max ? clean : clean.substring(0, max) + "…";
    }
}
