package com.pilot.server.ide;

import java.io.IOException;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.pilot.core.util.HostOs;
import com.pilot.core.workspace.PathValidator;
import com.pilot.kit.util.Checks;

import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

/**
 * 堆栈帧路径映射器：将 Java 类名/内部类（含 {@code Outer$Inner.java}）、绝对路径、{@code file://} URI、
 * Vite URL 与相对路径映射为工作区相对路径，并区分项目源码帧与第三方依赖帧。
 */
@Slf4j
class StackTracePathResolver {

    private static final Pattern HTTP_DEV_URL = Pattern.compile("^https?://[^/]+/(.*)$"); // 前端开发服务器 HTTP URL
    private static final List<String> EXTERNAL_PATH_MARKERS =
        List.of("/node_modules/", "node_modules/", "/site-packages/", "site-packages/", "/.venv/", ".venv/", "/venv/",
            "venv/", "/.cargo/registry/", "/rustc/", "/go/pkg/mod/", "/go/src/runtime/", "/usr/local/go/", "/usr/lib/",
            "/usr/local/lib/", "/Library/Frameworks/", "node:internal/", "/.git/", "/.pilot/"); // 第三方依赖与运行时路径标识
    private static final List<String> EXTERNAL_JAVA_PREFIXES = List.of("java.", "javax.", "jakarta.", "jdk.", "sun.",
        "com.sun.", "org.springframework.", "org.apache.", "org.junit.", "org.mockito.", "org.slf4j.",
        "ch.qos.logback.", "io.netty.", "reactor.", "com.fasterxml.", "tools.jackson.", "kotlin.", "kotlinx.", "scala.",
        "groovy.", "org.gradle.", "org.codehaus.", "net.bytebuddy."); // 常见 JDK 与三方 Java 包前缀

    private final PathValidator validator; // 工作区路径边界校验器
    private final String workspaceRootSlash; // 统一正斜杠格式的工作区根路径
    private final Set<String> exactPaths = new HashSet<>(); // 工作区相对路径精确集合
    private final Map<String, String> lowerToExact = new HashMap<>(); // 小写相对路径到原始路径映射
    private final Map<String, List<String>> byFileName = new HashMap<>(); // 小写文件名到候选路径列表映射

    /** 同一份堆栈里会反复查文件，先分别按路径、忽略大小写的路径和文件名整理好。 */
    StackTracePathResolver(PathValidator validator, List<String> workspaceFiles) {
        this.validator = Checks.isNotNull(validator, "validator 不能为空");
        this.workspaceRootSlash = normalizeSlash(this.validator.root().toString());
        for (String rel : workspaceFiles) {
            String normalized = normalizeSlash(rel);
            exactPaths.add(normalized);
            lowerToExact.putIfAbsent(normalized.toLowerCase(Locale.ROOT), normalized);
            int slash = normalized.lastIndexOf('/');
            String fileName = (slash >= 0 ? normalized.substring(slash + 1) : normalized).toLowerCase(Locale.ROOT);
            byFileName.computeIfAbsent(fileName, ignored -> new ArrayList<>()).add(normalized);
        }
    }

    @Getter
    static class ResolvedPath {
        private final String path; // 工作区相对路径或清洗后的原始路径
        private final boolean inProject; // 是否属于当前项目工作区源码

        ResolvedPath(String path, boolean inProject) {
            this.path = path;
            this.inProject = inProject;
        }
    }

    /** 解析 Java 堆栈帧（支持模块前缀、内部类 Outer$Inner 及 Outer$Inner.java） */
    ResolvedPath resolveJavaFrame(String rawClassAndMethod, String rawFileName) {
        String className = extractJavaClassName(rawClassAndMethod);
        String cleanFile = sanitizeJavaFileName(rawFileName, className);
        if (cleanFile.isEmpty() || isExternalJavaClass(className)) {
            return new ResolvedPath(cleanFile.isEmpty() ? rawFileName : cleanFile, false);
        }
        // Java 日志往往省了源码根目录，包名加文件名才是可以比对的路径后半段。
        String packageSlash = extractJavaPackagePath(className);
        String expectedSuffix = packageSlash.isEmpty() ? cleanFile : packageSlash + "/" + cleanFile;
        List<String> candidates = byFileName.getOrDefault(cleanFile.toLowerCase(Locale.ROOT), List.of());
        if (candidates.isEmpty()) {
            return new ResolvedPath(expectedSuffix, false);
        }
        List<String> suffixMatches = new ArrayList<>();
        String suffixLower = ("/" + expectedSuffix).toLowerCase(Locale.ROOT);
        String exactLower = expectedSuffix.toLowerCase(Locale.ROOT);
        for (String candidate : candidates) {
            String candLower = candidate.toLowerCase(Locale.ROOT);
            if (candLower.equals(exactLower) || candLower.endsWith(suffixLower)) {
                suffixMatches.add(candidate);
            }
        }
        if (!suffixMatches.isEmpty()) {
            return new ResolvedPath(pickBestJavaCandidate(suffixMatches, className), true);
        }
        // 包名已知却不匹配时不能硬猜。没有包名还要确认只有一个同名文件。
        if (packageSlash.isEmpty() && candidates.size() == 1) {
            return new ResolvedPath(candidates.getFirst(), true);
        }
        return new ResolvedPath(expectedSuffix, false);
    }

