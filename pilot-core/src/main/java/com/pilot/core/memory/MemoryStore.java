package com.pilot.core.memory;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import org.yaml.snakeyaml.error.YAMLException;

import com.pilot.core.nativebridge.PilotNativeLibrary;
import com.pilot.core.nativebridge.PilotNativeNlp;
import com.pilot.core.util.FileTrees;
import com.pilot.core.util.HostOs;
import com.pilot.core.util.Sha256;
import com.pilot.core.workspace.RealPaths;
import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;
import com.pilot.kit.wire.Jsons;

import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

/**
 * 外置长期记忆存储（位于 Pilot 数据目录下，绝不修改目标代码仓库）。
 *
 * <p>同一 Git 仓库的多个 worktree 通过 {@link #resolveProjectRoot(Path)} 共享同一个项目记忆槽位；
 * 采用「{@code MEMORY.md} 薄索引 + {@code topics/<slug>.md} 按需主题正文」两层结构，
 * 候选区 {@code drafts.json} 必须经人工审阅采纳后才会进入索引并注入提示词。
 */
public final class MemoryStore {
    public static final String INDEX_FILE = "MEMORY.md";
    public static final String TOPICS_DIR = "topics";
    public static final String DRAFTS_FILE = "drafts.json";
    private static final String SEARCH_INDEX_DIR = ".search-index";
    public static final String SCOPE_PROJECT = "project";
    public static final String SCOPE_USER = "user";

    public static final int MAX_INDEX_LINES = 200;
    public static final int MAX_INDEX_CHARS = 4_000;
    public static final int MAX_INDEX_ENTRY_CHARS = 150;
    public static final int MAX_NOTE_CHARS = 500;
    public static final int MAX_WHY_CHARS = 500;
    public static final int MAX_TITLE_CHARS = 80;
    public static final int MAX_BODY_CHARS = 8_000;

    private static final int KEY_LENGTH = 16;
    private static final int MAX_FRONTMATTER_CHARS = 8_192;
    private static final Pattern SLUG_PATTERN = Pattern.compile("^[a-z0-9][a-z0-9-]{0,63}$");
    private static final ObjectMapper MAPPER = Jsons.mapper();
    private static final TypeReference<List<Draft>> DRAFT_LIST = new TypeReference<>() {};
    private static final String INDEX_HEADER = "# 记忆索引（由 Pilot 维护，需要详情时调用 read_memory）\n";
    /** 固定槽位条纹锁，避免为每个临时目录或历史工作区永久累积 Path 锁对象。 */
    private static final int LOCK_STRIPES = 256;
    private static final Object[] ROOT_LOCK_STRIPES = createLockStripes(LOCK_STRIPES);

    private static Object[] createLockStripes(int count) {
        Object[] stripes = new Object[count];
        for (int i = 0; i < count; i++) {
            stripes[i] = new Object();
        }
        return stripes;
    }

    public record Draft(String id, String type, String title, String note, String why, String date, String createdAt,
        String scope) {
        public Draft {
            scope = scope == null || scope.isBlank() ? SCOPE_PROJECT : scope.strip().toLowerCase(Locale.ROOT);
        }

        public Draft(String id, String type, String title, String note, String why, String date, String createdAt) {
            this(id, type, title, note, why, date, createdAt, SCOPE_PROJECT);
        }
    }

    public record Entry(String slug, String scope, String type, String title, String description, String body,
        String updated) {
    }

    public record IndexView(String text, boolean truncated, int entryCount) {
    }

    private final Path root;
    private final Clock clock;

    public MemoryStore(Path root) {
        this(root, Clock.systemUTC());
    }

