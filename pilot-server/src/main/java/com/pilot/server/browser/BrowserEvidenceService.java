package com.pilot.server.browser;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.regex.Pattern;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import com.pilot.core.browser.BrowserEvidenceRecord;
import com.pilot.core.browser.BrowserEvidenceRecorder;
import com.pilot.core.tool.runtime.ToolArtifacts;
import com.pilot.core.util.ListenerList;
import com.pilot.kit.util.Checks;
import com.pilot.server.store.PilotDataDir;

import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import lombok.extern.slf4j.Slf4j;

/**
 * 浏览器宿主机证据持久化与检索服务：按会话保存在 dataDir/browser-evidence/<sessionId>.json，
 * 供实时面板回看、截图定位反馈与交付汇总使用。
 */
@Service
@Slf4j
public class BrowserEvidenceService implements BrowserEvidenceRecorder {

    static final int MAX_RECORDS_PER_SESSION = 200; // 单会话最多保留的证据条数

    private static final int LOCK_STRIPES = 256; // 按会话分片锁槽位数
    private static final Pattern UNSAFE_SESSION_CHAR = Pattern.compile("[^A-Za-z0-9._-]"); // 会话文件名非法字符
    private static final TypeReference<List<BrowserEvidenceRecord>> RECORD_LIST = new TypeReference<>() {};

    private final Path directory; // 证据文件落盘根目录
    private final ObjectMapper mapper; // JSON 编解码器
    private final Object[] locks = new Object[LOCK_STRIPES]; // 会话级分片互斥锁
    private final ListenerList<Consumer<BrowserEvidenceRecord>> listeners = new ListenerList<>(); // 证据增量订阅者

    @Autowired
    public BrowserEvidenceService(PilotDataDir dataDir, ObjectMapper mapper) {
        this(Checks.isNotNull(dataDir, "PilotDataDir 不能为空").file("browser-evidence"), mapper);
    }

    public BrowserEvidenceService(Path directory, ObjectMapper mapper) {
        this.directory = Checks.isNotNull(directory, "证据目录不能为空").toAbsolutePath().normalize();
        this.mapper = Checks.isNotNull(mapper, "ObjectMapper 不能为空");
        Arrays.setAll(locks, ignored -> new Object());
    }

    public void addListener(Consumer<BrowserEvidenceRecord> listener) {
        listeners.add(listener);
    }

    public void removeListener(Consumer<BrowserEvidenceRecord> listener) {
        listeners.remove(listener);
    }

    /** 把这次操作追加到对话记录里，超过上限就从最早的一条开始丢。 */
    @Override
    public void record(BrowserEvidenceRecord record) {
        if (record == null || record.sessionId().isBlank()) {
            return;
        }
        String sessionId = record.sessionId();
        // 同一个对话共用一份文件，读旧记录和写回新记录要一起加锁，免得两次操作互相覆盖。
        synchronized (lockFor(sessionId)) {
            List<BrowserEvidenceRecord> entries = new ArrayList<>(readAll(sessionId));
            entries.add(record);
            if (entries.size() > MAX_RECORDS_PER_SESSION) {
                entries = new ArrayList<>(entries.subList(entries.size() - MAX_RECORDS_PER_SESSION, entries.size()));
            }
            writeAll(sessionId, entries);
        }
        // 先放开锁再通知页面，免得某个订阅者响应慢，连下一次保存也得等。
        listeners.broadcast(listener -> listener.accept(record));
    }

    /** 按时间倒序查询指定会话（可选按 runId 过滤）的证据记录 */
    public List<BrowserEvidenceRecord> list(String sessionId, String runId, int limit) {
        if (sessionId == null || sessionId.isBlank()) {
            return List.of();
        }
        List<BrowserEvidenceRecord> all;
        synchronized (lockFor(sessionId)) {
            all = readAll(sessionId);
        }
        // 先筛出这次任务的记录，再取最新几条，否则别的任务会挤掉结果。
        String runFilter = runId == null ? "" : runId.strip();
        List<BrowserEvidenceRecord> filtered =
            all.stream().filter(item -> runFilter.isEmpty() || runFilter.equals(item.runId()))
                .sorted(Comparator.comparing(BrowserEvidenceRecord::timestamp).reversed()).toList();
        int cap = limit <= 0 ? filtered.size() : Math.min(limit, filtered.size());
        return List.copyOf(filtered.subList(0, cap));
    }

    /** 按证据 ID 查找单条证据记录 */
    public Optional<BrowserEvidenceRecord> find(String sessionId, String evidenceId) {
        if (sessionId == null || sessionId.isBlank() || evidenceId == null || evidenceId.isBlank()) {
            return Optional.empty();
        }
        synchronized (lockFor(sessionId)) {
            return readAll(sessionId).stream().filter(item -> evidenceId.equals(item.id())).findFirst();
        }
    }

    /** 仅允许读取属于本会话证据记录且真实落在受控产物目录下的截图文件 */
    public Optional<Path> resolveScreenshot(String sessionId, String evidenceId) {
        return resolveArtifact(sessionId, evidenceId, BrowserEvidenceRecord::screenshotPath);
    }

