package com.pilot.server.memory;

import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

import org.springframework.stereotype.Service;

import com.pilot.core.memory.MemoryStore;
import com.pilot.core.util.Sha256;
import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;
import com.pilot.server.store.AutomationStore;

import tools.jackson.databind.ObjectMapper;

import lombok.extern.slf4j.Slf4j;

/**
 * 持久化可搜索记忆索引仓库：将会话结束自动提炼的发现、决策、踩坑记录与跨会话重复流程模式
 * 统一持久化到 SQLite（{@link AutomationStore}），并通过 {@link MemorySearchRanker} 与外置 Markdown 记忆库联合检索排序。
 */
@Service
@Slf4j
public class MemoryIndexStore {

    public static final int MAX_MEMORIES_PER_PROJECT = 200; // 单项目最多保留的提炼记忆条数
    public static final String TYPE_FINDING = "finding"; // 仓库发现类型标识
    public static final String TYPE_DECISION = "decision"; // 关键决策类型标识
    public static final String TYPE_PITFALL = "pitfall"; // 避坑记录类型标识

    private static final String MEMORY_KIND = "episodic-memory"; // 提炼记忆文档分类
    private static final String WORKFLOW_KIND = "workflow-pattern"; // 工作流模式文档分类
    private static final String LEGACY_MEMORY_PREFIX = "mem_"; // 历史未加项目前缀的记忆 ID 前缀
    private static final int MAX_TITLE_CHARS = 120; // 记忆标题裁剪上限
    private static final int MAX_CONTENT_CHARS = 1_200; // 记忆正文裁剪上限
    private static final int MAX_WORKFLOW_COMMANDS = 8; // 流程模式最多记录的命令样例数
    private static final int MAX_WORKFLOW_GOALS = 5; // 流程模式最多记录的目标样例数
    private static final int MAX_WORKFLOW_PITFALLS = 10; // 流程模式最多保留的踩坑条数
    private static final int MAX_CONFLICT_RETRIES = 3; // 乐观锁冲突最大重试次数
    private static final long RETRY_BACKOFF_MS = 15L; // 乐观锁冲突线性退避基数（毫秒）

    public record EpisodicMemory(String id, String projectKey, String sessionId, String kind, String title,
        String content, List<String> tags, int occurrences, Instant updatedAt) {
        /** 兼容没填类型和时间的记录，第一次写入也算出现过一次。 */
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
        /** 保存当时的命令、目标和踩坑记录，后面修改原列表不会影响这份样本。 */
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

    private final AutomationStore store; // 底层 SQLite 文档存储
    private final ObjectMapper mapper; // 记忆文档 JSON 编解码器

    public MemoryIndexStore(AutomationStore store, ObjectMapper mapper) {
        this.store = Checks.isNotNull(store, "AutomationStore 不能为空");
        this.mapper = Checks.isNotNull(mapper, "ObjectMapper 不能为空");
    }

    /** 幂等写入或累计一条提炼记忆（同项目同标题指纹自动去重并递增出现次数，写冲突自动退避重试）。 */
    public EpisodicMemory upsertMemory(Path workspace, String sessionId, String kind, String title, String content,
        List<String> tags) {
        String projectKey = MemoryStore.projectKey(workspace);
        String normalizedKind = kind == null || kind.isBlank() ? TYPE_FINDING : kind.strip().toLowerCase(Locale.ROOT);
        String cleanTitle = MemorySearchRanker.clip(title, MAX_TITLE_CHARS);
        String cleanContent = MemorySearchRanker.clip(content, MAX_CONTENT_CHARS);
        String suffix = memorySuffix(projectKey, normalizedKind, cleanTitle);
        String prefixedId = projectKey + ":" + suffix;

        // 两个会话可能同时记下同一条发现，版本冲突就重新读次数再累加。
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
            if (!store.put(MEMORY_KIND, prefixedId, version, mapper.writeValueAsString(next))) {
                backoffOrFail(MEMORY_KIND, prefixedId, attempt);
                continue;
            }
            // 新记录写成功后才删旧版记录，避免迁移失败时两份都没了。
            cleanupLegacyMemory(legacyDoc);
            if (previous == null) evictExcessMemories(workspace, prefixedId);
            return next;
        }
        throw new IllegalStateException("记忆索引并发更新冲突：" + prefixedId);
    }