    public MemoryStore(Path root, Clock clock) {
        this.root = Objects.requireNonNull(root, "root must not be null").toAbsolutePath().normalize();
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    public Clock clock() {
        return clock;
    }

    private Object lock() {
        return ROOT_LOCK_STRIPES[(root.hashCode() & 0x7fffffff) % LOCK_STRIPES];
    }

    public Path root() {
        return root;
    }

    public Path projectDir(Path workspace) {
        return root.resolve("projects").resolve(projectKey(workspace));
    }

    public Path userDir() {
        return root.resolve("user");
    }

    /**
     * 解析工作区归属的项目根目录：普通 Git 仓库返回仓根，Git worktree 回溯到主仓根目录，
     * 非 Git 目录回退为规范化工作区路径。
     */
    public static Path resolveProjectRoot(Path workspace) {
        Path base = workspace == null ? Path.of(".") : workspace;
        Path normalized = base.toAbsolutePath().normalize();
        Path realStart = RealPaths.directory(normalized);
        Path start = realStart != null ? realStart : normalized;
        for (Path dir = start; dir != null; dir = dir.getParent()) {
            Path dotGit = dir.resolve(".git");
            if (Files.isSymbolicLink(dotGit)) {
                continue;
            }
            if (Files.isDirectory(dotGit, LinkOption.NOFOLLOW_LINKS)) {
                return realOrNormalized(dir);
            }
            if (Files.isRegularFile(dotGit, LinkOption.NOFOLLOW_LINKS)) {
                Path resolved = resolveWorktreeRoot(dir, dotGit);
                if (resolved != null) {
                    return resolved;
                }
            }
        }
        return realOrNormalized(start);
    }

    public static String projectKey(Path workspace) {
        String path = resolveProjectRoot(workspace).toString();
        if (HostOs.isWindows()) {
            path = path.toLowerCase(Locale.ROOT);
        }
        return Sha256.hex(path).substring(0, KEY_LENGTH);
    }

    public static void validateSlug(String slug) {
        Checks.isTrue(slug != null && SLUG_PATTERN.matcher(slug).matches(),
            () -> new IllegalArgumentException("记忆标识 slug 须为 1–64 位小写字母、数字或连字符"));
    }

    public static String validateScope(String scope) {
        String normalized = scope == null ? "" : scope.strip().toLowerCase(Locale.ROOT);
        Checks.isTrue(SCOPE_PROJECT.equals(normalized) || SCOPE_USER.equals(normalized),
            () -> new IllegalArgumentException("记忆作用域只支持 project 或 user"));
        return normalized;
    }

    public Draft addDraft(Path workspace, MemoryType type, String title, String note, String why) {
        String defaultScope = type == MemoryType.USER ? SCOPE_USER : SCOPE_PROJECT;
        return addDraft(workspace, defaultScope, type, title, note, why);
    }

    public Draft addDraft(Path workspace, String scope, MemoryType type, String title, String note, String why) {
        synchronized (lock()) {
            MemoryType actualType = type == null ? MemoryType.FEEDBACK : type;
            String actualScope = scope == null || scope.isBlank()
                ? (actualType == MemoryType.USER ? SCOPE_USER : SCOPE_PROJECT) : validateScope(scope);
            String cleanNote = validateText(note, "记忆正文 note", MAX_NOTE_CHARS, true);
            String cleanWhy = validateOptionalText(why, "原因 why", MAX_WHY_CHARS, true);
            String cleanTitle = deriveTitle(title, cleanNote);
            String normalizedCandidate = normalizeForDedup(cleanNote);

            Path dir = projectDir(workspace);
            Path file = dir.resolve(DRAFTS_FILE);
            List<Draft> drafts = new ArrayList<>(readDrafts(file));
            for (Draft existing : drafts) {
                if (actualType.wire().equals(existing.type()) && actualScope.equals(existing.scope())
                    && (cleanNote.equals(existing.note())
                        || isNearDuplicate(normalizedCandidate, normalizeForDedup(existing.note())))) {
                    return existing;
                }
            }
            Instant now = clock.instant();
            String today = LocalDate.now(clock).toString();
            Draft created = new Draft("mem_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12),
                actualType.wire(), cleanTitle, cleanNote, cleanWhy, today, now.toString(), actualScope);
            drafts.add(created);
            writeJson(file, drafts);
            return created;
        }
    }

    private static String normalizeForDedup(String text) {
        if (text == null) {
            return "";
        }
        return text.toLowerCase(Locale.ROOT).replaceAll("[\\s\\p{Punct}，。、；：！？（）【】《》“”‘’]+", "");
    }

    private static boolean isNearDuplicate(String a, String b) {
        if (a.isEmpty() || b.isEmpty()) {
            return false;
        }
        if (a.equals(b)) {
            return true;
        }
        int minLen = Math.min(a.length(), b.length());
        int maxLen = Math.max(a.length(), b.length());
        return minLen >= 10 && minLen * 100 >= maxLen * 85 && (a.contains(b) || b.contains(a));
    }

    public List<Draft> listDrafts(Path workspace) {
        synchronized (lock()) {
            return List.copyOf(readDrafts(projectDir(workspace).resolve(DRAFTS_FILE)));
        }
    }

    public void discardDraft(Path workspace, String draftId) {
        synchronized (lock()) {
            Checks.isNotBlank(draftId, () -> new IllegalArgumentException("缺少草稿 id"));
            Path file = projectDir(workspace).resolve(DRAFTS_FILE);
            List<Draft> drafts = new ArrayList<>(readDrafts(file));
            boolean removed = drafts.removeIf(item -> draftId.equals(item.id()));
            Checks.isTrue(removed, () -> new NoSuchElementException("记忆草稿不存在：" + draftId));
            if (drafts.isEmpty()) {
                deleteIfRegular(file);
            } else {
                writeJson(file, drafts);
            }
        }
    }

    public Entry approveDraft(Path workspace, String draftId, String scope, MemoryType typeOverride,
        String titleOverride, String noteOverride, String whyOverride) {
        synchronized (lock()) {
            Checks.isNotBlank(draftId, () -> new IllegalArgumentException("缺少草稿 id"));
            Path draftFile = projectDir(workspace).resolve(DRAFTS_FILE);
            List<Draft> drafts = new ArrayList<>(readDrafts(draftFile));
            Draft found = drafts.stream().filter(item -> draftId.equals(item.id())).findFirst()
                .orElseThrow(() -> new NoSuchElementException("记忆草稿不存在：" + draftId));
            String targetScope = scope == null || scope.isBlank() ? validateScope(found.scope()) : validateScope(scope);

            MemoryType type =
                typeOverride != null ? typeOverride : MemoryType.parseOrDefault(found.type(), MemoryType.FEEDBACK);
            String title = titleOverride != null && !titleOverride.isBlank() ? titleOverride : found.title();
            String note = noteOverride != null && !noteOverride.isBlank() ? noteOverride : found.note();
            String why = whyOverride != null ? whyOverride : found.why();

            Entry saved = saveEntry(workspace, targetScope, null, type, title, note, why);
            drafts.removeIf(item -> draftId.equals(item.id()));
            if (drafts.isEmpty()) {
                deleteIfRegular(draftFile);
            } else {
                writeJson(draftFile, drafts);
            }
            return saved;
        }
    }

    public Entry saveEntry(Path workspace, String scope, String slugOrNull, MemoryType type, String title, String note,
        String why) {
        synchronized (lock()) {
            String actualScope = validateScope(scope);
            MemoryType actualType = type == null ? MemoryType.FEEDBACK : type;
            String cleanNote = validateText(note, "记忆正文", MAX_BODY_CHARS, false);
            String cleanWhy = validateOptionalText(why, "原因", MAX_WHY_CHARS, true);
            String cleanTitle = deriveTitle(title, cleanNote);

            Path dir = scopeDir(workspace, actualScope);
            Path topicsDir = dir.resolve(TOPICS_DIR);
            String slug;
            if (slugOrNull != null && !slugOrNull.isBlank()) {
                slug = slugOrNull.strip();
                validateSlug(slug);
                Path existing = topicsDir.resolve(slug + ".md");
                Checks.isTrue(
                    !hasSymlinkUnderRoot(existing) && Files.isRegularFile(existing, LinkOption.NOFOLLOW_LINKS),
                    () -> new NoSuchElementException("记忆条目不存在：" + slug));
            } else {
                ensureNotSymlink(topicsDir);
                slug = allocateUniqueSlug(topicsDir, cleanTitle, cleanNote);
            }

            String updated = LocalDate.now(clock).toString();
            String description = oneLine(cleanNote, 120);
            String body = cleanWhy.isEmpty() ? cleanNote : cleanNote + "\n\nWhy: " + cleanWhy;
            Entry entry = new Entry(slug, actualScope, actualType.wire(), cleanTitle, description, body, updated);
            writeTopicFile(topicsDir.resolve(slug + ".md"), entry);
            rebuildIndex(dir, actualScope);
            syncNativeIndexUpsert(dir, actualScope, entry);
            return entry;
        }
    }

    public void deleteEntry(Path workspace, String scope, String slug) {
        synchronized (lock()) {
            String actualScope = validateScope(scope);
            validateSlug(slug);
            Path dir = scopeDir(workspace, actualScope);
            Path file = dir.resolve(TOPICS_DIR).resolve(slug + ".md");
            ensureNotSymlink(file);
            Checks.isTrue(Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS),
                () -> new NoSuchElementException("记忆条目不存在：" + slug));
            deleteIfRegular(file);
            rebuildIndex(dir, actualScope);
            syncNativeIndexDelete(dir, actualScope, actualScope + ":" + slug);
        }
    }

