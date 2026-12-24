package com.pilot.core.browser;

import com.pilot.core.browser.BrowserCommand.OutputPathResolution;
import com.pilot.core.permission.SensitiveFileGuard;
import com.pilot.core.tool.ToolSupport;
import com.pilot.core.tool.runtime.ToolArtifacts;
import com.pilot.core.workspace.PathValidator;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 浏览器文件安全校验工具：负责截图输出路径校验、上传文件限制与敏感性判定、以及高风险下载扩展名识别
 */
@Slf4j
final class BrowserCommandFiles {

    private static final int MAX_UPLOAD_FILES = 10; // 单次上传最大文件数
    private static final Set<String> SENSITIVE_UPLOAD_EXACT_NAMES =
            Set.of(".env", "id_rsa", "id_ed25519", "id_dsa", "id_ecdsa", ".npmrc", ".netrc", ".pypirc");
    private static final Set<String> SENSITIVE_UPLOAD_EXTENSIONS =
            Set.of(".pem", ".key", ".p12", ".pfx", ".jks", ".keystore");
    private static final Pattern EXTENSION_TOKEN_PATTERN =
            Pattern.compile("\\.([a-z0-9]{2,10})(?=$|[\\s?&#\"')\\]>,;])", Pattern.CASE_INSENSITIVE);
    private static final Set<String> SENSITIVE_DOWNLOAD_EXTENSIONS = Set.of(
            "exe", "msi", "msp", "dmg", "pkg", "deb", "rpm", "apk", "app", "appimage", "sh", "bash", "zsh", "bat",
            "cmd", "ps1", "psm1", "js", "jse", "mjs", "vbs", "vbe", "jar", "scr", "dll", "sys", "iso", "img", "lnk",
            "hta", "reg", "zip", "tar", "gz", "tgz", "7z", "rar", "bz2", "xz", "docm", "xlsm", "pptm", "pdf", "pem",
            "key", "p12", "pfx", "cer", "crt", "ovpn", "env", "sql", "db", "sqlite");
    private static final Set<String> SAFE_DOWNLOAD_EXTENSIONS =
            Set.of("txt", "csv", "json", "png", "jpg", "jpeg", "gif", "webp", "svg", "md", "log", "xml", "yaml", "yml");
    private static final Map<String, String> SCREENSHOT_OUTPUT_FORMATS =
            Map.of(".png", "png", ".jpg", "jpg", ".jpeg", "jpg");

    private enum DownloadHintRisk {
        SENSITIVE, SAFE, UNKNOWN
    }

    private enum PrefixMatch {
        MATCHED, NOT_MATCHED, FAILED
    }

    private BrowserCommandFiles() {
    }

    // 拷贝截图参数（整页/标注）并校验可选工作区输出路径
    static String screenshot(Map<String, Object> args, Map<String, Object> command, PathValidator paths) {
        BrowserCommandArgs.copyFlag(args, command, "fullPage");
        BrowserCommandArgs.copyFlag(args, command, "annotate");
        return resolveScreenshotOutputPath(args, paths).error();
    }

    /**
     * 校验并解析 screenshot 可选的 workspace 输出路径；未传时返回空目标且无错误
     */
    static OutputPathResolution resolveScreenshotOutputPath(Map<String, Object> args, PathValidator paths) {
        // 未传 outputPath 时直接放行，截图只保存在临时产物目录
        if (args == null || !args.containsKey("outputPath") || args.get("outputPath") == null) {
            return new OutputPathResolution(null, null);
        }
        Object rawObj = args.get("outputPath");
        if (!(rawObj instanceof String rawStr) || rawStr.isBlank()) {
            return new OutputPathResolution(null, "screenshot 的 outputPath 必须是非空字符串");
        }
        String raw = rawStr.strip();
        if (paths == null) {
            return new OutputPathResolution(null, "当前会话未配置工作区，无法保存 outputPath");
        }

        // 先用工作区路径校验器解出可写叶节点，再逐层拦掉符号链接（防借 symlink 写穿工作区）
        Path resolved;
        try {
            resolved = paths.resolveWritableLeaf(raw);
        } catch (RuntimeException e) {
            return new OutputPathResolution(null, "screenshot 的 outputPath 必须在工作区内且可写：" + e.getMessage());
        }
        if (resolved.getParent() == null) {
            return new OutputPathResolution(null, "screenshot 的 outputPath 路径非法：" + raw);
        }
        if (containsSymlinkUnderWorkspace(paths, raw, resolved)) {
            return new OutputPathResolution(null, "screenshot 的 outputPath 不允许包含符号链接：" + raw);
        }

        // 依次拦敏感文件、既有目录以及不支持的扩展名
        SensitiveFileGuard.WorkspaceGuard guard = SensitiveFileGuard.forWorkspace(paths.root());
        if (guard.checkFile(raw, resolved).blocked()) {
            return new OutputPathResolution(null, "screenshot 的 outputPath 命中敏感或忽略文件保护规则，禁止写入：" + raw);
        }
        if (Files.exists(resolved, LinkOption.NOFOLLOW_LINKS)
                && !Files.isRegularFile(resolved, LinkOption.NOFOLLOW_LINKS)) {
            return new OutputPathResolution(null, "screenshot 的 outputPath 必须是普通文件路径，不能指向目录：" + raw);
        }
        if (screenshotOutputExtension(resolved) == null) {
            return new OutputPathResolution(null, "screenshot 的 outputPath 仅支持 .png、.jpg 或 .jpeg 文件：" + raw);
        }
        return new OutputPathResolution(resolved, null);
    }

