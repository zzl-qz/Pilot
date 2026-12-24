package com.pilot.server.work.products;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.regex.Pattern;

import org.springframework.stereotype.Service;

import com.pilot.core.session.SessionService;
import com.pilot.core.session.model.Session;
import com.pilot.core.util.FileTrees;
import com.pilot.core.util.Sha256;
import com.pilot.core.util.WireEnum;
import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;
import com.pilot.server.skill.SkillService;
import com.pilot.server.store.AutomationStore;
import com.pilot.server.tool.WorkspaceToolFactory;

import lombok.extern.slf4j.Slf4j;
import tools.jackson.databind.ObjectMapper;

/**
 * 技能草稿管理服务：模型仅提出草稿，人工接受或撤回先记录意图再落盘，重启后按内容指纹收敛状态。
 */
@Slf4j
@Service
public class SkillDraftService {

    private static final String KIND = "skill-draft"; // AutomationStore 存储文档类别
    private static final String ID_PREFIX = "skill_"; // 草稿主键前缀
    private static final int MAX_SKILL_BYTES = 128 * 1024; // 现有技能文件最大读取体积（128 KiB）
    private static final int MAX_DESCRIPTION_CHARS = 500; // 适用场景最大字符数
    private static final int MAX_BODY_CHARS = 32_000; // 技能步骤正文最大字符数
    private static final int MAX_EVIDENCE_CHARS = 2_000; // 经验依据最大字符数
    private static final Pattern SKILL_NAME_PATTERN = Pattern.compile("[a-z][a-z0-9-]{0,63}"); // 合法技能名称规则
    private static final Pattern RESERVED_WINDOWS_NAME_PATTERN = Pattern.compile("con|prn|aux|nul|com[1-9]|lpt[1-9]"); // Windows 保留设备名
    private static final Set<String> YAML_RESERVED_WORDS = Set.of("true", "false", "null", "yes", "no", "on", "off", "~"); // YAML 需加引号的保留词

    private final AutomationStore store; // 草稿持久化存储
    private final ObjectMapper mapper; // 草稿 JSON 序列化器
    private final SessionService sessions; // 会话查询服务
    private final WorkspaceToolFactory workspaces; // 工作区路径解析器
    private final SkillService skills; // 技能开关与目录服务

    public SkillDraftService(AutomationStore store, ObjectMapper mapper, SessionService sessions,
        WorkspaceToolFactory workspaces, SkillService skills) {
        this.store = Checks.isNotNull(store, "AutomationStore 不能为空");
        this.mapper = Checks.isNotNull(mapper, "ObjectMapper 不能为空");
        this.sessions = Checks.isNotNull(sessions, "SessionService 不能为空");
        this.workspaces = Checks.isNotNull(workspaces, "WorkspaceToolFactory 不能为空");
        this.skills = Checks.isNotNull(skills, "SkillService 不能为空");
    }

    public record Draft(String id, String sessionId, String runId, String workspace, String name, String description,
        String body, String evidence, String previousContent, String baseHash, String installedHash, String status,
        long version, Instant createdAt, Instant updatedAt) {
        Draft transition(SkillDraftStatus next) {
            return new Draft(id, sessionId, runId, workspace, name, description, body, evidence, previousContent,
                baseHash, installedHash, next.name(), version + 1, createdAt, Instant.now());
        }
    }

    public synchronized Draft propose(String sessionId, String runId, String name, String description, String body,
        String evidence) {
        requireEnabled();
        Path workspace = workspace(sessionId);
        Checks.isTrue(name != null && SKILL_NAME_PATTERN.matcher(name).matches()
            && !RESERVED_WINDOWS_NAME_PATTERN.matcher(name).matches(),
            "技能名称须为 1–64 位小写字母、数字或连字符，并以字母开头");
        String detail = WorkProductService.required(description, "适用场景", MAX_DESCRIPTION_CHARS);
        Checks.isTrue(!detail.contains("\n") && !detail.contains("\r"), "适用场景必须写在一行中");
        String steps = WorkProductService.required(body, "技能步骤", MAX_BODY_CHARS);
        String proof = WorkProductService.required(evidence, "经验依据", MAX_EVIDENCE_CHARS);

        // 基于内容与基线哈希生成幂等主键，避免重复提案产生多条草稿
        String content = content(name, detail, steps);
        Path target = target(workspace, name);
        String previous = read(target);
        String baseHash = hash(previous);
        String installedHash = hash(content);
        String normalizedRunId = Copies.text(runId);
        String identity =
            mapper.writeValueAsString(List.of(sessionId, normalizedRunId, name, baseHash, installedHash, proof));
        String id = ID_PREFIX + Sha256.hex(identity).substring(0, 32);
        if (store.get(KIND, id).isPresent()) {
            return get(sessionId, id);
        }

        Instant now = Instant.now();
        Draft draft = new Draft(id, sessionId, normalizedRunId, workspace.toString(), name, detail, steps, proof,
            previous, baseHash, installedHash, SkillDraftStatus.PENDING.name(), 1, now, now);
        if (!store.put(KIND, id, 0, mapper.writeValueAsString(draft))) {
            return get(sessionId, id);
        }
        return draft;
    }

