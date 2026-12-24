package com.pilot.server.agent;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import com.pilot.core.flow.WorkflowRecordStore;
import com.pilot.core.session.model.Session;
import com.pilot.core.session.repository.SessionRepository;
import com.pilot.kit.util.Checks;

import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

/**
 * 会话 E2E 验收报告直览接口：校验会话存在性与路径边界后读取
 * {@code <workspace>/.pilot/workflows/<sessionId>/e2e-report.md}，与 {@code E2eSpecRunner.saveReport} 落盘路径一致。
 */
@RestController
@Slf4j
public class E2eReportController {

    static final int MAX_MARKDOWN_BYTES = 256 * 1024; // 单次返回报告最大字节上限（256KB）
    private static final String REPORT_FILE_NAME = "e2e-report.md"; // 固定报告文件名
    private static final String TRUNCATED_NOTICE = "\n\n…（报告超过 256KB 上限，已截断）"; // 超长截断提示文案
    private static final Pattern SAFE_SESSION_ID = Pattern.compile("[A-Za-z0-9._-]+"); // 安全会话标识字符集
    private static final Pattern STATS_LINE = Pattern
        .compile("通过\\s*`?(\\d+)`?\\s*/\\s*失败\\s*`?(\\d+)`?(?:\\s*/\\s*不可用\\s*`?(\\d+)`?)?\\s*/\\s*总计\\s*`?(\\d+)`?");
    private static final Pattern VERDICT_LINE = Pattern.compile("(?m)^-\\s*总结论：\\*\\*([^*]+)\\*\\*");
    private static final Pattern SCENARIO_STATUS_CELL =
        Pattern.compile("\\|\\s*\\*\\*(PASS|FAIL|UNAVAILABLE)\\*\\*\\s*\\|");

    /** 与前端 {@code E2eReportPayload} 精确对齐的 8 字段响应结构。 */
    public record E2eReportPayload(boolean available, String sessionId, boolean passed, int passedCount,
        int failedCount, int totalCount, String updatedAt, String markdown) {

        static E2eReportPayload unavailable(String sessionId) {
            return new E2eReportPayload(false, sessionId, false, 0, 0, 0, null, "");
        }
    }

    @Getter
    static class ParsedSummary {

        private final boolean passed; // 总结论是否全部通过
        private final int passedCount; // 通过场景数
        private final int failedCount; // 失败场景数
        private final int totalCount; // 总场景数

        ParsedSummary(boolean passed, int passedCount, int failedCount, int totalCount) {
            this.passed = passed;
            this.passedCount = passedCount;
            this.failedCount = failedCount;
            this.totalCount = totalCount;
        }
    }

    private final SessionRepository sessions; // 会话仓储

    public E2eReportController(SessionRepository sessions) {
        this.sessions = Checks.isNotNull(sessions, "sessions 不能为空");
    }

