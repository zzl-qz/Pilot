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
 * 持久化可搜索记忆索引仓库：把会话结束自动提炼的发现、决策、踩坑记录与跨会话重复流程模式
 * 统一持久化到 SQLite（{@link AutomationStore}），并与外置 Markdown 记忆库联合检索排序。
 */
@Service
@Slf4j
public class MemoryIndexStore {
    private static final String MEMORY_KIND = "episodic-memory";
    private static final String WORKFLOW_KIND = "workflow-pattern";
    private static final int MAX_LIST = 500;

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
        String skillPath, Instant updatedAt) {
        public WorkflowPattern {
            toolSequence = Copies.list(toolSequence);
            sampleCommands = Copies.list(sampleCommands);
            sampleGoals = Copies.list(sampleGoals);
            sessionIds = Copies.list(sessionIds);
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

    /** 幂等写入或累计一条提炼记忆（同项目同标题/内容指纹自动去重并递增出现次数）。 */
    public synchronized EpisodicMemory upsertMemory(Path workspace, String sessionId, String kind, String title,
        String content, List<String> tags) {
        String projectKey = MemoryStore.projectKey(workspace);
        String cleanTitle = clip(title, 120);
        String cleanContent = clip(content, 1_200);
        String id =
            "mem_" + Sha256.hex(projectKey + "\0" + kind + "\0" + cleanTitle.toLowerCase(Locale.ROOT)).substring(0, 20);
        Optional<AutomationStore.Document> existingDoc = store.get(MEMORY_KIND, id);
        long version = existingDoc.map(AutomationStore.Document::version).orElse(0L);
        int occurrences =
            existingDoc.map(doc -> readMemory(doc)).filter(m -> m != null).map(m -> m.occurrences() + 1).orElse(1);
        EpisodicMemory next = new EpisodicMemory(id, projectKey, Copies.trimmed(sessionId), kind, cleanTitle,
            cleanContent, tags, occurrences, Instant.now());
        store.put(MEMORY_KIND, id, version, mapper.writeValueAsString(next));
        return next;
    }

    public List<EpisodicMemory> listMemories(Path workspace) {
        String projectKey = MemoryStore.projectKey(workspace);
        List<EpisodicMemory> out = new ArrayList<>();
        for (AutomationStore.Document doc : store.latest(MEMORY_KIND, MAX_LIST)) {
            EpisodicMemory parsed = readMemory(doc);
            if (parsed != null && projectKey.equals(parsed.projectKey())) {
                out.add(parsed);
            }
        }
        out.sort(Comparator.comparing(EpisodicMemory::updatedAt).reversed());
        return List.copyOf(out);
    }

    public record WorkflowObservation(String fingerprint, String slug, String title, List<String> toolSequence,
        List<String> commands, String goal, String sessionId) {
    }

    public synchronized WorkflowPattern upsertWorkflow(Path workspace, WorkflowObservation observation) {
        String projectKey = MemoryStore.projectKey(workspace);
        String id = "wf_" + Sha256.hex(projectKey + "\0" + observation.fingerprint()).substring(0, 20);
        Optional<AutomationStore.Document> existingDoc = store.get(WORKFLOW_KIND, id);
        long version = existingDoc.map(AutomationStore.Document::version).orElse(0L);
        WorkflowPattern existing = existingDoc.map(this::readWorkflow).orElse(null);

        LinkedHashSet<String> sessions = new LinkedHashSet<>(existing == null ? List.of() : existing.sessionIds());
        if (observation.sessionId() != null && !observation.sessionId().isBlank()) {
            sessions.add(observation.sessionId().strip());
        }
        LinkedHashSet<String> mergedCommands =
            new LinkedHashSet<>(existing == null ? List.of() : existing.sampleCommands());
        for (String cmd : observation.commands()) {
            if (mergedCommands.size() < 8 && cmd != null && !cmd.isBlank()) {
                mergedCommands.add(cmd.strip());
            }
        }
        LinkedHashSet<String> mergedGoals = new LinkedHashSet<>(existing == null ? List.of() : existing.sampleGoals());
        if (observation.goal() != null && !observation.goal().isBlank() && mergedGoals.size() < 5) {
            mergedGoals.add(clip(observation.goal(), 140));
        }
        String skillPath = existing == null ? "" : existing.skillPath();
        WorkflowPattern next = new WorkflowPattern(id, projectKey, observation.fingerprint(),
            existing == null ? observation.slug() : existing.slug(),
            existing == null ? observation.title() : existing.title(), observation.toolSequence(),
            List.copyOf(mergedCommands), List.copyOf(mergedGoals), List.copyOf(sessions), skillPath, Instant.now());
        store.put(WORKFLOW_KIND, id, version, mapper.writeValueAsString(next));
        return next;
    }

    public synchronized void markWorkflowSkill(WorkflowPattern pattern, String skillPath) {
        Optional<AutomationStore.Document> existingDoc = store.get(WORKFLOW_KIND, pattern.id());
        if (existingDoc.isEmpty()) {
            return;
        }
        WorkflowPattern updated = new WorkflowPattern(pattern.id(), pattern.projectKey(), pattern.fingerprint(),
            pattern.slug(), pattern.title(), pattern.toolSequence(), pattern.sampleCommands(), pattern.sampleGoals(),
            pattern.sessionIds(), skillPath, Instant.now());
        store.put(WORKFLOW_KIND, pattern.id(), existingDoc.get().version(), mapper.writeValueAsString(updated));
    }

    /** 联合检索 SQLite 提炼记忆与外置 Markdown 记忆主题，按关键词相关性、踩坑权重与新近度排序。 */
    public List<MemoryHit> search(Path workspace, MemoryStore markdownStore, String query, int limit) {
        int cap = limit <= 0 ? 5 : Math.min(limit, 20);
        List<String> terms = tokenizeQuery(query);
        List<MemoryHit> hits = new ArrayList<>();

        for (EpisodicMemory mem : listMemories(workspace)) {
            int score = score(mem.title() + "\n" + mem.content() + "\n" + String.join(" ", mem.tags()), terms);
            if (!terms.isEmpty() && score <= 0) {
                continue;
            }
            if (TYPE_PITFALL.equals(mem.kind())) {
                score += 6;
            }
            score += Math.min(5, mem.occurrences());
            hits.add(new MemoryHit(mem.id(), "episodic", mem.kind(), mem.title(), mem.content(),
                mem.updatedAt().toString(), score));
        }

        if (markdownStore != null && workspace != null) {
            List<MemoryStore.Entry> entries = new ArrayList<>();
            entries.addAll(markdownStore.listEntries(workspace, MemoryStore.SCOPE_PROJECT));
            entries.addAll(markdownStore.listEntries(workspace, MemoryStore.SCOPE_USER));
            for (MemoryStore.Entry entry : entries) {
                int score = score(entry.title() + "\n" + entry.description() + "\n" + entry.body(), terms);
                if (!terms.isEmpty() && score <= 0) {
                    continue;
                }
                hits.add(new MemoryHit(entry.slug(), "markdown:" + entry.scope(), entry.type(), entry.title(),
                    clip(entry.body(), 600), entry.updated(), score + 2));
            }
        }

        hits.sort(Comparator.comparingInt(MemoryHit::score).reversed().thenComparing(MemoryHit::updatedAt,
            Comparator.reverseOrder()));
        return hits.size() <= cap ? List.copyOf(hits) : List.copyOf(hits.subList(0, cap));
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

    private static List<String> tokenizeQuery(String query) {
        if (query == null || query.isBlank()) {
            return List.of();
        }
        String lower = query.strip().toLowerCase(Locale.ROOT);
        LinkedHashSet<String> tokens = new LinkedHashSet<>();
        for (String part : lower.split("[^\\p{IsAlphabetic}\\p{IsDigit}\\p{IsHan}_.-]+")) {
            if (part.length() >= 2) {
                tokens.add(part);
            }
            // 对中文短语补切 2-gram，提高中文任务召回率
            if (containsCjk(part) && part.length() > 2) {
                for (int i = 0; i + 2 <= part.length() && tokens.size() < 24; i++) {
                    tokens.add(part.substring(i, i + 2));
                }
            }
        }
        return List.copyOf(tokens);
    }

    private static int score(String haystack, List<String> terms) {
        if (terms.isEmpty()) {
            return 1;
        }
        String lower = haystack == null ? "" : haystack.toLowerCase(Locale.ROOT);
        int total = 0;
        for (String term : terms) {
            if (lower.contains(term)) {
                total += term.length() >= 4 ? 5 : 2;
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
