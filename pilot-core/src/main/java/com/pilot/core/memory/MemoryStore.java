package com.pilot.core.memory;

import com.pilot.kit.util.Checks;

import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.UUID;

/**
 * 外置长期记忆存储（位于 Pilot 数据目录下，绝不修改目标代码仓库）
 * <p>
 * 同一 Git 仓库的多个 worktree 通过 {@link #resolveProjectRoot(Path)} 共享同一个项目记忆槽位；
 * 采用「MEMORY.md 薄索引 + topics/&lt;slug&gt;.md 按需主题正文」两层结构，
 * 候选区 drafts.json 必须经人工审阅采纳后才会进入索引并注入提示词。
 */
public class MemoryStore {

    public static final String INDEX_FILE = "MEMORY.md"; // 薄索引文件名
    public static final String TOPICS_DIR = "topics"; // 主题正文子目录名
    public static final String DRAFTS_FILE = "drafts.json"; // 候选草稿区文件名
    public static final String SCOPE_PROJECT = "project"; // 项目作用域标识
    public static final String SCOPE_USER = "user"; // 用户全局作用域标识

    public static final int MAX_INDEX_LINES = 200; // 注入提示词的索引最大行数
    public static final int MAX_INDEX_CHARS = 4_000; // 注入提示词的索引最大字符数
    public static final int MAX_INDEX_ENTRY_CHARS = 150; // 单条索引行最大字符数
    public static final int MAX_NOTE_CHARS = 500; // 候选草稿正文最大字符数
    public static final int MAX_WHY_CHARS = 500; // 原因字段最大字符数
    public static final int MAX_TITLE_CHARS = 80; // 记忆标题最大字符数
    public static final int MAX_BODY_CHARS = 8_000; // 主题正文最大字符数

    private final Clock clock; // 日期与时间戳时钟
    private final MemoryFileSupport files; // 路径归属、条纹锁与原子文件读写协作者
    private final MemorySearchIndex searchIndex; // 检索打分与本地原生索引同步协作者

    /**
     * 待人工审阅的候选记忆草稿
     */
    public record Draft(String id, String type, String title, String note, String why, String date, String createdAt,
            String scope) {

        public Draft {
            scope = scope == null || scope.isBlank() ? SCOPE_PROJECT : scope.strip().toLowerCase(Locale.ROOT);
        }

        public Draft(String id, String type, String title, String note, String why, String date, String createdAt) {
            this(id, type, title, note, why, date, createdAt, SCOPE_PROJECT);
        }
    }

    /**
     * 已采纳的持久化长期记忆条目
     */
    public record Entry(String slug, String scope, String type, String title, String description, String body,
            String updated) {
    }

    /**
     * 裁剪后的 MEMORY.md 索引视图
     */
    public record IndexView(String text, boolean truncated, int entryCount) {
    }

    public MemoryStore(Path root) {
        this(root, Clock.systemUTC());
    }

    // 构造外置记忆存储并规范化根目录路径，后续所有锁和符号链接边界都以该目录为准
    public MemoryStore(Path root, Clock clock) {
        Path normalizedRoot = Checks.isNotNull(root, "记忆根目录 root 不能为空").toAbsolutePath().normalize();
        this.clock = Checks.isNotNull(clock, "时钟 clock 不能为空");
        this.files = new MemoryFileSupport(normalizedRoot);
        this.searchIndex = new MemorySearchIndex(this.files);
    }

    public Clock clock() {
        return clock;
    }

    public Path root() {
        return files.root();
    }

    public Path projectDir(Path workspace) {
        return files.projectDir(workspace);
    }

    public Path userDir() {
        return files.userDir();
    }

    /**
     * 解析工作区归属的项目根目录：普通 Git 仓库返回仓根，Git worktree 回溯到主仓根目录，非 Git 目录返回规范化路径
     */
    public static Path resolveProjectRoot(Path workspace) {
        return MemoryFileSupport.resolveProjectRoot(workspace);
    }

    /**
     * 计算工作区所属项目槽位键
     */
    public static String projectKey(Path workspace) {
        return MemoryFileSupport.projectKey(workspace);
    }

    /**
     * 校验记忆标识 slug 合法性
     */
    public static void validateSlug(String slug) {
        MemoryMarkdownCodec.validateSlug(slug);
    }

    /**
     * 校验并归一化记忆作用域
     */
    public static String validateScope(String scope) {
        return MemoryMarkdownCodec.validateScope(scope);
    }

    /**
     * 根据标题与正文生成安全 ASCII slug
     */
    public static String slugOf(String title, String note) {
        return MemoryMarkdownCodec.slugOf(title, note);
    }