    /** 从会话自己的工作区读验收报告，把正文和通过情况一起交给界面。 */
    @GetMapping("/api/sessions/{sessionId}/e2e-report")
    public E2eReportPayload readE2eReport(@PathVariable String sessionId) {
        String cleanId = validateSessionId(sessionId);
        Session session = sessions.find(cleanId)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "没有这个会话：" + cleanId));
        // 会话存在也可能还没生成报告，和找不到会话分开处理。
        if (session.workspace() == null || session.workspace().isBlank()) {
            return E2eReportPayload.unavailable(session.id());
        }
        Path rawWorkspace = Path.of(session.workspace()).toAbsolutePath().normalize();
        if (!Files.isDirectory(rawWorkspace)) {
            return E2eReportPayload.unavailable(session.id());
        }
        try {
            Path reportFile = resolveSafeReportFile(rawWorkspace, session.id());
            if (reportFile == null) {
                return E2eReportPayload.unavailable(session.id());
            }
            // 先限制正文大小，再从实际返回的内容里提取汇总。
            String markdown = readMarkdownWithLimit(reportFile);
            String updatedAt = Files.getLastModifiedTime(reportFile).toInstant().toString();
            ParsedSummary summary = parseReportSummary(markdown);
            return new E2eReportPayload(true, session.id(), summary.isPassed(), summary.getPassedCount(),
                summary.getFailedCount(), summary.getTotalCount(), updatedAt, markdown);
        } catch (ResponseStatusException e) {
            throw e;
        } catch (IOException e) {
            log.warn("读取会话 {} 的 E2E 验收报告失败：{}", session.id(), e.getMessage());
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "读取 E2E 验收报告失败");
        }
    }

    /** 会话号要拿来拼目录，不能接受路径分隔符或上级目录写法。 */
    private static String validateSessionId(String raw) {
        String trimmed = raw == null ? "" : raw.strip();
        boolean valid = !trimmed.isEmpty() && !".".equals(trimmed) && !"..".equals(trimmed) && !trimmed.contains("..")
            && !trimmed.contains("/") && !trimmed.contains("\\") && trimmed.indexOf('\0') < 0
            && SAFE_SESSION_ID.matcher(trimmed).matches();
        Checks.isTrue(valid, () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "无效的会话 ID"));
        return trimmed;
    }

    /** 从工作区逐层找到报告，任何一层都不能借链接跳到目录外面。 */
    private static Path resolveSafeReportFile(Path rawWorkspace, String sessionId) throws IOException {
        Path realWorkspace = rawWorkspace.toRealPath();
        Path pilotDir = realWorkspace.resolve(".pilot");
        if (!verifyOptionalDirectory(realWorkspace, pilotDir)) {
            return null;
        }
        Path workflowsDir = pilotDir.resolve("workflows");
        if (!verifyOptionalDirectory(realWorkspace, workflowsDir)) {
            return null;
        }
        // 会话目录必须落在刚刚核对过的 workflows 目录里。
        Path realWorkflowsDir = workflowsDir.toRealPath();
        Path sessionDir = WorkflowRecordStore.workflowDir(realWorkspace, sessionId).normalize();
        Checks.isTrue(sessionDir.startsWith(realWorkflowsDir),
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "E2E 报告路径越界"));
        if (!verifyOptionalDirectory(realWorkflowsDir, sessionDir)) {
            return null;
        }
        Path realSessionDir = sessionDir.toRealPath();
        Path reportFile = realSessionDir.resolve(REPORT_FILE_NAME).normalize();
        Checks.isTrue(reportFile.startsWith(realSessionDir),
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "E2E 报告路径越界"));
        if (!Files.exists(reportFile, LinkOption.NOFOLLOW_LINKS)) {
            return null;
        }
        // 文件本身也可能是链接，不能只检查它的父目录。
        Checks.isTrue(!Files.isSymbolicLink(reportFile) && Files.isRegularFile(reportFile, LinkOption.NOFOLLOW_LINKS),
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "拒绝读取非普通文件或符号链接 E2E 报告"));
        Path realReport = reportFile.toRealPath();
        Checks.isTrue(realReport.startsWith(realSessionDir),
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "E2E 报告真实路径越界"));
        return realReport;
    }

    /** 目录还没创建可以等下次再查，目录存在但指向了别处就拒绝读取。 */
    private static boolean verifyOptionalDirectory(Path allowedRoot, Path dir) throws IOException {
        if (!Files.exists(dir, LinkOption.NOFOLLOW_LINKS)) {
            return false;
        }
        Checks.isTrue(
            !Files.isSymbolicLink(dir) && Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)
                && dir.toRealPath().startsWith(allowedRoot),
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "拒绝访问符号链接或越界目录"));
        return true;
    }

    /** 多读一个字节区分刚好读完和需要截断，截断时别留下半个汉字。 */
    private static String readMarkdownWithLimit(Path reportFile) throws IOException {
        try (InputStream in = Files.newInputStream(reportFile)) {
            byte[] buf = in.readNBytes(MAX_MARKDOWN_BYTES + 1);
            if (buf.length <= MAX_MARKDOWN_BYTES) {
                return new String(buf, StandardCharsets.UTF_8);
            }
            int safeLen = trimToUtf8Boundary(buf, MAX_MARKDOWN_BYTES);
            return new String(Arrays.copyOf(buf, safeLen), StandardCharsets.UTF_8) + TRUNCATED_NOTICE;
        }
    }

    // 向前回退不完整的 UTF-8 多字节尾序列，避免 256KB 硬截断切坏中文字符
    private static int trimToUtf8Boundary(byte[] buf, int maxLen) {
        int len = Math.min(buf.length, maxLen);
        int pos = len;
        while (pos > 0 && (buf[pos - 1] & 0xC0) == 0x80) {
            pos--;
        }
        if (pos == 0) {
            return len;
        }
        int lead = buf[pos - 1] & 0xFF;
        int expectedBytes = lead < 0x80 ? 1 : lead < 0xE0 ? 2 : lead < 0xF0 ? 3 : 4;
        return (len - (pos - 1)) < expectedBytes ? pos - 1 : len;
    }

    /** 先读报告里的统计行，旧报告没有统计行再从表格逐项数。 */
    static ParsedSummary parseReportSummary(String markdown) {
        if (markdown == null || markdown.isBlank()) return new ParsedSummary(false, 0, 0, 0);
        Matcher verdictMatcher = VERDICT_LINE.matcher(markdown);
        String verdict = verdictMatcher.find() ? verdictMatcher.group(1).strip() : "";
        Matcher statsMatcher = STATS_LINE.matcher(markdown);
        if (statsMatcher.find()) return parseStatsSummary(statsMatcher, verdict);
        return parseTableSummary(markdown, verdict);
    }

    /** 有场景未能执行时，即使失败数是零也不能报全部通过。 */
    private static ParsedSummary parseStatsSummary(Matcher statsMatcher, String verdict) {
        int passedCount = parseNonNegativeInt(statsMatcher.group(1));
        int failedCount = parseNonNegativeInt(statsMatcher.group(2));
        int unavailableCount = statsMatcher.group(3) == null ? 0 : parseNonNegativeInt(statsMatcher.group(3));
        int totalCount = parseNonNegativeInt(statsMatcher.group(4));
        boolean verdictAllowsPass = verdict.isEmpty() || "PASS".equalsIgnoreCase(verdict);
        boolean passed = verdictAllowsPass && totalCount > 0 && failedCount == 0 && unavailableCount == 0;
        return new ParsedSummary(passed, passedCount, failedCount, totalCount);
    }

    /** 旧版报告按场景的状态列统计，避免把正文里提到的 PASS 也算进去。 */
    private static ParsedSummary parseTableSummary(String markdown, String verdict) {
        int passedCount = 0;
        int failedCount = 0;
        int unavailableCount = 0;
        Matcher cellMatcher = SCENARIO_STATUS_CELL.matcher(markdown);
        while (cellMatcher.find()) {
            switch (cellMatcher.group(1)) {
                case "PASS" -> passedCount++;
                case "FAIL" -> failedCount++;
                default -> unavailableCount++;
            }
        }
        // 还要尊重报告写出的最终结论，不能仅凭表里没有失败就改判通过。
        int totalCount = passedCount + failedCount + unavailableCount;
        boolean verdictAllowsPass = verdict.isEmpty() || "PASS".equalsIgnoreCase(verdict);
        boolean passed = verdictAllowsPass && totalCount > 0 && failedCount == 0 && unavailableCount == 0;
        return new ParsedSummary(passed, passedCount, failedCount, totalCount);
    }

    private static int parseNonNegativeInt(String raw) {
        try {
            return Math.max(0, Integer.parseInt(raw.strip()));
        } catch (NumberFormatException e) {
            return 0;
        }
    }
}
