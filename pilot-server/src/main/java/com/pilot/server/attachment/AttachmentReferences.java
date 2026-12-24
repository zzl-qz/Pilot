package com.pilot.server.attachment;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import com.pilot.core.event.RunStarted;
import com.pilot.core.message.Attachment;
import com.pilot.core.message.Message;
import com.pilot.core.session.SessionService;
import com.pilot.core.session.model.Session;
import com.pilot.core.session.repository.ConversationRepository;
import com.pilot.kit.util.Checks;
import com.pilot.server.store.SqliteStore;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * 附件引用关系解析器：追踪同一份上传附件在会话分支、历史事件与运行检查点中的共享引用，
 * 并在下载、工具读取与孤儿清理时校验会话归属权。
 */
@Component
public class AttachmentReferences {

    public interface Checkpoints {
        RunCheckpoint load(String runId);
    }

    public record RunCheckpoint(List<Message> messages) {
    }

    public record Reference(String owner, String filename) {
    }

    private static final Pattern OWNER = Pattern.compile("[A-Za-z0-9._-]{1,80}"); // 合法会话目录名模式
    private static final Pattern FILENAME = Pattern.compile("[a-fA-F0-9-]{36}-[A-Za-z0-9._-]{1,60}"); // 合法落盘附件文件名模式
    private static final Pattern SAVED_NOTE = Pattern.compile("(?<=已保存到 )[^\\r\\n]+?(?=，可用 read_attachment 读取)"); // 正文中的附件保存路径提示

    private final SqliteStore sqlite; // SQLite 存储（内存模式下为 null）
    private final ObjectMapper mapper; // JSON 编解码器
    private final SessionService sessions; // 会话与事件读取服务
    private final ConversationRepository conversations; // 对话消息仓储
    private final Checkpoints checkpoints; // 运行检查点加载回调（测试场景可为 null）
    private final AttachmentService attachments; // 附件落盘与路径解析服务

    public AttachmentReferences(ObjectProvider<SqliteStore> store, ObjectMapper mapper, SessionService sessions,
        ConversationRepository conversations, Checkpoints checkpoints, AttachmentService attachments) {
        this.sqlite = Checks.isNotNull(store, "store 不能为空").getIfAvailable();
        this.mapper = Checks.isNotNull(mapper, "mapper 不能为空");
        this.sessions = Checks.isNotNull(sessions, "sessions 不能为空");
        this.conversations = Checks.isNotNull(conversations, "conversations 不能为空");
        this.checkpoints = checkpoints;
        this.attachments = Checks.isNotNull(attachments, "attachments 不能为空");
    }

    /** 消息和任务开始事件都可能单独留着附件，清理前两处都要查。 */
    public static Set<Reference> read(Connection connection, String attachmentRoot, ObjectMapper mapper, String session)
        throws SQLException {
        Set<Reference> result = new HashSet<>();
        try (PreparedStatement statement = connection.prepareStatement("""
            SELECT json_extract(payload, '$.attachments')
              FROM events WHERE type = 'run.started' AND json_valid(payload) = 1 AND (? IS NULL OR session_id = ?)
            UNION ALL
            SELECT attachments
              FROM conversation_messages WHERE (? IS NULL OR session_id = ?)
            """)) {
            // 两个查询用同一个会话条件，传空值时统计所有会话。
            for (int parameter = 1; parameter <= 4; parameter++) {
                statement.setString(parameter, session);
            }
            try (ResultSet rows = statement.executeQuery()) {
                collectResultSetReferences(rows, attachmentRoot, mapper, result);
            }
        }
        return result;
    }

    private static void collectResultSetReferences(ResultSet rows, String attachmentRoot, ObjectMapper mapper,
        Set<Reference> result) throws SQLException {
        while (rows.next()) {
            collectJsonAttachments(rows.getString(1), attachmentRoot, mapper, result);
        }
    }

    private static void collectJsonAttachments(String json, String attachmentRoot, ObjectMapper mapper,
        Set<Reference> result) {
        if (json == null) return;
        for (JsonNode item : mapper.readTree(json)) {
            add(result, item.path("path").asText(""), attachmentRoot);
        }
    }

    /** 汇总所有仍在事件、对话记忆与活跃运行检查点中被引用到的附件属主目录 */
    public Set<String> retainedOwners() {
        Set<Reference> references = retained(null);
        collectCheckpointReferences(references);
        Set<String> owners = new HashSet<>();
        references.forEach(reference -> owners.add(reference.owner()));
        return owners;
    }

    /** 可续跑的任务还可能从检查点读回附件，别提前把这些文件清掉。 */
    private void collectCheckpointReferences(Set<Reference> references) {
        if (checkpoints == null) return;
        for (String run : collectActiveRunIds()) {
            RunCheckpoint checkpoint = checkpoints.load(run);
            if (checkpoint == null) continue;
            collectMessages(references, checkpoint.messages(), root());
        }
    }

    /** 有数据库时也算上仍在执行的任务，不能只找历史事件。 */
    private Set<String> collectActiveRunIds() {
        Set<String> runs = new HashSet<>();
        if (sqlite != null) {
            runs.addAll(sqlite.retainedEventReferences().runs());
            runs.addAll(sqlite.activeRunIds());
            return runs;
        }
        for (Session session : sessions.list()) {
            sessions.events(session.id()).forEach(event -> runs.add(event.runId()));
        }
        return runs;
    }