    /** 解析通用文件路径（绝对路径、file:// URI、Vite URL、相对路径或容器路径后缀） */
    ResolvedPath resolveFileLocation(String rawLocation) {
        String cleaned = cleanRawLocation(rawLocation);
        if (cleaned.isEmpty() || isExternalRawPath(cleaned)) {
            return new ResolvedPath(cleaned, false);
        }
        // 先查本机绝对路径，再尝试项目里的相对路径。
        String direct = tryDirectWorkspacePath(cleaned);
        if (direct != null) {
            return new ResolvedPath(direct, !isExternalRawPath(direct));
        }
        String fromRelative = tryRelativeLookup(cleaned);
        if (fromRelative != null) {
            return new ResolvedPath(fromRelative, !isExternalRawPath(fromRelative));
        }
        // 从其他机器复制的日志根目录可能不一样，最后再从文件名往上对目录。
        String fromSuffix = trySuffixMatch(cleaned);
        if (fromSuffix != null) {
            return new ResolvedPath(fromSuffix, !isExternalRawPath(fromSuffix));
        }
        return new ResolvedPath(cleaned, false);
    }

    /** 从日志中的文件地址取出本地路径，去掉开发服务器附加的查询参数和片段。 */
    static String cleanRawLocation(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        String text = raw.strip();
        if (text.startsWith("file://")) {
            text = decodeFileUri(text);
        }
        text = stripHttpDevPrefix(text);
        int query = text.indexOf('?');
        if (query > 0) {
            text = text.substring(0, query);
        }
        int hash = text.indexOf('#');
        if (hash > 0) {
            text = text.substring(0, hash);
        }
        // 剥离 Windows Maven/URL 常见前导斜杠（如 /C:/path/Foo.java）
        if (text.length() >= 3 && text.charAt(0) == '/' && text.charAt(2) == ':'
            && Character.isLetter(text.charAt(1))) {
            text = text.substring(1);
        }
        return text.strip();
    }

    /** 开发服务器可能用 @fs/ 暴露本机文件，去掉标志时要保留路径开头的斜杠。 */
    private static String stripHttpDevPrefix(String text) {
        Matcher http = HTTP_DEV_URL.matcher(text);
        if (!http.matches()) return text;
        String matched = http.group(1);
        return matched.startsWith("@fs/") ? matched.substring(3) : matched;
    }

    /** 先用工作区路径前缀定位，别名或链接路径再按真实位置核对。 */
    private String tryDirectWorkspacePath(String cleaned) {
        String fromPrefix = tryRootPrefixPath(cleaned);
        if (fromPrefix != null) return fromPrefix;
        try {
            return resolveCanonicalAbsolutePath(cleaned);
        } catch (Exception e) {
            log.debug("解析绝对路径失败 {}: {}", cleaned, e.getMessage());
            return null;
        }
    }

    /** 根目录后要带分隔符，避免把名字以它开头的相邻项目也算进来。 */
    private String tryRootPrefixPath(String cleaned) {
        String slash = normalizeSlash(cleaned);
        String rootPrefix = workspaceRootSlash.endsWith("/") ? workspaceRootSlash : workspaceRootSlash + "/";
        boolean matchesPrefix = HostOs.isWindows() ? slash.regionMatches(true, 0, rootPrefix, 0, rootPrefix.length())
            : slash.startsWith(rootPrefix);
        if (!matchesPrefix) return null;
        return verifyExistingRelative(slash.substring(rootPrefix.length()));
    }