    /**
     * 记入一条候选记忆草稿（按类型推导默认作用域：user 归个人，其余归项目）
     */
    public Draft addDraft(Path workspace, MemoryType type, String title, String note, String why) {
        String defaultScope = type == MemoryType.USER ? SCOPE_USER : SCOPE_PROJECT;
        return addDraft(workspace, defaultScope, type, title, note, why);
    }

    /**
     * 在指定作用域记入一条候选记忆草稿，命中同作用域同类型近似重复时直接复用已有草稿
     */
    public Draft addDraft(Path workspace, String scope, MemoryType type, String title, String note, String why) {
        synchronized (files.lock()) {
            MemoryType actualType = type == null ? MemoryType.FEEDBACK : type;
            String actualScope = scope == null || scope.isBlank()
                    ? (actualType == MemoryType.USER ? SCOPE_USER : SCOPE_PROJECT)
                    : validateScope(scope);
            String cleanNote = MemoryMarkdownCodec.validateText(note, "记忆正文 note", MAX_NOTE_CHARS, true);
            String cleanWhy = MemoryMarkdownCodec.validateOptionalText(why, "原因 why", MAX_WHY_CHARS, true);
            String cleanTitle = MemoryMarkdownCodec.deriveTitle(title, cleanNote);
            String normalizedCandidate = MemoryMarkdownCodec.normalizeForDedup(cleanNote);

            // 1. 检查同作用域同类型是否存在内容相同或高度近似的待审草稿
            Path file = projectDir(workspace).resolve(DRAFTS_FILE);
            List<Draft> drafts = new ArrayList<>(files.readDrafts(file));
            for (Draft existing : drafts) {
                if (actualType.wire().equals(existing.type()) && actualScope.equals(existing.scope())
                        && (cleanNote.equals(existing.note()) || MemoryMarkdownCodec.isNearDuplicate(
                                normalizedCandidate, MemoryMarkdownCodec.normalizeForDedup(existing.note())))) {
                    return existing;
                }
            }

            // 2. 创建新草稿并原子写回 drafts.json
            Instant now = clock.instant();
            String today = LocalDate.now(clock).toString();
            Draft created = new Draft("mem_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12),
                    actualType.wire(), cleanTitle, cleanNote, cleanWhy, today, now.toString(), actualScope);
            drafts.add(created);
            files.writeDrafts(file, drafts);
            return created;
        }
    }

    /**
     * 列出工作区关联项目下的全部待审阅草稿
     */
    public List<Draft> listDrafts(Path workspace) {
        synchronized (files.lock()) {
            return List.copyOf(files.readDrafts(projectDir(workspace).resolve(DRAFTS_FILE)));
        }
    }

    /**
     * 丢弃指定候选草稿
     */
    public void discardDraft(Path workspace, String draftId) {
        synchronized (files.lock()) {
            Checks.isNotBlank(draftId, "缺少草稿 id");
            Path file = projectDir(workspace).resolve(DRAFTS_FILE);
            List<Draft> drafts = new ArrayList<>(files.readDrafts(file));
            boolean removed = drafts.removeIf(item -> draftId.equals(item.id()));
            Checks.isTrue(removed, () -> new NoSuchElementException("记忆草稿不存在：" + draftId));
            files.writeDrafts(file, drafts);
        }
    }

    /**
     * 审阅采纳指定草稿：转为正式主题文件、重建索引并从候选区移除
     */
    public Entry approveDraft(Path workspace, String draftId, String scope, MemoryType typeOverride,
            String titleOverride, String noteOverride, String whyOverride) {
        synchronized (files.lock()) {
            // 1. 从候选区找到对应草稿，找不到直接报错
            Checks.isNotBlank(draftId, "缺少草稿 id");
            Path draftFile = projectDir(workspace).resolve(DRAFTS_FILE);
            List<Draft> drafts = new ArrayList<>(files.readDrafts(draftFile));
            Draft found = drafts.stream()
                    .filter(item -> draftId.equals(item.id()))
                    .findFirst()
                    .orElseThrow(() -> new NoSuchElementException("记忆草稿不存在：" + draftId));

            // 2. 合并人工审阅时可能改写的作用域、分类、标题、正文和原因
            String targetScope = scope == null || scope.isBlank()
                    ? validateScope(found.scope())
                    : validateScope(scope);
            MemoryType type = typeOverride != null
                    ? typeOverride
                    : MemoryType.parseOrDefault(found.type(), MemoryType.FEEDBACK);
            String title = titleOverride != null && !titleOverride.isBlank() ? titleOverride : found.title();
            String note = noteOverride != null && !noteOverride.isBlank() ? noteOverride : found.note();
            String why = whyOverride != null ? whyOverride : found.why();

            // 3. 顺序不能乱：先成功落盘正式记忆并刷新索引，再从 drafts.json 删掉草稿，防落盘失败丢草稿
            Entry saved = saveEntry(workspace, targetScope, null, type, title, note, why);
            drafts.removeIf(item -> draftId.equals(item.id()));
            files.writeDrafts(draftFile, drafts);
            return saved;
        }
    }