    /** 仅允许读取属于本会话证据记录且真实落在受控产物目录下的过程录像文件 */
    public Optional<Path> resolveRecording(String sessionId, String evidenceId) {
        return resolveArtifact(sessionId, evidenceId, BrowserEvidenceRecord::recordingPath);
    }

    /** 汇总本会话证据统计（可读取截图数、录像数、下载数、异常数、人工接管数与被拦截来源） */
    public Map<String, Object> summary(String sessionId, String runId) {
        List<BrowserEvidenceRecord> entries = list(sessionId, runId, 0);
        int screenshots = 0;
        int recordings = 0;
        int downloads = 0;
        int errors = 0;
        int handoffs = 0;
        Set<String> blockedOrigins = new LinkedHashSet<>();
        for (BrowserEvidenceRecord item : entries) {
            // 截图可能已清理，只有现在还能打开的才算数。
            if (availableArtifact(item.screenshotPath()).isPresent()) {
                screenshots++;
            }
            if (!item.recordingPath().isBlank()) {
                recordings++;
            }
            if (!item.downloadName().isBlank() || !item.downloadPath().isBlank()) {
                downloads++;
            }
            // 一条记录可能同时有页面报错和请求失败，出错次数按记录算一次。
            if ("error".equals(item.status()) || "blocked".equals(item.status()) || item.consoleErrors() > 0
                || item.pageErrors() > 0 || item.failedRequests() > 0) {
                errors++;
            }
            if ("handoff".equals(item.action()) || !item.gateKind().isBlank()) {
                handoffs++;
            }
            // 同一个来源即使被拦多次，列表里也只显示一次。
            blockedOrigins.addAll(item.blockedOrigins());
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("total", entries.size());
        result.put("screenshots", screenshots);
        result.put("recordings", recordings);
        result.put("downloads", downloads);
        result.put("errors", errors);
        result.put("handoffs", handoffs);
        result.put("blockedOrigins", List.copyOf(blockedOrigins));
        return result;
    }

    /** 删除指定会话的全部证据落盘文件 */
    public void deleteBySession(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return;
        }
        synchronized (lockFor(sessionId)) {
            try {
                Files.deleteIfExists(fileFor(sessionId));
            } catch (IOException e) {
                log.warn("删除浏览器证据失败 session={}: {}", sessionId, e.getMessage());
            }
        }
    }

    private Optional<Path> resolveArtifact(String sessionId, String evidenceId,
        Function<BrowserEvidenceRecord, String> extractor) {
        return find(sessionId, evidenceId).map(extractor).flatMap(this::availableArtifact);
    }

    /** 历史记录里的路径只作线索，下载前还要确认文件现在在哪儿。 */
    private Optional<Path> availableArtifact(String rawPath) {
        if (rawPath == null || rawPath.isBlank()) {
            return Optional.empty();
        }
        try {
            Path candidate = Path.of(rawPath).toAbsolutePath().normalize();
            // 截图可能存在会话记录目录，也可能存在浏览器工具的产物目录。
            Path root = candidate.startsWith(directory) ? directory
                : ToolArtifacts.directory("browser").toAbsolutePath().normalize();
            if (!candidate.startsWith(root) || !Files.isRegularFile(candidate)) {
                return Optional.empty();
            }
            // 跟着软链接走到实际文件后再查一次，不能跳到允许的目录以外。
            Path actual = candidate.toRealPath();
            return actual.startsWith(root.toRealPath()) ? Optional.of(candidate) : Optional.empty();
        } catch (IOException | IllegalArgumentException | SecurityException ignored) {
            return Optional.empty();
        }
    }

    /** 列表丢失或损坏时先让页面显示空记录，读取异常留在日志里。 */
    private List<BrowserEvidenceRecord> readAll(String sessionId) {
        Path file = fileFor(sessionId);
        if (!Files.isRegularFile(file)) {
            return List.of();
        }
        try {
            List<BrowserEvidenceRecord> loaded = mapper.readValue(file.toFile(), RECORD_LIST);
            return loaded == null ? List.of() : loaded;
        } catch (RuntimeException e) {
            log.warn("读取浏览器证据失败 {}: {}", file, e.getMessage());
            return List.of();
        }
    }

    /** 整份记录写完再替换旧文件，避免读到半份 JSON。 */
    private void writeAll(String sessionId, List<BrowserEvidenceRecord> records) {
        try {
            Files.createDirectories(directory);
            Path target = fileFor(sessionId);
            Path temp = target.resolveSibling(target.getFileName() + ".tmp");
            mapper.writerWithDefaultPrettyPrinter().writeValue(temp.toFile(), records);
            Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            log.warn("写入浏览器证据失败 session={}: {}", sessionId, e.getMessage());
        }
    }

    /** 会话编号只能用来拼文件名，不能决定存放目录。 */
    private Path fileFor(String sessionId) {
        String safe = UNSAFE_SESSION_CHAR.matcher(sessionId).replaceAll("_");
        Path file = directory.resolve(safe + ".json").toAbsolutePath().normalize();
        Checks.isTrue(file.startsWith(directory), "非法会话编号: " + sessionId);
        return file;
    }

    private Object lockFor(String sessionId) {
        return locks[Math.floorMod(sessionId.hashCode(), locks.length)];
    }
}