    public synchronized List<Draft> list(String sessionId) {
        requireSession(sessionId);
        return store.list(KIND).stream().map(row -> mapper.readValue(row.payload(), Draft.class))
            .filter(draft -> draft.sessionId().equals(sessionId)).map(this::recover)
            .sorted(Comparator.comparing(Draft::createdAt).reversed()).toList();
    }

    public synchronized Draft get(String sessionId, String id) {
        requireSession(sessionId);
        Draft draft = Checks.isNotNull(
            store.get(KIND, id).map(row -> mapper.readValue(row.payload(), Draft.class)).orElse(null),
            () -> new NoSuchElementException("技能草稿不存在"));
        Checks.isTrue(draft.sessionId().equals(sessionId), () -> new NoSuchElementException("技能草稿不属于当前对话"));
        return recover(draft);
    }

    /** 删除对话记录不会卸载已接受的项目技能。 */
    public synchronized void deleteBySession(String sessionId) {
        for (AutomationStore.Document row : store.list(KIND)) {
            Draft draft = mapper.readValue(row.payload(), Draft.class);
            if (draft.sessionId().equals(sessionId)) {
                store.delete(KIND, row.id(), row.version());
            }
        }
    }

    public synchronized Draft decide(String sessionId, String id, long version, String action) {
        requireEnabled();
        Draft draft = get(sessionId, id);
        Checks.isTrue(draft.version() == version, () -> new IllegalStateException("草稿状态已变化，请刷新后核对"));
        Action decision = Action.parse(action);
        if (decision == Action.REJECT) {
            Checks.isTrue(WireEnum.in(draft.status(), SkillDraftStatus.PENDING, SkillDraftStatus.CONFLICT),
                () -> new IllegalStateException("当前草稿不能拒绝"));
            return save(draft, SkillDraftStatus.REJECTED);
        }

        boolean approve = decision == Action.APPROVE;
        Checks.isTrue((approve ? SkillDraftStatus.PENDING : SkillDraftStatus.APPROVED).is(draft.status()),
            () -> new IllegalStateException(approve ? "只能接受待审核草稿" : "只能撤回已接受的版本"));
        Path target = checkedTarget(draft);
        String expected = approve ? draft.baseHash() : draft.installedHash();
        Checks.isTrue(hash(read(target)).equals(expected),
            () -> new IllegalStateException("技能文件已被其他操作修改，未覆盖；请重新生成草稿或核对当前文件"));

        // 先落盘过渡意图再修改磁盘文件，确保崩溃后能依据文件指纹幂等收敛
        Draft intent = save(draft, approve ? SkillDraftStatus.APPROVING : SkillDraftStatus.REVERTING);
        replace(Path.of(draft.workspace()), target,
            approve ? content(draft.name(), draft.description(), draft.body()) : draft.previousContent(), expected);
        return save(intent, approve ? SkillDraftStatus.APPROVED : SkillDraftStatus.REVERTED);
    }

    private Draft recover(Draft draft) {
        if (!WireEnum.in(draft.status(), SkillDraftStatus.APPROVING, SkillDraftStatus.REVERTING)) {
            return draft;
        }
        String current;
        try {
            current = hash(read(checkedTarget(draft)));
        } catch (IllegalStateException | UncheckedIOException e) {
            log.warn("技能草稿恢复读取目标文件失败，标记为冲突：draftId={}, name={}", draft.id(), draft.name(), e);
            return save(draft, SkillDraftStatus.CONFLICT);
        }

        boolean approving = SkillDraftStatus.APPROVING.is(draft.status());
        if (current.equals(approving ? draft.installedHash() : draft.baseHash())) {
            return save(draft, approving ? SkillDraftStatus.APPROVED : SkillDraftStatus.REVERTED);
        }
        if (current.equals(approving ? draft.baseHash() : draft.installedHash())) {
            // 文件操作尚未发生，回到可由用户重试的状态，不静默重放写操作
            return save(draft, approving ? SkillDraftStatus.PENDING : SkillDraftStatus.APPROVED);
        }
        log.warn("技能草稿恢复检测到外部修改冲突：draftId={}, name={}", draft.id(), draft.name());
        return save(draft, SkillDraftStatus.CONFLICT);
    }

    private Draft save(Draft draft, SkillDraftStatus status) {
        Draft next = draft.transition(status);
        Checks.isTrue(store.put(KIND, draft.id(), draft.version(), mapper.writeValueAsString(next)),
            () -> new IllegalStateException("草稿状态已变化，请刷新"));
        return next;
    }