    public List<Entry> listEntries(Path workspace, String scope) {
        synchronized (lock()) {
            String actualScope = validateScope(scope);
            return readAllEntries(scopeDir(workspace, actualScope), actualScope);
        }
    }

    public int draftCount(Path workspace) {
        synchronized (lock()) {
            return readDrafts(projectDir(workspace).resolve(DRAFTS_FILE)).size();
        }
    }

    public List<Entry> searchEntries(Path workspace, String scopeOrNull, String query, MemoryType typeOrNull,
        int limit) {
        synchronized (lock()) {
            List<Entry> candidates = new ArrayList<>();
            if (scopeOrNull != null && !scopeOrNull.isBlank()) {
                String actualScope = validateScope(scopeOrNull);
                candidates.addAll(readAllEntries(scopeDir(workspace, actualScope), actualScope));
            } else {
                candidates.addAll(readAllEntries(scopeDir(workspace, SCOPE_PROJECT), SCOPE_PROJECT));
                candidates.addAll(readAllEntries(scopeDir(workspace, SCOPE_USER), SCOPE_USER));
            }
            String needle = query == null ? "" : query.strip().toLowerCase(Locale.ROOT);
            int cap = Math.max(1, Math.min(limit <= 0 ? 20 : limit, 50));
            List<Entry> typed = candidates.stream()
                .filter(entry -> typeOrNull == null || typeOrNull.wire().equals(entry.type())).toList();
            if (needle.isEmpty()) {
                return typed.stream().limit(cap).toList();
            }
            List<String> terms = tokenizeQuery(needle);
            Map<String, Integer> nativeBoosts =
                computeNativeSearchBoosts(workspace, scopeOrNull, needle, typed, typeOrNull, cap);
            record Scored(Entry entry, int score) {
            }
            return typed.stream()
                .map(entry -> new Scored(entry,
                    scoreEntry(entry, needle, terms) + nativeBoosts.getOrDefault(entryKey(entry), 0)))
                .filter(item -> item.score() > 0)
                .sorted(Comparator.comparingInt(Scored::score).reversed()
                    .thenComparing(item -> SCOPE_PROJECT.equals(item.entry().scope()) ? 0 : 1)
                    .thenComparing(item -> item.entry().updated(), Comparator.reverseOrder()))
                .limit(cap).map(Scored::entry).toList();
        }
    }