    /** 列出工作区所属项目的全部提炼记忆（按更新时间倒序，兼容历史无项目前缀记录）。 */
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
        String cleanId = Checks.isNotBlank(memoryId, "记忆 id 不能为空");
        String projectKey = MemoryStore.projectKey(workspace);
        for (int attempt = 0; attempt <= MAX_CONFLICT_RETRIES; attempt++) {
            // 每次重试都要按项目重新取版本，不能拿旧版本去删刚更新过的记忆。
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

    /** 合并写入跨会话观察到的重复流程模式（写冲突自动退避重试）。 */
    public WorkflowPattern upsertWorkflow(Path workspace, WorkflowObservation observation) {
        Checks.isNotNull(observation, "工作流观察记录不能为空");
        String projectKey = MemoryStore.projectKey(workspace);
        // 相同的操作顺序出现在不同项目时，分开统计。
        String id = "wf_" + Sha256.hex(projectKey + "\0" + observation.fingerprint()).substring(0, 20);
        for (int attempt = 0; attempt <= MAX_CONFLICT_RETRIES; attempt++) {
            Optional<AutomationStore.Document> existingDoc = store.get(WORKFLOW_KIND, id);
            long version = existingDoc.map(AutomationStore.Document::version).orElse(0L);
            WorkflowPattern existing = existingDoc.map(this::readWorkflow).orElse(null);
            // 另一会话可能刚补了命令样本，要跟最新记录合并后再写。
            WorkflowPattern next = mergeWorkflow(id, projectKey, existing, observation);
            if (store.put(WORKFLOW_KIND, id, version, mapper.writeValueAsString(next))) {
                return next;
            }
            backoffOrFail(WORKFLOW_KIND, id, attempt);
        }
        throw new IllegalStateException("工作流模式并发更新冲突：" + id);
    }

    /** 回写已沉淀的自动技能文件路径到工作流模式记录。 */
    public void markWorkflowSkill(WorkflowPattern pattern, String skillPath) {
        Checks.isNotNull(pattern, "工作流模式不能为空");
        for (int attempt = 0; attempt <= MAX_CONFLICT_RETRIES; attempt++) {
            // 生成技能期间记录可能被删掉了，不能凭旧数据把它建回来。
            Optional<AutomationStore.Document> existingDoc = store.get(WORKFLOW_KIND, pattern.id());
            if (existingDoc.isEmpty()) {
                return;
            }
            // 只补上生成的技能路径，保留这段时间新收到的样本。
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
        return MemorySearchRanker.search(() -> listMemories(workspace), workspace, markdownStore, query, limit, now);
    }

    static int recencyAdjustment(Instant updatedAt, Instant now) {
        return MemorySearchRanker.recencyAdjustment(updatedAt, now);
    }

    static List<String> tokenizeQuery(String query) {
        return MemorySearchRanker.tokenizeQuery(query);
    }

    /** 只淘汰当前项目超出的部分，刚写入的这条先留下。 */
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
        // 先删保留分低的，同分时删更早更新的。
        evictable.sort(Comparator.comparingInt((EpisodicMemory mem) -> MemorySearchRanker.retentionScore(mem, now))
            .thenComparing(EpisodicMemory::updatedAt));
        int toRemove = all.size() - MAX_MEMORIES_PER_PROJECT;
        for (int i = 0; i < toRemove && i < evictable.size(); i++) {
            // 某条刚被其他会话改过或删掉时，不要连累这次新记忆写入。
            try {
                deleteMemory(workspace, evictable.get(i).id());
            } catch (RuntimeException e) {
                log.debug("淘汰超限记忆 {} 跳过：{}", evictable.get(i).id(), e.getMessage());
            }
        }
    }

    /** 合并同一流程的样本，同一会话里跑了多次也只算一个会话。 */
    private WorkflowPattern mergeWorkflow(String id, String projectKey, WorkflowPattern existing,
        WorkflowObservation observation) {
        LinkedHashSet<String> sessions = new LinkedHashSet<>(existing == null ? List.of() : existing.sessionIds());
        if (observation.sessionId() != null && !observation.sessionId().isBlank()) {
            sessions.add(observation.sessionId().strip());
        }
        // 命令和目标各留几种不同的例子，重复内容不占名额。
        LinkedHashSet<String> mergedCommands =
            new LinkedHashSet<>(existing == null ? List.of() : existing.sampleCommands());
        for (String cmd : observation.commands()) {
            if (mergedCommands.size() < MAX_WORKFLOW_COMMANDS && cmd != null && !cmd.isBlank()) {
                mergedCommands.add(cmd.strip());
            }
        }
        LinkedHashSet<String> mergedGoals = new LinkedHashSet<>(existing == null ? List.of() : existing.sampleGoals());
        if (observation.goal() != null && !observation.goal().isBlank() && mergedGoals.size() < MAX_WORKFLOW_GOALS) {
            mergedGoals.add(MemorySearchRanker.clip(observation.goal(), 140));
        }
        LinkedHashSet<String> mergedPitfalls = new LinkedHashSet<>(existing == null ? List.of() : existing.pitfalls());
        for (String pitfall : observation.pitfalls()) {
            if (pitfall != null && !pitfall.isBlank()) {
                mergedPitfalls.add(MemorySearchRanker.clip(pitfall, 200));
            }
        }
        // 流程已经生成过技能时保留原路径，方便下次更新原文件。
        String skillPath = existing == null ? "" : existing.skillPath();
        return new WorkflowPattern(id, projectKey, observation.fingerprint(),
            existing == null ? observation.slug() : existing.slug(),
            existing == null ? observation.title() : existing.title(), observation.toolSequence(),
            List.copyOf(mergedCommands), List.copyOf(mergedGoals), List.copyOf(sessions),
            boundTail(mergedPitfalls, MAX_WORKFLOW_PITFALLS), skillPath, Instant.now());
    }

    /** 旧编号可能在不同项目中重复，读取旧记忆时再核对一次项目归属。 */
    private Optional<AutomationStore.Document> findLegacyMemory(String projectKey, String legacyId) {
        return store.get(MEMORY_KIND, legacyId).filter(doc -> {
            EpisodicMemory parsed = readMemory(doc);
            return parsed != null && projectKey.equals(parsed.projectKey());
        });
    }

    /** 迁移后只清掉读过的那个版本，别误删其他会话刚补的数据。 */
    private void cleanupLegacyMemory(Optional<AutomationStore.Document> legacyDoc) {
        if (legacyDoc.isEmpty()) {
            return;
        }
        AutomationStore.Document doc = legacyDoc.get();
        if (!store.delete(MEMORY_KIND, doc.id(), doc.version())) {
            log.debug("清理历史未前缀记忆文档 {} 时版本已变更，跳过", doc.id());
        }
    }

    /** 同时支持带项目前缀的新编号和旧的短编号。 */
    private Optional<AutomationStore.Document> findScopedMemory(String projectKey, String cleanId) {
        String prefix = projectKey + ":";
        if (cleanId.startsWith(prefix)) {
            return store.get(MEMORY_KIND, cleanId).filter(doc -> {
                EpisodicMemory parsed = readMemory(doc);
                return parsed == null || projectKey.equals(parsed.projectKey());
            });
        }
        // 带了其他项目的前缀就到此为止，不能再当作旧编号去查。
        if (cleanId.indexOf(':') >= 0) {
            return Optional.empty();
        }
        // 旧页面传来的短编号可能已迁移，优先查新位置。
        Optional<AutomationStore.Document> prefixed = store.get(MEMORY_KIND, prefix + cleanId);
        if (prefixed.isPresent()) {
            return prefixed;
        }
        return findLegacyMemory(projectKey, cleanId);
    }

    /** 版本冲突时逐次延长等待，重试用完或线程被中断就明确报错。 */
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
}