    /** 绝对路径存在也不代表是本项目文件，跟随链接后还要核对实际位置。 */
    private String resolveCanonicalAbsolutePath(String cleaned) throws IOException {
        Path parsed = Path.of(cleaned);
        if (!parsed.isAbsolute() || !Files.isRegularFile(parsed)) return null;
        Path canonical = parsed.toRealPath();
        if (!canonical.startsWith(validator.root()) || !validator.allows(canonical)) return null;
        String rel = validator.root().relativize(canonical).toString().replace('\\', '/');
        return isProtectedOrExcluded(rel) ? null : rel;
    }

    /** 优先按原始大小写查，找不到再试忽略大小写，返回时保留磁盘上的写法。 */
    private String tryRelativeLookup(String cleaned) {
        String rel = stripLeadingDotSlash(normalizeSlash(cleaned));
        if (rel.isEmpty() || rel.startsWith("/") || looksLikeWindowsAbsolute(rel)) {
            return null;
        }
        if (exactPaths.contains(rel)) {
            return rel;
        }
        String ciMatch = lowerToExact.get(rel.toLowerCase(Locale.ROOT));
        if (ciMatch != null) {
            return ciMatch;
        }
        return verifyExistingRelative(rel);
    }

    /** 从同名文件里找路径末尾连续相同的目录层数最多的那个。 */
    private String trySuffixMatch(String cleaned) {
        String slash = stripLeadingDotSlash(normalizeSlash(cleaned));
        int lastSlash = slash.lastIndexOf('/');
        String fileName = lastSlash >= 0 ? slash.substring(lastSlash + 1) : slash;
        if (fileName.isEmpty()) {
            return null;
        }
        List<String> candidates = byFileName.getOrDefault(fileName.toLowerCase(Locale.ROOT), List.of());
        if (candidates.isEmpty()) {
            return null;
        }
        String best = null;
        int bestDepth = 0;
        int bestTieCount = 0;
        // 有人复制的是从项目根目录名开始的路径，把根目录名也算进比较。
        String rootName = validator.root().getFileName() == null ? ""
            : validator.root().getFileName().toString().toLowerCase(Locale.ROOT);
        String[] rawSegs = slash.toLowerCase(Locale.ROOT).split("/");
        for (String candidate : candidates) {
            String fullWithRoot = rootName.isEmpty() ? candidate.toLowerCase(Locale.ROOT)
                : rootName + "/" + candidate.toLowerCase(Locale.ROOT);
            String[] candSegs = fullWithRoot.split("/");
            int matched = commonTrailingSegments(rawSegs, candSegs);
            if (matched > bestDepth) {
                bestDepth = matched;
                best = candidate;
                bestTieCount = 1;
            } else if (matched == bestDepth) {
                bestTieCount++;
            }
        }
        // 只对上文件名时，仅接受没带目录且项目里只有一个候选的情况。
        if (best != null && (bestDepth >= 2 || (bestDepth == 1 && bestTieCount == 1 && !slash.contains("/")))) {
            return best;
        }
        return null;
    }

    /** 列表里没找到时再核对实际文件，受保护的内部路径不能作为跳转目标。 */
    private String verifyExistingRelative(String rel) {
        if (rel == null || rel.isBlank() || isProtectedOrExcluded(rel)) {
            return null;
        }
        try {
            Path resolved = validator.resolve(rel);
            if (Files.isRegularFile(resolved)) {
                return validator.display(resolved).replace('\\', '/');
            }
        } catch (RuntimeException e) {
            log.debug("工作区相对路径校验未命中 {}: {}", rel, e.getMessage());
        }
        return null;
    }

    /** 优先让系统处理文件地址和盘符，格式不标准时再手动解码空格等字符。 */
    private static String decodeFileUri(String rawUri) {
        try {
            return Path.of(URI.create(rawUri)).toString();
        } catch (RuntimeException e) {
            log.debug("标准 URI 解析失败，回退 URL 解码 {}: {}", rawUri, e.getMessage());
            String stripped = rawUri.replaceFirst("^file:///?", "/");
            return URLDecoder.decode(stripped, StandardCharsets.UTF_8);
        }
    }