    private static String entryKey(Entry entry) {
        return entry.scope() + ":" + entry.slug();
    }

    private static PilotNativeNlp.IndexDoc toIndexDoc(Entry entry) {
        String title = entry.slug() + " " + entry.title();
        String body = (entry.description() == null ? "" : entry.description()) + "\n"
            + (entry.body() == null ? "" : entry.body());
        String tags = entry.scope() + " " + entry.type();
        return new PilotNativeNlp.IndexDoc(entryKey(entry), title, body, tags,
            entry.updated() == null ? "" : entry.updated());
    }

    private void syncNativeIndexUpsert(Path scopeDir, String scope, Entry entry) {
        Path indexDir = scopeDir.resolve(SEARCH_INDEX_DIR);
        if (!PilotNativeLibrary.isAvailable() || hasSymlinkUnderRoot(indexDir)) {
            return;
        }
        PilotNativeNlp.indexUpsert(indexDir, scope, List.of(toIndexDoc(entry)));
    }

    private void syncNativeIndexDelete(Path scopeDir, String scope, String docId) {
        Path indexDir = scopeDir.resolve(SEARCH_INDEX_DIR);
        if (!PilotNativeLibrary.isAvailable() || hasSymlinkUnderRoot(indexDir)) {
            return;
        }
        PilotNativeNlp.indexDelete(indexDir, scope, List.of(docId));
    }

    private Map<String, Integer> computeNativeSearchBoosts(Path workspace, String scopeOrNull, String query,
        List<Entry> entries, MemoryType typeOrNull, int cap) {
        if (entries.isEmpty() || !PilotNativeLibrary.isAvailable()) {
            return Map.of();
        }
        Map<String, Integer> hybrid =
            computeNativeHybridBoosts(workspace, scopeOrNull, query, entries, typeOrNull, cap);
        if (!hybrid.isEmpty()) {
            return hybrid;
        }
        return computeNativeBm25Boosts(query, entries, cap);
    }

    private Map<String, Integer> computeNativeHybridBoosts(Path workspace, String scopeOrNull, String query,
        List<Entry> entries, MemoryType typeOrNull, int cap) {
        List<String> scopes = scopeOrNull != null && !scopeOrNull.isBlank() ? List.of(validateScope(scopeOrNull))
            : List.of(SCOPE_PROJECT, SCOPE_USER);
        String filterTag = typeOrNull == null ? null : typeOrNull.wire();
        Map<String, Integer> boosts = new LinkedHashMap<>();
        int fetchCap = Math.max(cap * 2, 20);
        for (String scope : scopes) {
            Path indexDir = scopeDir(workspace, scope).resolve(SEARCH_INDEX_DIR);
            if (hasSymlinkUnderRoot(indexDir)) {
                continue;
            }
            if (!Files.isRegularFile(indexDir.resolve(scope).resolve("meta.json"), LinkOption.NOFOLLOW_LINKS)) {
                List<PilotNativeNlp.IndexDoc> seed =
                    entries.stream().filter(e -> scope.equals(e.scope())).map(MemoryStore::toIndexDoc).toList();
                if (!seed.isEmpty() && PilotNativeNlp.indexUpsert(indexDir, scope, seed).isEmpty()) {
                    return Map.of();
                }
            }
            var searched = PilotNativeNlp.hybridSearch(indexDir, scope, query, fetchCap, filterTag);
            if (searched.isEmpty()) {
                return Map.of();
            }
            for (PilotNativeNlp.HybridHit hit : searched.get()) {
                int scaled = Math.max(1, (int)Math.round(hit.score() * 40.0));
                boosts.merge(hit.id(), scaled, Math::max);
            }
        }
        return boosts;
    }