    /**
     * 新增或按 slug 更新一条正式记忆，并同步刷新 MEMORY.md 索引与原生检索索引
     */
    public Entry saveEntry(Path workspace, String scope, String slugOrNull, MemoryType type, String title, String note,
            String why) {
        synchronized (files.lock()) {
            String actualScope = validateScope(scope);
            MemoryType actualType = type == null ? MemoryType.FEEDBACK : type;
            String cleanNote = MemoryMarkdownCodec.validateText(note, "记忆正文", MAX_BODY_CHARS, false);
            String cleanWhy = MemoryMarkdownCodec.validateOptionalText(why, "原因", MAX_WHY_CHARS, true);
            String cleanTitle = MemoryMarkdownCodec.deriveTitle(title, cleanNote);

            // 1. 校验更新目标存在，或为新增条目分配不冲突的唯一 slug
            Path dir = files.scopeDir(workspace, actualScope);
            Path topicsDir = dir.resolve(TOPICS_DIR);
            String slug;
            if (slugOrNull != null && !slugOrNull.isBlank()) {
                slug = slugOrNull.strip();
                validateSlug(slug);
                Path existing = topicsDir.resolve(slug + ".md");
                Checks.isTrue(!files.hasSymlinkUnderRoot(existing)
                        && Files.isRegularFile(existing, LinkOption.NOFOLLOW_LINKS),
                        () -> new NoSuchElementException("记忆条目不存在：" + slug));
            } else {
                files.ensureNotSymlink(topicsDir);
                slug = files.allocateUniqueSlug(topicsDir, cleanTitle, cleanNote);
            }

            // 2. 落盘主题 Markdown、重建薄索引并增量同步原生索引
            String updated = LocalDate.now(clock).toString();
            String description = MemoryMarkdownCodec.oneLine(cleanNote, 120);
            String body = cleanWhy.isEmpty() ? cleanNote : cleanNote + "\n\nWhy: " + cleanWhy;
            Entry entry = new Entry(slug, actualScope, actualType.wire(), cleanTitle, description, body, updated);
            files.writeAtomicText(topicsDir.resolve(slug + ".md"), MemoryMarkdownCodec.encodeTopic(entry), "保存记忆条目失败");
            rebuildIndex(dir, actualScope);
            searchIndex.syncUpsert(dir, actualScope, entry);
            return entry;
        }
    }