    /** 去掉模块前缀和最后的方法名，留下带包名的类名。 */
    private static String extractJavaClassName(String rawClassAndMethod) {
        if (rawClassAndMethod == null || rawClassAndMethod.isBlank()) {
            return "";
        }
        String text = rawClassAndMethod.strip();
        int moduleSlash = text.lastIndexOf('/');
        if (moduleSlash >= 0 && moduleSlash + 1 < text.length()) {
            text = text.substring(moduleSlash + 1);
        }
        int lastDot = text.lastIndexOf('.');
        return lastDot > 0 ? text.substring(0, lastDot) : text;
    }

    /** 内部类通常和外部类写在同一份源码里，没有源码位置的记录则不做猜测。 */
    private static String sanitizeJavaFileName(String rawFileName, String className) {
        if (rawFileName == null || rawFileName.isBlank()) {
            return "";
        }
        String clean = rawFileName.strip();
        if ("Native Method".equalsIgnoreCase(clean) || "Unknown Source".equalsIgnoreCase(clean)) {
            return "";
        }
        // 兼容异常或字节码工具输出的 Outer$Inner.java -> Outer.java
        int dollar = clean.indexOf('$');
        int dot = clean.lastIndexOf('.');
        if (dollar > 0 && dot > dollar) {
            clean = clean.substring(0, dollar) + clean.substring(dot);
        } else if (dollar > 0 && dot < 0) {
            clean = clean.substring(0, dollar) + ".java";
        }
        if (clean.indexOf('.') >= 0 || className.isEmpty()) return clean;
        int lastDot = className.lastIndexOf('.');
        String simple = lastDot >= 0 ? className.substring(lastDot + 1) : className;
        int clsDollar = simple.indexOf('$');
        String outer = clsDollar > 0 ? simple.substring(0, clsDollar) : simple;
        return outer + ".java";
    }

    private static String extractJavaPackagePath(String className) {
        if (className == null || className.isEmpty()) {
            return "";
        }
        int lastDot = className.lastIndexOf('.');
        return lastDot > 0 ? className.substring(0, lastDot).replace('.', '/') : "";
    }

    /** 生产代码和测试代码里可能都有同名文件，结合类名判断优先看哪边。 */
    private static String pickBestJavaCandidate(List<String> matches, String className) {
        boolean expectsTest = className.endsWith("Test") || className.endsWith("Tests") || className.contains("Test$");
        String best = matches.getFirst();
        for (String candidate : matches) {
            boolean isTest = candidate.contains("/src/test/");
            if (expectsTest == isTest) {
                return candidate;
            }
        }
        return best;
    }

    private static boolean isExternalJavaClass(String className) {
        if (className == null || className.isEmpty()) {
            return false;
        }
        for (String prefix : EXTERNAL_JAVA_PREFIXES) {
            if (className.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    /** 运行时内部调用和依赖目录即使碰巧与项目文件同名也不能直接匹配。 */
    private static boolean isExternalRawPath(String path) {
        String lower = normalizeSlash(path).toLowerCase(Locale.ROOT);
        if (lower.startsWith("<") || lower.startsWith("internal/") || lower.startsWith("node:")) {
            return true;
        }
        for (String marker : EXTERNAL_PATH_MARKERS) {
            if (lower.contains(marker)) {
                return true;
            }
        }
        return false;
    }

    /** 逐段判断是否落在排除目录里，避免误伤名字中带有相同片段的普通文件。 */
    private static boolean isProtectedOrExcluded(String rel) {
        String lower = normalizeSlash(rel).toLowerCase(Locale.ROOT);
        for (String segment : lower.split("/")) {
            if (".pilot".equals(segment) || ".git".equals(segment) || "node_modules".equals(segment)) {
                return true;
            }
        }
        return false;
    }

    /** 从文件名往父目录逐级比较，只计算连续相同的部分。 */
    private static int commonTrailingSegments(String[] a, String[] b) {
        int ia = a.length - 1;
        int ib = b.length - 1;
        int matched = 0;
        while (ia >= 0 && ib >= 0 && a[ia].equals(b[ib])) {
            matched++;
            ia--;
            ib--;
        }
        return matched;
    }

    private static boolean looksLikeWindowsAbsolute(String path) {
        return path.length() >= 2 && Character.isLetter(path.charAt(0)) && path.charAt(1) == ':';
    }

    private static String stripLeadingDotSlash(String path) {
        String current = path;
        while (current.startsWith("./")) {
            current = current.substring(2);
        }
        return current;
    }

    private static String normalizeSlash(String path) {
        return path == null ? "" : path.replace('\\', '/');
    }
}