    private static Map<String, Integer> computeNativeBm25Boosts(String query, List<Entry> entries, int cap) {
        if (entries.isEmpty()) {
            return Map.of();
        }
        List<PilotNativeNlp.Bm25Doc> docs = new ArrayList<>(entries.size());
        for (Entry entry : entries) {
            String title = entry.slug() + " " + entry.title();
            String body = (entry.description() == null ? "" : entry.description()) + "\n"
                + (entry.body() == null ? "" : entry.body());
            docs.add(new PilotNativeNlp.Bm25Doc(entryKey(entry), title, body));
        }
        var ranked = PilotNativeNlp.bm25Rank(query, docs, Math.max(cap * 2, 20));
        if (ranked.isEmpty() || ranked.get().isEmpty()) {
            return Map.of();
        }
        Map<String, Integer> boosts = new LinkedHashMap<>();
        for (PilotNativeNlp.Bm25Hit hit : ranked.get()) {
            int scaled = Math.max(1, (int)Math.round(hit.score() * 8.0));
            boosts.put(hit.id(), scaled);
        }
        return boosts;
    }

    public Optional<Entry> readEntry(Path workspace, String scopeOrNull, String slug) {
        synchronized (lock()) {
            validateSlug(slug);
            if (scopeOrNull != null && !scopeOrNull.isBlank()) {
                String actualScope = validateScope(scopeOrNull);
                return readEntryFile(scopeDir(workspace, actualScope).resolve(TOPICS_DIR).resolve(slug + ".md"), slug,
                    actualScope);
            }
            Optional<Entry> project = readEntryFile(
                scopeDir(workspace, SCOPE_PROJECT).resolve(TOPICS_DIR).resolve(slug + ".md"), slug, SCOPE_PROJECT);
            if (project.isPresent()) {
                return project;
            }
            return readEntryFile(scopeDir(workspace, SCOPE_USER).resolve(TOPICS_DIR).resolve(slug + ".md"), slug,
                SCOPE_USER);
        }
    }

    public IndexView loadIndex(Path workspace, String scope) {
        synchronized (lock()) {
            String actualScope = validateScope(scope);
            Path dir = scopeDir(workspace, actualScope);
            Path indexFile = dir.resolve(INDEX_FILE);
            if (hasSymlinkUnderRoot(indexFile)) {
                return new IndexView("", false, 0);
            }
            if (!Files.isRegularFile(indexFile, LinkOption.NOFOLLOW_LINKS)) {
                List<Entry> entries = readAllEntries(dir, actualScope);
                if (entries.isEmpty()) {
                    return new IndexView("", false, 0);
                }
                rebuildIndex(dir, actualScope);
                if (hasSymlinkUnderRoot(indexFile) || !Files.isRegularFile(indexFile, LinkOption.NOFOLLOW_LINKS)) {
                    return new IndexView("", false, 0);
                }
            }
            String raw;
            try {
                raw = Files.readString(indexFile, StandardCharsets.UTF_8);
            } catch (IOException e) {
                return new IndexView("", false, 0);
            }
            if (raw.startsWith("\uFEFF")) {
                raw = raw.substring(1);
            }
            raw = raw.replace("\r\n", "\n").replace('\r', '\n').strip();
            if (raw.isEmpty()) {
                return new IndexView("", false, 0);
            }
            int entryCount = (int)raw.lines().filter(line -> line.stripLeading().startsWith("- ")).count();
            return truncateIndex(raw, entryCount);
        }
    }

