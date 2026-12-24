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

import com.pilot.core.message.Message;
import com.pilot.core.permission.PermissionMode;
import com.pilot.core.util.FileTrees;
import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;

import lombok.extern.slf4j.Slf4j;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * CLI 交互会话持久化仓库：按工作区保存在 {@code <workspace>/.pilot/cli-sessions/<sessionId>.json}，
 * 采用原子落盘与严格会话 ID 校验，支持 {@code --resume}、{@code --list-sessions} 与 {@code /rewind}。
 */
@Slf4j
public class CliSessionStore {

    private static final Pattern SAFE_SESSION_ID = Pattern.compile("^[A-Za-z0-9_-]{1,64}$"); // 安全会话 ID 字符集
    private static final Pattern WHITESPACE = Pattern.compile("\\s+"); // 标题与摘要空白折叠正则
    private static final DateTimeFormatter ID_TIME_FORMAT =
        DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneOffset.UTC); // 会话 ID UTC 时间戳格式
    private static final int MAX_TITLE_LENGTH = 60; // 自动推导会话标题最大字符数

    private final Path sessionsDir; // 规范化后的会话存储目录
    private final ObjectMapper mapper; // 会话 JSON 编解码器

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

        /** 只改其中一项时，另一项传 null 就能保留原来的设置。 */
        public CliSessionRecord withSettings(PermissionMode mode, String effort) {
            String modeName = mode == null ? permissionMode : mode.name();
            String nextEffort = effort == null ? reasoningEffort : effort.strip();
            return new CliSessionRecord(sessionId, workspace, title, model, modeName, nextEffort, createdAt,
                Instant.now().toString(), turns);
        }
    }

    /** 上下文压缩结果：保留最近几轮原样消息，并将更早轮次折叠为紧凑摘要。 */
    public record Compaction(boolean compacted, List<Message> messages, int beforeCount, int afterCount,
        int beforeChars, int afterChars) {
    }

    public CliSessionStore(Path sessionsDir) {
        this.sessionsDir = Checks.isNotNull(sessionsDir, "sessionsDir 不能为空").toAbsolutePath().normalize();
        this.mapper = JsonMapper.builder().build();
    }

    public static CliSessionStore forWorkspace(Path workspace) {
        Path root = Checks.isNotNull(workspace, "workspace 不能为空").toAbsolutePath().normalize();
        return new CliSessionStore(root.resolve(".pilot").resolve("cli-sessions"));
    }

    public Path sessionsDir() {
        return sessionsDir;
    }

    /** 会话 ID 还要用作文件名，不能夹带目录分隔符或相对路径。 */
    public static String sanitizeSessionId(String raw) {
        String candidate = Checks.isNotBlank(raw, "会话 ID 不能为空");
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

    /** 还没开始提问就先保存空会话，用户马上退出也有 ID 能恢复。 */
    public CliSessionRecord create(Path workspace, String model, PermissionMode permissionMode, String reasoningEffort)
        throws IOException {
        String now = Instant.now().toString();
        String workspaceText = workspace == null ? "" : workspace.toAbsolutePath().normalize().toString();
        String modeName = permissionMode == null ? PermissionMode.ASK.name() : permissionMode.name();
        CliSessionRecord record = new CliSessionRecord(generateSessionId(), workspaceText, "", Copies.text(model),
            modeName, Copies.text(reasoningEffort), now, now, List.of());
        return save(record);
    }

    /** 补齐缺少的标题和时间后再整体替换文件，避免读到半份记录。 */
    public CliSessionRecord save(CliSessionRecord session) throws IOException {
        Checks.isNotNull(session, "session 不能为空");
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

    /** 指定 ID 找不到返回空，文件存在却读坏了则要明确报错。 */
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

    /** 按最近一次保存时间倒序排列，恢复 latest 取的就是第一条。 */
    public List<CliSessionRecord> listSessions() throws IOException {
        if (!Files.isDirectory(sessionsDir)) {
            return List.of();
        }
        List<CliSessionRecord> records = new ArrayList<>();
        try (Stream<Path> stream = Files.list(sessionsDir)) {
            List<Path> files = stream
                .filter(path -> Files.isRegularFile(path) && path.getFileName().toString().endsWith(".json")).toList();
            // 单个文件损坏时跳过它，其余会话仍能列出来。
            for (Path file : files) {
                readSilently(file).ifPresent(records::add);
            }
        }
        // 更新时间相同再按创建时间和 ID 排，免得每次展示的顺序不一样。
        records.sort(Comparator.comparing((CliSessionRecord r) -> parseInstant(r.updatedAt()))
            .thenComparing(r -> parseInstant(r.createdAt())).thenComparing(CliSessionRecord::sessionId).reversed());
        return List.copyOf(records);
    }

    /** 一次保存一问一答和这轮改过的文件，轮号从 1 开始。 */
    public CliSessionRecord appendTurn(CliSessionRecord session, String userPrompt, String assistantText,
        List<String> changedFiles) throws IOException {
        Checks.isNotNull(session, "session 不能为空");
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
        Checks.isNotNull(session, "session 不能为空");
        Checks.isTrue(turnsToDrop >= 1, "回退轮数必须大于等于 1");
        int keep = Math.max(0, session.turns().size() - turnsToDrop);
        List<CliTurn> remaining = new ArrayList<>(session.turns().subList(0, keep));
        String title = remaining.isEmpty() ? "" : deriveTitle(session.title(), remaining);
        CliSessionRecord updated = new CliSessionRecord(session.sessionId(), session.workspace(), title,
            session.model(), session.permissionMode(), session.reasoningEffort(), session.createdAt(),
            Instant.now().toString(), remaining);
        return save(updated);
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
                // 只有改动没有回复正文时，至少让下一轮知道动过哪些文件。
                messages.add(Message.assistant("（已修改文件：" + String.join(", ", turn.changedFiles()) + "）", List.of()));
            }
        }
        return List.copyOf(messages);
    }

    /** 压缩内存中较早的历史消息，仅保留最近 {@code keepRecentTurns} 轮完整对话。 */
    public static Compaction compactConversation(List<Message> history, int keepRecentTurns) {
        List<Message> safeHistory = history == null ? List.of() : history;
        int beforeChars = countChars(safeHistory);
        // 按用户真正发问的位置切，别把一次提问中的工具消息算成多轮。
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
        // 最近几轮原样保留，更早的内容才换成摘要。
        int splitIndex = userTurnIndices.get(userTurnIndices.size() - keepRecentTurns);
        String digest = summarizeMessages(safeHistory.subList(0, splitIndex));
        List<Message> compacted = new ArrayList<>();
        compacted.add(Message.user("[早期对话压缩摘要]\n" + digest));
        compacted.add(Message.assistant("已掌握上述早期上下文摘要，将继续处理后续问题。", List.of()));
        compacted.addAll(safeHistory.subList(splitIndex, safeHistory.size()));
        List<Message> result = List.copyOf(compacted);
        return new Compaction(true, result, safeHistory.size(), result.size(), beforeChars, countChars(result));
    }

    /** 从旧对话里摘出每次提问和回答的开头，不再带回工具输出。 */
    private static String summarizeMessages(List<Message> older) {
        StringBuilder sb = new StringBuilder();
        for (Message msg : older) {
            if (!"user".equals(msg.role()) && !"assistant".equals(msg.role())) {
                continue;
            }
            String text = WHITESPACE.matcher(msg.content().strip()).replaceAll(" ");
            if (text.isEmpty()) {
                continue;
            }
            // 单条先截短，避免第一条长回复占完整份摘要。
            int limit = "user".equals(msg.role()) ? 120 : 160;
            String snippet = text.length() <= limit ? text : text.substring(0, limit - 1) + "…";
            sb.append("- ").append(msg.role()).append(": ").append(snippet).append('\n');
            // 每摘完一条再判断是否够长，保留这一条的完整片段。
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

    /** 浏览列表时遇到坏文件只记下文件名和原因，不打断其他会话的读取。 */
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

    /** 已有标题就沿用，首次提问时才从问题里截一行作标题。 */
    private static String deriveTitle(String existingTitle, List<CliTurn> turns) {
        if (existingTitle != null && !existingTitle.isBlank()) {
            return existingTitle.strip();
        }
        if (turns == null || turns.isEmpty()) {
            return "";
        }
        String firstPrompt = WHITESPACE.matcher(turns.getFirst().userPrompt().strip()).replaceAll(" ");
        if (firstPrompt.length() <= MAX_TITLE_LENGTH) {
            return firstPrompt;
        }
        return firstPrompt.substring(0, MAX_TITLE_LENGTH - 1) + "…";
    }

    /** 旧记录的时间缺失或格式不对时按很早的时间排，避免抢到最近会话的位置。 */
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