    private Path checkedTarget(Draft draft) {
        Path current = workspace(draft.sessionId());
        Checks.isTrue(current.toString().equals(draft.workspace()),
            () -> new IllegalStateException("对话工作区已变化，不能把旧草稿应用到其他目录"));
        return target(current, draft.name());
    }

    private Path target(Path workspace, String name) {
        Path cursor = workspace;
        for (String part : List.of(".pilot", "skills", name, "SKILL.md")) {
            cursor = cursor.resolve(part);
            Checks.isTrue(!Files.isSymbolicLink(cursor), () -> new IllegalStateException("技能目录或文件是符号链接，请先核对真实位置"));
        }
        return cursor;
    }

    private String read(Path file) {
        if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
            return null;
        }
        try {
            Checks.isTrue(Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) && Files.size(file) <= MAX_SKILL_BYTES,
                () -> new IllegalStateException("现有技能不是普通文件或超过 128 KiB，不能覆盖"));
            try (var input = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
                byte[] bytes = input.readNBytes(MAX_SKILL_BYTES + 1);
                Checks.isTrue(bytes.length <= MAX_SKILL_BYTES, () -> new IllegalStateException("技能文件过大，不能覆盖"));
                return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
            }
        } catch (IOException e) {
            throw new UncheckedIOException("无法读取技能文件", e);
        }
    }

    private void replace(Path workspace, Path file, String content, String expected) {
        try {
            Files.createDirectories(file.getParent());
            // 目录创建后再核对一次，防止并发外部编辑被覆盖
            target(workspace, file.getParent().getFileName().toString());
            Checks.isTrue(hash(read(file)).equals(expected), () -> new IllegalStateException("技能文件已变化，操作未执行"));
            if (content == null) {
                deleteSkillFile(file);
                return;
            }
            FileTrees.writeAtomic(file, content);
        } catch (IOException e) {
            throw new UncheckedIOException("技能写入未完成，刷新后可核对恢复状态", e);
        }
    }

    private static void deleteSkillFile(Path file) throws IOException {
        Files.deleteIfExists(file);
        try {
            Files.delete(file.getParent());
        } catch (DirectoryNotEmptyException ignored) {
            // 只清理空目录，保留用户另外加入的资源
        }
    }

    private Path workspace(String sessionId) {
        Session session = requireSession(sessionId);
        try {
            return workspaces.resolve(session.workspace()).toRealPath();
        } catch (IOException e) {
            throw new UncheckedIOException("工作区不可用", e);
        }
    }

    private Session requireSession(String sessionId) {
        return Checks.isNotNull(sessions.find(sessionId).orElse(null), () -> new NoSuchElementException("对话不存在"));
    }

    private void requireEnabled() {
        Checks.isTrue(skills.enabled(), () -> new IllegalStateException("技能功能已关闭"));
    }

    static String content(String name, String description, String body) {
        return "---\nname: " + yamlScalar(name) + "\ndescription: " + yamlScalar(description) + "\n---\n\n" + body
            + "\n";
    }

    static String yamlScalar(String value) {
        String text = Copies.text(value);
        if (isSafePlainYamlScalar(text)) {
            return text;
        }
        String escaped = text.replace("\\", "\\\\").replace("\"", "\\\"").replace("\t", "\\t");
        return "\"" + escaped + "\"";
    }

    private static boolean isSafePlainYamlScalar(String text) {
        if (text.isEmpty() || text.startsWith(" ") || text.endsWith(" ") || text.startsWith("-")
            || text.startsWith("?")) {
            return false;
        }
        if (YAML_RESERVED_WORDS.contains(text.toLowerCase(Locale.ROOT))) {
            return false;
        }
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (ch < 0x20 || ch == ':' || ch == '#' || ch == '[' || ch == ']' || ch == '{' || ch == '}' || ch == ','
                || ch == '&' || ch == '*' || ch == '!' || ch == '|' || ch == '>' || ch == '\'' || ch == '"' || ch == '%'
                || ch == '@' || ch == '`' || ch == '\\') {
                return false;
            }
        }
        return true;
    }

    private static String hash(String content) {
        return content == null ? "absent" : Sha256.hex(content);
    }

    /** 人工对草稿的审核动作；wire 字段对应接口路径中的 action 取值。 */
    private enum Action {

        APPROVE("approve"), REVERT("revert"), REJECT("reject");

        private final String wire; // 接口协议中的操作标识

        Action(String wire) {
            this.wire = wire;
        }

        static Action parse(String value) {
            for (Action action : values()) {
                if (action.wire.equals(value)) {
                    return action;
                }
            }
            throw new IllegalArgumentException("不支持的草稿操作");
        }
    }
}
