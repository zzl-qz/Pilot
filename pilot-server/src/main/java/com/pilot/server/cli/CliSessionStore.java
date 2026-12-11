package com.pilot.server.cli;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.pilot.core.message.Message;
import com.pilot.core.permission.PermissionMode;
import com.pilot.core.util.FileTrees;
import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;

import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * CLI 交互会话持久化仓库：按工作区保存在 {@code <workspace>/.pilot/cli-sessions/<sessionId>.json}，
 * 采用原子落盘与严格会话 ID 校验，支持 {@code --resume}、{@code --list-sessions} 与 {@code /rewind}。
 */
public final class CliSessionStore {
    private static final Logger log = LoggerFactory.getLogger(CliSessionStore.class);
    private static final Pattern SAFE_SESSION_ID = Pattern.compile("^[A-Za-z0-9_-]{1,64}$");
    private static final DateTimeFormatter ID_TIME_FORMAT =
        DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneOffset.UTC);
    private static final int MAX_TITLE_LENGTH = 60;

    private final Path sessionsDir;
    private final ObjectMapper mapper;

    /** 单轮问答快照。 */
    public record CliTurn(int turnIndex, String userPrompt, String assistantText, List<String> changedFiles,
        String timestamp) {
        public CliTurn {
            userPrompt = Copies.text(userPrompt);
            assistantText = Copies.text(assistantText);
            changedFiles = Copies.list(changedFiles);
            timestamp = Copies.text(timestamp);
        }
    }

    /** 持久化的完整 CLI 会话记录。 */
    public record CliSessionRecord(String sessionId, String workspace, String title, String model,
        String permissionMode, String reasoningEffort, String createdAt, String updatedAt, List<CliTurn> turns) {
        public CliSessionRecord {
            sessionId = Copies.text(sessionId);
            workspace = Copies.text(workspace);
            title = Copies.text(title);
            model = Copies.text(model);
            permissionMode = Copies.text(permissionMode);
            reasoningEffort = Copies.text(reasoningEffort);
            createdAt = Copies.text(createdAt);
            updatedAt = Copies.text(updatedAt);
            turns = Copies.list(turns);
        }

        public CliSessionRecord withSettings(PermissionMode mode, String effort) {
            String modeName = mode == null ? permissionMode : mode.name();
            String nextEffort = effort == null ? reasoningEffort : effort.strip();
            return new CliSessionRecord(sessionId, workspace, title, model, modeName, nextEffort, createdAt,
                Instant.now().toString(), turns);
        }
    }

    public CliSessionStore(Path sessionsDir) {
        Checks.isNotNull(sessionsDir, () -> new IllegalArgumentException("sessionsDir must not be null"));
        this.sessionsDir = sessionsDir.toAbsolutePath().normalize();
        this.mapper = JsonMapper.builder().build();
    }

    public static CliSessionStore forWorkspace(Path workspace) {
        Checks.isNotNull(workspace, () -> new IllegalArgumentException("workspace must not be null"));
        return new CliSessionStore(workspace.toAbsolutePath().normalize().resolve(".pilot").resolve("cli-sessions"));
    }

    public Path sessionsDir() {
        return sessionsDir;
    }

    public static String sanitizeSessionId(String raw) {
        String candidate = Checks.isNotBlank(raw, () -> new IllegalArgumentException("会话 ID 不能为空"));
        Checks.isTrue(SAFE_SESSION_ID.matcher(candidate).matches(),
            () -> new IllegalArgumentException("会话 ID 仅支持 1-64 位字母、数字、下划线或短横线：" + raw));
        return candidate;
    }

    public static boolean isValidSessionId(String raw) {
        return raw != null && SAFE_SESSION_ID.matcher(raw.strip()).matches();
    }

    public static String generateSessionId() {
        String shortRand = UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        return "cli-" + ID_TIME_FORMAT.format(Instant.now()) + "-" + shortRand;
    }

    public CliSessionRecord create(Path workspace, String model, PermissionMode permissionMode, String reasoningEffort)
        throws IOException {
        String now = Instant.now().toString();
        String workspaceText = workspace == null ? "" : workspace.toAbsolutePath().normalize().toString();
        String modeName = permissionMode == null ? PermissionMode.ASK.name() : permissionMode.name();
        CliSessionRecord record = new CliSessionRecord(generateSessionId(), workspaceText, "", Copies.text(model),
            modeName, Copies.text(reasoningEffort), now, now, List.of());
        return save(record);
    }

    public CliSessionRecord save(CliSessionRecord session) throws IOException {
        Checks.isNotNull(session, () -> new IllegalArgumentException("session must not be null"));
        String safeId = sanitizeSessionId(session.sessionId());
        String now = Instant.now().toString();
        String createdAt = session.createdAt().isBlank() ? now : session.createdAt();
        String updatedAt = session.updatedAt().isBlank() ? now : session.updatedAt();
        String title = deriveTitle(session.title(), session.turns());
        CliSessionRecord normalized = new CliSessionRecord(safeId, session.workspace(), title, session.model(),
            session.permissionMode(), session.reasoningEffort(), createdAt, updatedAt, session.turns());
        Path target = resolveSessionFile(safeId);
        String json = mapper.writerWithDefaultPrettyPrinter().writeValueAsString(normalized);
        FileTrees.writeAtomic(target, json + "\n");
        return normalized;
    }

    public Optional<CliSessionRecord> load(String sessionId) throws IOException {
        String safeId = sanitizeSessionId(sessionId);
        Path file = resolveSessionFile(safeId);
        if (!Files.isRegularFile(file)) {
            return Optional.empty();
        }
        String raw = Files.readString(file, StandardCharsets.UTF_8);
        try {
            CliSessionRecord record = mapper.readValue(raw, CliSessionRecord.class);
            return Optional.ofNullable(record);
        } catch (RuntimeException e) {
            throw new IOException("无法解析会话文件 " + file.getFileName() + "：" + e.getMessage(), e);
        }
    }

    public Optional<CliSessionRecord> loadLatest() throws IOException {
        List<CliSessionRecord> sessions = listSessions();
        return sessions.isEmpty() ? Optional.empty() : Optional.of(sessions.getFirst());
    }

    public List<CliSessionRecord> listSessions() throws IOException {
        if (!Files.isDirectory(sessionsDir)) {
            return List.of();
        }
        List<CliSessionRecord> records = new ArrayList<>();
        try (Stream<Path> stream = Files.list(sessionsDir)) {
            List<Path> files = stream
                .filter(path -> Files.isRegularFile(path) && path.getFileName().toString().endsWith(".json")).toList();
            for (Path file : files) {
                readSilently(file).ifPresent(records::add);
            }
        }
        records.sort(Comparator.comparing((CliSessionRecord r) -> parseInstant(r.updatedAt()))
            .thenComparing(r -> parseInstant(r.createdAt())).thenComparing(CliSessionRecord::sessionId).reversed());
        return List.copyOf(records);
    }

    public CliSessionRecord appendTurn(CliSessionRecord session, String userPrompt, String assistantText,
        List<String> changedFiles) throws IOException {
        Checks.isNotNull(session, () -> new IllegalArgumentException("session must not be null"));
        List<CliTurn> updatedTurns = new ArrayList<>(session.turns());
        int nextIndex = updatedTurns.size() + 1;
        String now = Instant.now().toString();
        updatedTurns.add(new CliTurn(nextIndex, userPrompt, assistantText, changedFiles, now));
        String title = deriveTitle(session.title(), updatedTurns);
        CliSessionRecord updated =
            new CliSessionRecord(session.sessionId(), session.workspace(), title, session.model(),
                session.permissionMode(), session.reasoningEffort(), session.createdAt(), now, updatedTurns);
        return save(updated);
    }

    /** 从会话尾部回退指定轮次并原子落盘，返回裁剪后的最新记录。 */
    public CliSessionRecord rewind(CliSessionRecord session, int turnsToDrop) throws IOException {
        Checks.isNotNull(session, () -> new IllegalArgumentException("session must not be null"));
        Checks.isTrue(turnsToDrop >= 1, () -> new IllegalArgumentException("回退轮数必须大于等于 1"));
        int keep = Math.max(0, session.turns().size() - turnsToDrop);
        List<CliTurn> remaining = new ArrayList<>(session.turns().subList(0, keep));
        String title = remaining.isEmpty() ? "" : deriveTitle(session.title(), remaining);
        CliSessionRecord updated = new CliSessionRecord(session.sessionId(), session.workspace(), title,
            session.model(), session.permissionMode(), session.reasoningEffort(), session.createdAt(),
            Instant.now().toString(), remaining);
        return save(updated);
    }

    /** 上下文压缩结果：保留最近几轮原样消息，并将更早轮次折叠为紧凑摘要。 */
    public record Compaction(boolean compacted, List<Message> messages, int beforeCount, int afterCount,
        int beforeChars, int afterChars) {
    }

    /** 将持久化轮次转换为可直接喂给 {@code AgentLoop.run(prompt, history, listener)} 的对话历史。 */
    public static List<Message> toConversationMessages(CliSessionRecord session) {
        if (session == null || session.turns().isEmpty()) {
            return List.of();
        }
        List<Message> messages = new ArrayList<>(session.turns().size() * 2);
        for (CliTurn turn : session.turns()) {
            if (!turn.userPrompt().isBlank()) {
                messages.add(Message.user(turn.userPrompt()));
            }
            if (!turn.assistantText().isBlank()) {
                messages.add(Message.assistant(turn.assistantText(), List.of()));
            } else if (!turn.changedFiles().isEmpty()) {
                messages.add(Message.assistant("（已修改文件：" + String.join(", ", turn.changedFiles()) + "）", List.of()));
            }
        }
        return List.copyOf(messages);
    }

    /** 压缩内存中较早的历史消息，仅保留最近 {@code keepRecentTurns} 轮完整对话。 */
    public static Compaction compactConversation(List<Message> history, int keepRecentTurns) {
        List<Message> safeHistory = history == null ? List.of() : history;
        int beforeChars = countChars(safeHistory);
        List<Integer> userTurnIndices = new ArrayList<>();
        for (int i = 0; i < safeHistory.size(); i++) {
            if (safeHistory.get(i).isRealUserTurn()) {
                userTurnIndices.add(i);
            }
        }
        if (userTurnIndices.size() <= keepRecentTurns) {
            return new Compaction(false, List.copyOf(safeHistory), safeHistory.size(), safeHistory.size(), beforeChars,
                beforeChars);
        }
        int splitIndex = userTurnIndices.get(userTurnIndices.size() - keepRecentTurns);
        String digest = summarizeMessages(safeHistory.subList(0, splitIndex));
        List<Message> compacted = new ArrayList<>();
        compacted.add(Message.user("[早期对话压缩摘要]\n" + digest));
        compacted.add(Message.assistant("已掌握上述早期上下文摘要，将继续处理后续问题。", List.of()));
        compacted.addAll(safeHistory.subList(splitIndex, safeHistory.size()));
        List<Message> result = List.copyOf(compacted);
        return new Compaction(true, result, safeHistory.size(), result.size(), beforeChars, countChars(result));
    }

    private static String summarizeMessages(List<Message> older) {
        StringBuilder sb = new StringBuilder();
        for (Message msg : older) {
            if (!"user".equals(msg.role()) && !"assistant".equals(msg.role())) {
                continue;
            }
            String text = msg.content().strip().replaceAll("\\s+", " ");
            if (text.isEmpty()) {
                continue;
            }
            int limit = "user".equals(msg.role()) ? 120 : 160;
            String snippet = text.length() <= limit ? text : text.substring(0, limit - 1) + "…";
            sb.append("- ").append(msg.role()).append(": ").append(snippet).append('\n');
            if (sb.length() >= 1800) {
                break;
            }
        }
        return sb.toString().strip();
    }

    private static int countChars(List<Message> messages) {
        int total = 0;
        for (Message msg : messages) {
            total += msg.content().length();
        }
        return total;
    }

    private Path resolveSessionFile(String safeId) {
        Path resolved = sessionsDir.resolve(safeId + ".json").normalize();
        Checks.isTrue(resolved.startsWith(sessionsDir), () -> new IllegalArgumentException("非法的会话路径：" + safeId));
        return resolved;
    }

    private Optional<CliSessionRecord> readSilently(Path file) {
        try {
            String raw = Files.readString(file, StandardCharsets.UTF_8);
            CliSessionRecord record = mapper.readValue(raw, CliSessionRecord.class);
            return record == null || record.sessionId().isBlank() ? Optional.empty() : Optional.of(record);
        } catch (IOException | RuntimeException e) {
            log.warn("跳过损坏的 CLI 会话文件 {}：{}", file.getFileName(), e.getMessage());
            return Optional.empty();
        }
    }

    private static String deriveTitle(String existingTitle, List<CliTurn> turns) {
        if (existingTitle != null && !existingTitle.isBlank()) {
            return existingTitle.strip();
        }
        if (turns == null || turns.isEmpty()) {
            return "";
        }
        String firstPrompt = turns.getFirst().userPrompt().strip().replaceAll("\\s+", " ");
        if (firstPrompt.length() <= MAX_TITLE_LENGTH) {
            return firstPrompt;
        }
        return firstPrompt.substring(0, MAX_TITLE_LENGTH - 1) + "…";
    }

    private static Instant parseInstant(String raw) {
        if (raw == null || raw.isBlank()) {
            return Instant.EPOCH;
        }
        try {
            return Instant.parse(raw.strip());
        } catch (DateTimeParseException e) {
            log.debug("CLI 会话时间戳解析失败，回落至 EPOCH：{}", raw);
            return Instant.EPOCH;
        }
    }
}