    // 识别合法截图输出扩展名并归一化成 png / jpg；不合法（含纯 ".png" 无主名）返回 null
    static String screenshotOutputExtension(Path path) {
        if (path == null || path.getFileName() == null) {
            return null;
        }
        String name = path.getFileName().toString().toLowerCase(Locale.ROOT);
        for (Map.Entry<String, String> entry : SCREENSHOT_OUTPUT_FORMATS.entrySet()) {
            String ext = entry.getKey();
            if (name.length() > ext.length() && name.endsWith(ext)) {
                return entry.getValue();
            }
        }
        return null;
    }

    /**
     * upload：数量与大小有上限，每个文件都要解析成工作区或产物目录内的普通文件
     */
    static String upload(Map<String, Object> args, Map<String, Object> command, PathValidator paths) {
        List<String> files = BrowserCommandArgs.strings(args.get("files"));
        if (files.isEmpty()) return "upload 需要 files";
        if (files.size() > MAX_UPLOAD_FILES) return "upload 一次最多 " + MAX_UPLOAD_FILES + " 个文件";
        List<String> resolved = new ArrayList<>();
        long[] totalBytes = {0L};
        for (String file : files) {
            String error = appendUploadFile(paths, file, resolved, totalBytes);
            if (error != null) return error;
        }
        command.put("files", resolved);
        return null;
    }

    // 检查待上传文件里是否包含任意敏感文件（先按路径名快速查，再结合工作区规则细查）
    static boolean hasSensitiveUploadFile(Map<String, Object> args, PathValidator paths) {
        if (args == null) return false;
        SensitiveFileGuard.WorkspaceGuard guard =
                paths == null ? null : SensitiveFileGuard.forWorkspace(paths.root());
        for (String raw : BrowserCommandArgs.strings(args.get("files"))) {
            if (isSensitiveUploadPath(raw)) return true;
            if (isSensitiveResolvedUpload(paths, guard, raw)) return true;
        }
        return false;
    }

    /**
     * 校验 upload 的全部文件均严格位于工作区内且不属于敏感文件，供本地回环自治围栏判定使用
     */
    static boolean areAllWorkspaceNonSensitiveUploadFiles(Map<String, Object> args, PathValidator paths) {
        if (args == null || paths == null) return false;
        List<String> files = BrowserCommandArgs.strings(args.get("files"));
        if (files.isEmpty() || files.size() > MAX_UPLOAD_FILES) return false;
        SensitiveFileGuard.WorkspaceGuard guard = SensitiveFileGuard.forWorkspace(paths.root());
        for (String raw : files) {
            if (!isWorkspaceNonSensitiveUploadFile(paths, guard, raw)) return false;
        }
        return true;
    }

    // 把待上传文件列表格式化为“路径 (大小)”摘要，供审批弹窗展示给用户核对
    static List<String> uploadSummaries(Map<String, Object> args, PathValidator paths) {
        if (args == null || paths == null) return List.of();
        List<String> summaries = new ArrayList<>();
        for (String raw : BrowserCommandArgs.strings(args.get("files"))) {
            summaries.add(formatUploadSummary(paths, raw));
        }
        return List.copyOf(summaries);
    }