    /** 先找当前会话自己的文件，找不到才查它实际引用过的其他目录。 */
    public Path resolve(String session, String filename) {
        try {
            return attachments.resolveAttachment(session, filename);
        } catch (IllegalArgumentException e) {
            if (filename == null || !FILENAME.matcher(filename).matches()) {
                throw e;
            }
            return retained(session).stream().filter(reference -> filename.equals(reference.filename())).findFirst()
                .map(reference -> attachments.resolveAttachment(reference.owner(), filename)).orElseThrow(() -> e);
        }
    }

    /** 供会话分支复制历史时提取原会话合法拥有的非图片落盘附件，转为结构化引用；绝不接受未归属原会话的自由文本路径 */
    public List<Attachment> ownedTextReferences(String sourceSessionId, String text) {
        if (sourceSessionId == null || sourceSessionId.isBlank() || text == null || text.isBlank()) {
            return List.of();
        }
        String ownDir = AttachmentService.storageDirectory(sourceSessionId);
        AtomicReference<Set<Reference>> inheritedCache = new AtomicReference<>();
        Map<String, Attachment> found = new LinkedHashMap<>();
        Matcher matcher = SAVED_NOTE.matcher(text);
        while (matcher.find()) {
            Reference ref = reference(matcher.group(), root()).orElse(null);
            if (ref == null) continue;
            if (!isAccessibleReference(sourceSessionId, ownDir, ref, inheritedCache)) continue;
            try {
                Path file = attachments.resolveAttachment(ref.owner(), ref.filename());
                String normalized = file.toAbsolutePath().normalize().toString();
                found.putIfAbsent(normalized, new Attachment(ref.filename(), "application/octet-stream", normalized));
            } catch (IllegalArgumentException ignored) {
                // 仅继承磁盘上真实存在的合法附件
            }
        }
        return found.isEmpty() ? List.of() : new ArrayList<>(found.values());
    }

    /** 查自家目录不用翻历史，第一次碰到继承的附件才去读引用表。 */
    private boolean isAccessibleReference(String sourceSessionId, String ownDir, Reference ref,
        AtomicReference<Set<Reference>> inheritedCache) {
        if (ref.owner().equals(ownDir)) return true;
        Set<Reference> inherited = inheritedCache.get();
        if (inherited == null) {
            inherited = retained(sourceSessionId);
            inheritedCache.set(inherited);
        }
        return inherited.contains(ref);
    }

    /** 工具传入的是完整路径：必须匹配本会话上传或历史中仍保留的同一个文件 */
    public Path resolvePath(String session, String path) {
        Reference reference = reference(path, root()).orElseThrow(() -> new IllegalArgumentException("无效的附件路径"));
        Checks.isTrue(reference.owner().equals(AttachmentService.storageDirectory(session))
            || retained(session).contains(reference), "附件不属于当前会话或已不再被引用");
        return attachments.resolveAttachment(reference.owner(), reference.filename());
    }

    /** 没有 SQLite 时，从事件和对话逐条还原同一份引用清单。 */
    private Set<Reference> retained(String sessionId) {
        if (sqlite != null) return readFromSqlite(sessionId);
        Set<Reference> result = new HashSet<>();
        List<String> ids = sessionId == null ? sessions.list().stream().map(Session::id).toList() : List.of(sessionId);
        for (String id : ids) {
            sessions.events(id).forEach(event -> {
                if (event.payload() instanceof RunStarted started) {
                    started.attachments().forEach(attachment -> add(result, attachment.path(), root()));
                }
            });
            collectMessages(result, conversations.load(id), root());
        }
        return result;
    }

    private Set<Reference> readFromSqlite(String sessionId) {
        try (Connection connection = sqlite.open()) {
            return read(connection, root(), mapper, sessionId);
        } catch (SQLException e) {
            throw new IllegalStateException("读取附件引用失败", e);
        }
    }

    private String root() {
        return attachments.root().toAbsolutePath().normalize().toString();
    }

    private static void collectMessages(Set<Reference> result, List<Message> messages, String root) {
        for (Message message : messages) {
            message.attachments().forEach(attachment -> add(result, attachment.path(), root));
        }
    }

    private static void add(Set<Reference> references, String path, String root) {
        reference(path, root).ifPresent(references::add);
    }

    /** 只认附件根目录下的“所属目录/文件名”，不能凭一个同名文件认领附件。 */
    static Optional<Reference> reference(String path, String root) {
        if (path == null || root.isBlank()) {
            return Optional.empty();
        }
        // 先统一两种路径分隔符，根目录末尾补斜杠，免得相同前缀也匹配。
        String value = path.replace('\\', '/');
        String prefix = root.replace('\\', '/') + "/";
        if (!value.startsWith(prefix)) {
            return Optional.empty();
        }
        // 多一层目录、空文件名和往上跳的路径一律不认。
        String[] parts = value.substring(prefix.length()).split("/", -1);
        if (parts.length == 2 && OWNER.matcher(parts[0]).matches() && !Set.of(".", "..").contains(parts[0])
            && FILENAME.matcher(parts[1]).matches()) {
            return Optional.of(new Reference(parts[0], parts[1]));
        }
        return Optional.empty();
    }
}