    /**
     * 删除指定作用域下的一条正式记忆，并同步刷新索引
     */
    public void deleteEntry(Path workspace, String scope, String slug) {
        synchronized (files.lock()) {
            String actualScope = validateScope(scope);
            validateSlug(slug);
            Path dir = files.scopeDir(workspace, actualScope);
            Path file = dir.resolve(TOPICS_DIR).resolve(slug + ".md");
            files.ensureNotSymlink(file);
            Checks.isTrue(Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS),
                    () -> new NoSuchElementException("记忆条目不存在：" + slug));
            files.deleteIfRegular(file);
            rebuildIndex(dir, actualScope);
            searchIndex.syncDelete(dir, actualScope, actualScope + ":" + slug);
        }
    }

    /**
     * 列出指定作用域下的全部正式记忆条目
     */
    public List<Entry> listEntries(Path workspace, String scope) {
        synchronized (files.lock()) {
            String actualScope = validateScope(scope);
            return readAllEntries(files.scopeDir(workspace, actualScope), actualScope);
        }
    }

    /**
     * 返回当前项目待审阅草稿数量
     */
    public int draftCount(Path workspace) {
        synchronized (files.lock()) {
            return files.readDrafts(projectDir(workspace).resolve(DRAFTS_FILE)).size();
        }
    }

    /**
     * 按作用域、关键词与分类检索正式记忆条目（不修改目标代码仓库）
     */
    public List<Entry> searchEntries(Path workspace, String scopeOrNull, String query, MemoryType typeOrNull,
            int limit) {
        synchronized (files.lock()) {
            List<Entry> candidates = new ArrayList<>();
            if (scopeOrNull != null && !scopeOrNull.isBlank()) {
                String actualScope = validateScope(scopeOrNull);
                candidates.addAll(readAllEntries(files.scopeDir(workspace, actualScope), actualScope));
            } else {
                candidates.addAll(readAllEntries(files.scopeDir(workspace, SCOPE_PROJECT), SCOPE_PROJECT));
                candidates.addAll(readAllEntries(files.scopeDir(workspace, SCOPE_USER), SCOPE_USER));
            }
            return searchIndex.search(workspace, scopeOrNull, query, typeOrNull, limit, candidates);
        }
    }

    /**
     * 按 slug 读取单条正式记忆；未指定作用域时优先查项目记忆，再回落用户全局记忆
     */
    public Optional<Entry> readEntry(Path workspace, String scopeOrNull, String slug) {
        synchronized (files.lock()) {
            validateSlug(slug);

            // 指定了作用域就精准直查该目录
            if (scopeOrNull != null && !scopeOrNull.isBlank()) {
                String actualScope = validateScope(scopeOrNull);
                return readEntryFile(files.scopeDir(workspace, actualScope).resolve(TOPICS_DIR).resolve(slug + ".md"),
                        slug, actualScope);
            }

            // 未指定作用域时按就近原则先查项目记忆，找不到再回落到用户全局记忆
            Optional<Entry> project = readEntryFile(
                    files.scopeDir(workspace, SCOPE_PROJECT).resolve(TOPICS_DIR).resolve(slug + ".md"),
                    slug, SCOPE_PROJECT);
            if (project.isPresent()) {
                return project;
            }
            return readEntryFile(files.scopeDir(workspace, SCOPE_USER).resolve(TOPICS_DIR).resolve(slug + ".md"),
                    slug, SCOPE_USER);
        }
    }

    /**
     * 加载指定作用域的 MEMORY.md 薄索引；缺失但存在主题文件时自动重建，并按行数与字符上限裁剪
     */
    public IndexView loadIndex(Path workspace, String scope) {
        synchronized (files.lock()) {
            // 1. 校验作用域并防符号链接逃逸，若索引缺失但主题文件还在则现场重建
            String actualScope = validateScope(scope);
            Path dir = files.scopeDir(workspace, actualScope);
            Path indexFile = dir.resolve(INDEX_FILE);
            if (files.hasSymlinkUnderRoot(indexFile)) {
                return new IndexView("", false, 0);
            }
            if (!ensureIndexBuilt(dir, actualScope, indexFile)) {
                return new IndexView("", false, 0);
            }

            // 2. 读取索引原文并按行数和字符上限裁剪后返回
            return files.readRegularText(indexFile)
                    .map(MemoryMarkdownCodec::parseIndexView)
                    .orElseGet(() -> new IndexView("", false, 0));
        }
    }

    // 确认 MEMORY.md 存在；如果被删掉但 topics 目录下还有主题文件，就地重建一份
    private boolean ensureIndexBuilt(Path dir, String actualScope, Path indexFile) {
        if (Files.isRegularFile(indexFile, LinkOption.NOFOLLOW_LINKS)) return true;
        List<Entry> entries = readAllEntries(dir, actualScope);
        if (entries.isEmpty()) return false;
        rebuildIndex(dir, actualScope);
        return !files.hasSymlinkUnderRoot(indexFile)
                && Files.isRegularFile(indexFile, LinkOption.NOFOLLOW_LINKS);
    }

    // 全量扫描主题目录重渲染 MEMORY.md，所有条目清空时顺手删掉空索引文件
    private void rebuildIndex(Path scopeDir, String scope) {
        Path indexFile = scopeDir.resolve(INDEX_FILE);
        files.ensureNotSymlink(indexFile);
        List<Entry> entries = readAllEntries(scopeDir, scope);
        if (entries.isEmpty()) {
            files.deleteIfRegular(indexFile);
            return;
        }
        files.writeAtomicText(indexFile, MemoryMarkdownCodec.renderIndex(entries), "更新记忆索引失败");
    }

    // 读取指定作用域下全部合法主题文件，按更新时间倒序、slug 升序稳定排列
    private List<Entry> readAllEntries(Path scopeDir, String scope) {
        List<Path> topicFiles = files.listTopicFiles(scopeDir.resolve(TOPICS_DIR));
        if (topicFiles.isEmpty()) {
            return List.of();
        }

        // 逐个校验文件名 slug 合法性并解码 frontmatter，忽略不合规文件
        List<Entry> entries = new ArrayList<>(topicFiles.size());
        for (Path file : topicFiles) {
            String filename = file.getFileName().toString();
            String slug = filename.substring(0, filename.length() - ".md".length());
            if (!MemoryMarkdownCodec.isValidSlug(slug)) {
                continue;
            }
            readEntryFile(file, slug, scope).ifPresent(entries::add);
        }
        entries.sort(Comparator.comparing(Entry::updated, Comparator.reverseOrder()).thenComparing(Entry::slug));
        return List.copyOf(entries);
    }

    private Optional<Entry> readEntryFile(Path file, String slug, String scope) {
        return files.readRegularText(file).flatMap(raw -> MemoryMarkdownCodec.decodeTopic(raw, slug, scope));
    }
}