    /**
     * 判断下载目标是否属于需要人工审批的高风险类型；仅当本机页面明确下载纯文本/图片/结构化数据时返回 false
     */
    static boolean isSensitiveDownloadTarget(Map<String, Object> args, String targetUrl) {
        boolean foundSafe = false;
        for (String hint : collectDownloadHints(args, targetUrl)) {
            DownloadHintRisk risk = classifyDownloadHint(hint);
            if (risk == DownloadHintRisk.SENSITIVE) return true;
            if (risk == DownloadHintRisk.SAFE) foundSafe = true;
        }
        if (BrowserCommandUrls.isExternalUrl(targetUrl) || (args != null && Boolean.TRUE.equals(args.get("external")))) {
            return true;
        }
        return !foundSafe;
    }

    // 解析单个待上传文件并累计总大小，校验单文件 25MiB 和总计 50MiB 上限
    private static String appendUploadFile(PathValidator paths, String file, List<String> resolved, long[] totalBytes) {
        try {
            // 只允许普通文件，避免把目录或设备文件传给 Playwright
            Path path = uploadable(paths, file);
            if (!Files.isRegularFile(path)) return "文件不存在或不是普通文件: " + file;

            // 单文件与累计总大小双上限校验
            long size = Files.size(path);
            if (size > BrowserCommand.MAX_UPLOAD_FILE_BYTES) return "文件超过单文件上传上限（25 MiB）: " + file;
            totalBytes[0] += size;
            if (totalBytes[0] > BrowserCommand.MAX_UPLOAD_TOTAL_BYTES) return "上传文件总大小超过上限（50 MiB）";
            resolved.add(path.toString());
            return null;
        } catch (IOException e) {
            return "无法读取文件大小: " + file;
        } catch (RuntimeException e) {
            return "文件不在工作区内或不可读: " + file;
        }
    }

    // 解析出工作区真实路径后，再走一遍敏感路径与工作区忽略规则检查
    private static boolean isSensitiveResolvedUpload(PathValidator paths, SensitiveFileGuard.WorkspaceGuard guard,
            String raw) {
        if (paths == null) return false;
        try {
            Path resolved = paths.resolve(raw);
            return isSensitiveUploadPath(resolved.toString())
                    || (guard != null && guard.checkFile(raw, resolved).blocked());
        } catch (RuntimeException e) {
            log.debug("跳过无法在工作区内解析的上传敏感性检查路径：{}", raw, e);
            return false;
        }
    }

    // 判断单个上传文件是否严格在工作区内且非敏感（解析失败一律按不安全处理）
    private static boolean isWorkspaceNonSensitiveUploadFile(PathValidator paths,
            SensitiveFileGuard.WorkspaceGuard guard, String raw) {
        if (isSensitiveUploadPath(raw)) return false;
        try {
            Path resolved = paths.resolve(raw);
            return !isSensitiveUploadPath(resolved.toString()) && !guard.checkFile(raw, resolved).blocked();
        } catch (RuntimeException e) {
            return false;
        }
    }

    // 格式化单文件的人类可读大小摘要，读不到大小时原样退回路径文本
    private static String formatUploadSummary(PathValidator paths, String raw) {
        try {
            Path resolved = uploadable(paths, raw);
            if (!Files.isRegularFile(resolved)) return raw;
            long bytes = Files.size(resolved);
            String sizeText = bytes >= 1024 * 1024
                    ? String.format(Locale.ROOT, "%.1f MiB", bytes / (1024.0 * 1024.0))
                    : Math.max(1L, Math.round(bytes / 1024.0)) + " KiB";
            return raw + " (" + sizeText + ")";
        } catch (IOException | RuntimeException ignored) {
            // 展示原始路径，避免 approvalDescription 抛异常
            return raw;
        }
    }

    // 从参数与目标 URL 中收集可能暴露下载文件类型的文本线索
    private static List<String> collectDownloadHints(Map<String, Object> args, String targetUrl) {
        List<String> hints = new ArrayList<>();
        if (args != null) appendArgDownloadHints(args, hints);
        if (targetUrl != null && !targetUrl.isBlank()) hints.add(targetUrl.strip());
        return hints;
    }

    // 抽取可能带文件扩展名的参数字段
    private static void appendArgDownloadHints(Map<String, Object> args, List<String> hints) {
        for (String key : List.of("filename", "targetText", "selector", "url", "expected_url")) {
            String value = ToolSupport.stringArg(args, key);
            if (value != null) hints.add(value);
        }
    }