    public static String slugOf(String title, String note) {
        String seed = (title == null || title.isBlank()) ? (note == null ? "" : note) : title;
        String ascii = seed.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "-").replaceAll("^-+|-+$", "");
        if (ascii.isEmpty()) {
            return "mem-" + Sha256.hex(seed).substring(0, 10);
        }
        if (ascii.length() > 56) {
            ascii = ascii.substring(0, 56).replaceAll("-+$", "");
        }
        return ascii.isEmpty() ? "mem-" + Sha256.hex(seed).substring(0, 10) : ascii;
    }

    private Path scopeDir(Path workspace, String scope) {
        return SCOPE_USER.equals(scope) ? userDir() : projectDir(workspace);
    }

    private static final Pattern QUERY_SPLIT = Pattern.compile("[\\s,，。、;；:：/\\\\|()\\[\\]{}\"']+");

    private static List<String> tokenizeQuery(String needle) {
        List<String> terms = new ArrayList<>();
        for (String piece : QUERY_SPLIT.split(needle)) {
            String term = piece.strip();
            if (!term.isEmpty() && !terms.contains(term)) {
                terms.add(term);
                if (terms.size() >= 12) {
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
        if (isCjk(term)) {
            if (term.length() == 2) {
                if (matchesNearbyChars(title, term) || matchesNearbyChars(desc, term)) {
                    return 8;
                }
                if (matchesNearbyChars(body, term)) {
                    return 4;
                }
            } else if (term.length() >= 3) {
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
        }
        return 0;
    }

    private static boolean isCjk(String text) {
        if (text.isEmpty()) {
            return false;
        }
        for (int i = 0; i < text.length(); i++) {
            Character.UnicodeScript script = Character.UnicodeScript.of(text.charAt(i));
            if (script != Character.UnicodeScript.HAN) {
                return false;
            }
        }
        return true;
    }

    /** 2 字中文简称（如「单测」匹配「单元测试」）：两字按序出现且间隔不超过 4 个字符。 */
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

    private static Path resolveWorktreeRoot(Path worktreeDir, Path dotGit) {
        try {
            List<String> lines = Files.readAllLines(dotGit, StandardCharsets.UTF_8);
            if (lines.isEmpty()) {
                return null;
            }
            String first = lines.getFirst().strip();
            if (!first.startsWith("gitdir:")) {
                return null;
            }
            String rawGitDir = first.substring("gitdir:".length()).strip();
            if (rawGitDir.isEmpty()) {
                return null;
            }
            Path gitDir = Path.of(rawGitDir);
            gitDir = (gitDir.isAbsolute() ? gitDir : worktreeDir.resolve(gitDir)).normalize();
            Path commonDirFile = gitDir.resolve("commondir");
            if (Files.isRegularFile(commonDirFile, LinkOption.NOFOLLOW_LINKS)) {
                String common = Files.readString(commonDirFile, StandardCharsets.UTF_8).strip();
                if (!common.isEmpty()) {
                    Path commonPath = Path.of(common);
                    Path resolvedCommon =
                        (commonPath.isAbsolute() ? commonPath : gitDir.resolve(commonPath)).normalize();
                    if (".git".equals(fileName(resolvedCommon)) && resolvedCommon.getParent() != null) {
                        return realOrNormalized(resolvedCommon.getParent());
                    }
                    return realOrNormalized(resolvedCommon);
                }
            }
            Path parent = gitDir.getParent();
            if (parent != null && "worktrees".equals(fileName(parent)) && parent.getParent() != null) {
                Path maybeDotGit = parent.getParent();
                if (".git".equals(fileName(maybeDotGit)) && maybeDotGit.getParent() != null) {
                    return realOrNormalized(maybeDotGit.getParent());
                }
            }
            return realOrNormalized(worktreeDir);
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    private static String fileName(Path path) {
        Path name = path.getFileName();
        return name == null ? "" : name.toString();
    }

    private static Path realOrNormalized(Path path) {
        Path real = RealPaths.directory(path);
        return real != null ? real : path.toAbsolutePath().normalize();
    }

    private static String validateText(String raw, String label, int maxChars, boolean flatten) {
        Checks.isNotBlank(raw, () -> new IllegalArgumentException(label + "不能为空"));
        String text = flatten ? raw.replace('\r', ' ').replace('\n', ' ').replaceAll("\\s+", " ").strip()
            : raw.replace("\r\n", "\n").strip();
        Checks.isTrue(text.length() <= maxChars,
            () -> new IllegalArgumentException(label + "超过 " + maxChars + " 字符上限"));
        return text;
    }

    private static String validateOptionalText(String raw, String label, int maxChars, boolean flatten) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        return validateText(raw, label, maxChars, flatten);
    }

    private static String deriveTitle(String title, String note) {
        if (title != null && !title.isBlank()) {
            return validateText(title, "记忆标题", MAX_TITLE_CHARS, true);
        }
        return oneLine(note, Math.min(60, MAX_TITLE_CHARS));
    }

    private static String oneLine(String text, int maxChars) {
        String line = text == null ? "" : text.replace('\r', ' ').replace('\n', ' ').replaceAll("\\s+", " ").strip();
        if (line.length() <= maxChars) {
            return line;
        }
        int end = Math.max(1, maxChars - 1);
        if (end > 0 && end < line.length() && Character.isHighSurrogate(line.charAt(end - 1))) {
            end--;
        }
        return line.substring(0, end) + "…";
    }

    private String allocateUniqueSlug(Path topicsDir, String title, String note) {
        String base = slugOf(title, note);
        validateSlug(base);
        if (!Files.exists(topicsDir.resolve(base + ".md"), LinkOption.NOFOLLOW_LINKS)) {
            return base;
        }
        for (int suffix = 2; suffix < 1_000; suffix++) {
            String tag = "-" + suffix;
            int prefixLen = Math.min(base.length(), 64 - tag.length());
            String candidate = base.substring(0, prefixLen).replaceAll("-+$", "") + tag;
            if (candidate.startsWith("-")) {
                candidate = "m" + candidate;
            }
            validateSlug(candidate);
            if (!Files.exists(topicsDir.resolve(candidate + ".md"), LinkOption.NOFOLLOW_LINKS)) {
                return candidate;
            }
        }
        return "mem-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    }

    private List<Draft> readDrafts(Path file) {
        ensureNotSymlink(file);
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            return List.of();
        }
        try {
            String raw = Files.readString(file, StandardCharsets.UTF_8);
            if (raw.isBlank()) {
                return List.of();
            }
            return Copies.list(MAPPER.readValue(raw, DRAFT_LIST));
        } catch (IOException | RuntimeException e) {
            throw new IllegalStateException("读取记忆候选区失败: " + e.getMessage(), e);
        }
    }

    private void writeJson(Path file, Object value) {
        ensureNotSymlink(file);
        try {
            writeAtomic(file, MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(value) + "\n");
        } catch (IOException e) {
            throw new UncheckedIOException("保存记忆候选区失败: " + e.getMessage(), e);
        }
    }

    private void writeTopicFile(Path file, Entry entry) {
        ensureNotSymlink(file);
        Map<String, Object> header = new LinkedHashMap<>();
        header.put("name", entry.title());
        header.put("type", entry.type());
        header.put("description", entry.description());
        header.put("updated", entry.updated());
        DumperOptions options = new DumperOptions();
        options.setDefaultFlowStyle(DumperOptions.FlowStyle.BLOCK);
        options.setPrettyFlow(true);
        options.setWidth(4096);
        String yaml = new Yaml(options).dump(header).stripTrailing();
        String content = "---\n" + yaml + "\n---\n\n" + entry.body().strip() + "\n";
        try {
            writeAtomic(file, content);
        } catch (IOException e) {
            throw new UncheckedIOException("保存记忆条目失败: " + e.getMessage(), e);
        }
    }

    private void rebuildIndex(Path scopeDir, String scope) {
        Path indexFile = scopeDir.resolve(INDEX_FILE);
        ensureNotSymlink(indexFile);
        List<Entry> entries = readAllEntries(scopeDir, scope);
        if (entries.isEmpty()) {
            deleteIfRegular(indexFile);
            return;
        }
        StringBuilder out = new StringBuilder(INDEX_HEADER);
        out.append('\n');
        for (Entry entry : entries) {
            String line = formatIndexLine(entry);
            out.append(line).append('\n');
        }
        try {
            writeAtomic(indexFile, out.toString());
        } catch (IOException e) {
            throw new UncheckedIOException("更新记忆索引失败: " + e.getMessage(), e);
        }
    }

    private static String formatIndexLine(Entry entry) {
        String title = oneLine(entry.title(), 60);
        String desc = oneLine(entry.description(), 100);
        String detail = desc.isEmpty() || desc.equals(title) ? title : title + " — " + desc;
        String line = "- [" + entry.slug() + "] (" + entry.type() + ") " + detail;
        if (line.length() <= MAX_INDEX_ENTRY_CHARS) {
            return line;
        }
        int cut = MAX_INDEX_ENTRY_CHARS - 1;
        if (Character.isHighSurrogate(line.charAt(cut - 1))) {
            cut--;
        }
        return line.substring(0, cut) + "…";
    }

    private List<Entry> readAllEntries(Path scopeDir, String scope) {
        Path topicsDir = scopeDir.resolve(TOPICS_DIR);
        if (hasSymlinkUnderRoot(topicsDir) || !Files.isDirectory(topicsDir, LinkOption.NOFOLLOW_LINKS)) {
            return List.of();
        }
        List<Path> files;
        try (Stream<Path> stream = Files.list(topicsDir)) {
            files = stream.filter(path -> !Files.isSymbolicLink(path))
                .filter(path -> Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS))
                .filter(path -> path.getFileName().toString().endsWith(".md")).sorted().toList();
        } catch (IOException e) {
            throw new UncheckedIOException("扫描记忆条目失败: " + e.getMessage(), e);
        }
        List<Entry> entries = new ArrayList<>();
        for (Path file : files) {
            String filename = file.getFileName().toString();
            String slug = filename.substring(0, filename.length() - ".md".length());
            if (!SLUG_PATTERN.matcher(slug).matches()) {
                continue;
            }
            readEntryFile(file, slug, scope).ifPresent(entries::add);
        }
        entries.sort(Comparator.comparing(Entry::updated, Comparator.reverseOrder()).thenComparing(Entry::slug));
        return List.copyOf(entries);
    }

    private Optional<Entry> readEntryFile(Path file, String slug, String scope) {
        if (hasSymlinkUnderRoot(file) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            return Optional.empty();
        }
        String raw;
        try {
            raw = Files.readString(file, StandardCharsets.UTF_8);
        } catch (IOException e) {
            return Optional.empty();
        }
        if (raw.startsWith("\uFEFF")) {
            raw = raw.substring(1);
        }
        List<String> lines = raw.lines().toList();
        if (lines.isEmpty() || !"---".equals(lines.getFirst().strip())) {
            String body = boundedBody(raw.strip());
            return body.isEmpty() ? Optional.empty()
                : Optional.of(new Entry(slug, scope, MemoryType.FEEDBACK.wire(), slug, oneLine(body, 120), body, ""));
        }
        int end = -1;
        for (int i = 1; i < lines.size(); i++) {
            if ("---".equals(lines.get(i).strip())) {
                end = i;
                break;
            }
        }
        if (end < 0) {
            return Optional.empty();
        }
        String headerText = String.join("\n", lines.subList(1, end));
        if (headerText.length() > MAX_FRONTMATTER_CHARS) {
            return Optional.empty();
        }
        Map<?, ?> values = parseYaml(headerText);
        String name = stringField(values.get("name"), slug);
        MemoryType type = parseTypeLenient(stringField(values.get("type"), ""));
        String description = stringField(values.get("description"), "");
        String updated = formatDateField(values.get("updated"));
        String body = boundedBody(String.join("\n", lines.subList(end + 1, lines.size())).strip());
        if (description.isEmpty()) {
            description = oneLine(body, 120);
        }
        return Optional.of(new Entry(slug, scope, type.wire(), name, description, body, updated));
    }

    private static Map<?, ?> parseYaml(String headerText) {
        LoaderOptions options = new LoaderOptions();
        options.setAllowDuplicateKeys(false);
        options.setMaxAliasesForCollections(20);
        options.setNestingDepthLimit(20);
        options.setCodePointLimit(MAX_FRONTMATTER_CHARS);
        try {
            Object loaded = new Yaml(new SafeConstructor(options)).load(headerText);
            return loaded instanceof Map<?, ?> map ? map : Map.of();
        } catch (YAMLException e) {
            return Map.of();
        }
    }

    private static MemoryType parseTypeLenient(String raw) {
        if (raw == null || raw.isBlank()) {
            return MemoryType.FEEDBACK;
        }
        try {
            return MemoryType.parse(raw);
        } catch (IllegalArgumentException e) {
            return MemoryType.FEEDBACK;
        }
    }

    private static String stringField(Object value, String fallback) {
        if (value == null) {
            return fallback;
        }
        String text = String.valueOf(value).strip();
        return text.isEmpty() ? fallback : text;
    }

    private static String formatDateField(Object value) {
        if (value == null) {
            return "";
        }
        if (value instanceof Date date) {
            return date.toInstant().atZone(ZoneOffset.UTC).toLocalDate().toString();
        }
        return String.valueOf(value).strip();
    }

    private static String boundedBody(String body) {
        if (body.length() <= MAX_BODY_CHARS) {
            return body;
        }
        int end = MAX_BODY_CHARS;
        if (Character.isHighSurrogate(body.charAt(end - 1))) {
            end--;
        }
        return body.substring(0, end) + "\n…（记忆正文过长，已截断）";
    }

    private static IndexView truncateIndex(String raw, int entryCount) {
        String[] lines = raw.split("\n", -1);
        boolean truncated = false;
        String text = raw;
        if (lines.length > MAX_INDEX_LINES) {
            StringBuilder joined = new StringBuilder();
            for (int i = 0; i < MAX_INDEX_LINES; i++) {
                if (i > 0) {
                    joined.append('\n');
                }
                joined.append(lines[i]);
            }
            text = joined.toString();
            truncated = true;
        }
        if (text.length() > MAX_INDEX_CHARS) {
            int end = MAX_INDEX_CHARS;
            int lineBreak = text.lastIndexOf('\n', end);
            if (lineBreak > MAX_INDEX_CHARS / 2) {
                end = lineBreak;
            } else if (Character.isHighSurrogate(text.charAt(end - 1))) {
                end--;
            }
            text = text.substring(0, end);
            truncated = true;
        }
        if (truncated) {
            text = text.stripTrailing() + "\n…（记忆索引已截断，可用 read_memory 检索）";
        }
        return new IndexView(text, truncated, entryCount);
    }

    private boolean hasSymlinkUnderRoot(Path target) {
        for (Path current = target; current != null; current = current.getParent()) {
            Path entry = current;
            if (Files.isSymbolicLink(current)) {
                return true;
            }
            if (current.equals(root)) {
                break;
            }
        }
        return false;
    }

    private void ensureNotSymlink(Path target) {
        for (Path current = target; current != null; current = current.getParent()) {
            Path entry = current;
            Checks.isTrue(!Files.isSymbolicLink(entry),
                () -> new IllegalArgumentException("拒绝访问符号链接记忆路径：" + entry.getFileName()));
            if (current.equals(root)) {
                break;
            }
        }
    }

    private static void deleteIfRegular(Path file) {
        Checks.isTrue(!Files.isSymbolicLink(file),
            () -> new IllegalArgumentException("拒绝删除符号链接：" + file.getFileName()));
        try {
            Files.deleteIfExists(file);
        } catch (IOException e) {
            throw new UncheckedIOException("删除记忆文件失败: " + e.getMessage(), e);
        }
    }

    private static void writeAtomic(Path file, String content) throws IOException {
        FileTrees.writeAtomic(file, content);
    }
}