    // 从线索文本里提取所有扩展名：只要出现一个高危扩展名就立刻判 SENSITIVE
    private static DownloadHintRisk classifyDownloadHint(String hint) {
        DownloadHintRisk risk = DownloadHintRisk.UNKNOWN;
        Matcher matcher = EXTENSION_TOKEN_PATTERN.matcher(hint);
        while (matcher.find()) {
            String ext = matcher.group(1).toLowerCase(Locale.ROOT);
            if (SENSITIVE_DOWNLOAD_EXTENSIONS.contains(ext)) return DownloadHintRisk.SENSITIVE;
            if (SAFE_DOWNLOAD_EXTENSIONS.contains(ext)) risk = DownloadHintRisk.SAFE;
        }
        return risk;
    }

    // 沿工作区根路径逐段往下检查，只要路径本身或中间任一目录是符号链接就拦截
    private static boolean containsSymlinkUnderWorkspace(PathValidator paths, String raw, Path resolved) {
        if (Files.isSymbolicLink(resolved)) {
            return true;
        }

        // 先定位该路径归属哪个工作区根，再逐级拼路径检查 isSymbolicLink
        Path given = paths.root().getFileSystem().getPath(raw);
        Path normalized = (given.isAbsolute() ? given : paths.root().resolve(given)).normalize();
        Path base = findOwningPrefix(normalized, paths.roots());
        if (base == null) {
            return false;
        }
        Path cursor = base;
        for (Path segment : base.relativize(normalized)) {
            cursor = cursor.resolve(segment);
            if (Files.isSymbolicLink(cursor)) {
                return true;
            }
        }
        return false;
    }

    // 找出 normalized 路径对应的工作区根前缀（兼容 macOS /var -> /private/var 等祖先真实路径别名）
    private static Path findOwningPrefix(Path normalized, List<Path> roots) {
        for (Path root : roots) {
            if (normalized.startsWith(root)) return root;
        }
        for (Path ancestor = normalized.getParent(); ancestor != null; ancestor = ancestor.getParent()) {
            PrefixMatch match = matchAncestorRoot(ancestor, roots);
            if (match == PrefixMatch.MATCHED) return ancestor;
            if (match == PrefixMatch.FAILED) return null;
        }
        return null;
    }

    // 比对已存在的祖先目录真实路径是否落在允许的工作区根列表中
    private static PrefixMatch matchAncestorRoot(Path ancestor, List<Path> roots) {
        if (!Files.exists(ancestor, LinkOption.NOFOLLOW_LINKS)) return PrefixMatch.NOT_MATCHED;
        try {
            return roots.contains(ancestor.toRealPath()) ? PrefixMatch.MATCHED : PrefixMatch.NOT_MATCHED;
        } catch (IOException e) {
            log.debug("解析工作区前缀真实路径失败：{}", ancestor, e);
            return PrefixMatch.FAILED;
        }
    }

    // 按全局敏感文件守卫、高危文件名/扩展名及 credentials/secret 关键字判定是否为敏感上传文件
    private static boolean isSensitiveUploadPath(String raw) {
        if (raw == null || raw.isBlank()) {
            return false;
        }
        if (SensitiveFileGuard.isSensitivePath(raw)) {
            return true;
        }

        // 取出最后一级文件名，拦截 .env / SSH 私钥 / 证书扩展名以及含凭据字样的文件
        Path fileName = Path.of(raw.replace('\\', '/')).getFileName();
        if (fileName == null) {
            return false;
        }
        String name = fileName.toString().toLowerCase(Locale.ROOT);
        if (SENSITIVE_UPLOAD_EXACT_NAMES.contains(name) || name.startsWith(".env.")) {
            return true;
        }
        for (String ext : SENSITIVE_UPLOAD_EXTENSIONS) {
            if (name.endsWith(ext)) {
                return true;
            }
        }
        return name.contains("credentials") || name.contains("secret");
    }

    /**
     * 上传来源：工作区内的文件，或本工具自己产出的截图
     */
    private static Path uploadable(PathValidator paths, String raw) {
        try {
            return paths.resolve(raw);
        } catch (RuntimeException e) {
            Path artifacts = ToolArtifacts.directory("").toAbsolutePath().normalize();
            Path candidate = Path.of(raw).toAbsolutePath().normalize();
            if (candidate.startsWith(artifacts)) {
                return candidate;
            }
            throw e;
        }
    }
}
