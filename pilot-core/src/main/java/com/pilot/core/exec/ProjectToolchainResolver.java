package com.pilot.core.exec;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;

/**
 * 跨平台项目工具链与规范自动探测：识别工作区声明的目标 JDK 版本、本地 Python 虚拟环境、
 * Node 本地可执行目录及常见静态门禁约束（Checkstyle / Biome / Ruff / golangci-lint / rustfmt）。
 * 全部解析采用有界读取与线性扫描（零递归正则），兼容 Windows / macOS / Linux。
 */
public final class ProjectToolchainResolver {

    private static final int MAX_MANIFEST_BYTES = 64 * 1024;
    private static final List<String> POM_JAVA_TAGS = List.of("maven.compiler.release", "java.version",
            "maven.compiler.source", "jdk.version", "release");
    private static final List<String> CHECKSTYLE_CANDIDATES = List.of("checkstyle.xml", "config/checkstyle.xml",
            "config/checkstyle/checkstyle.xml", "config/java/checkstyle.xml", ".checkstyle.xml");

    private ProjectToolchainResolver() {
    }

    /**
     * 自动探测工作区声明的目标 Java 主版本号（如 8 / 11 / 17 / 21 / 25）
     */
    public static OptionalInt detectRequiredJavaMajor(Path workspace) {
        if (workspace == null || !Files.isDirectory(workspace)) {
            return OptionalInt.empty();
        }
        OptionalInt dotJava = parsePlainVersionFile(workspace.resolve(".java-version"));
        if (dotJava.isPresent()) {
            return dotJava;
        }
        OptionalInt sdkman = parseSdkmanrc(workspace.resolve(".sdkmanrc"));
        if (sdkman.isPresent()) {
            return sdkman;
        }
        OptionalInt pom = parsePomJavaMajor(workspace.resolve("pom.xml"));
        if (pom.isPresent()) {
            return pom;
        }
        OptionalInt gradleKts = parseGradleJavaMajor(workspace.resolve("build.gradle.kts"));
        if (gradleKts.isPresent()) {
            return gradleKts;
        }
        return parseGradleJavaMajor(workspace.resolve("build.gradle"));
    }

    /**
     * 在标准跨平台安装目录中按目标主版本号查找具备 javac 的本地 JDK（零子进程开销）
     */
    public static Optional<Path> findInstalledJdk(int requiredMajor) {
        return InstalledJdkLocator.findInstalledJdk(requiredMajor);
    }

    static Optional<Path> findInstalledJdk(int requiredMajor, boolean windows, boolean mac, Path userHome,
            List<Path> extraSearchRoots) {
        return InstalledJdkLocator.findInstalledJdk(requiredMajor, windows, mac, userHome, extraSearchRoots);
    }

    /**
     * 读取指定 JDK 目录 release 文件中的 Java 主版本号（支持 1.8 -> 8 与 11/17/21/25）
     */
    public static int readJdkMajor(Path javaHome) {
        return InstalledJdkLocator.readJdkMajor(javaHome);
    }

    /**
     * 探测工作区内 Python 虚拟环境（.venv / venv）目录
     */
    public static Optional<Path> detectLocalPythonVenv(Path workspace, boolean windows) {
        if (workspace == null || !Files.isDirectory(workspace)) {
            return Optional.empty();
        }
        Path realRoot = toRealOrNull(workspace);
        if (realRoot == null) {
            return Optional.empty();
        }
        String binDirName = windows ? "Scripts" : "bin";
        for (String name : List.of(".venv", "venv")) {
            Path venv = workspace.resolve(name);
            Path bin = venv.resolve(binDirName);
            boolean hasPython = windows
                    ? Files.isRegularFile(bin.resolve("python.exe"))
                    : (Files.isRegularFile(bin.resolve("python")) || Files.isRegularFile(bin.resolve("python3")));
            if (Files.isDirectory(bin) && hasPython) {
                Path realBin = toRealOrNull(bin);
                if (realBin != null && realBin.startsWith(realRoot)) {
                    return Optional.of(venv.toAbsolutePath().normalize());
                }
            }
        }
        return Optional.empty();
    }

    /**
     * 探测工作区与当前执行目录内有效的 node_modules/.bin 目录列表（优先当前目录）
     */
    public static List<Path> detectLocalNodeBins(Path workspace, Path workdir) {
        if (workspace == null || !Files.isDirectory(workspace)) {
            return List.of();
        }
        Path realRoot = toRealOrNull(workspace);
        if (realRoot == null) {
            return List.of();
        }
        Set<Path> found = new LinkedHashSet<>();
        for (Path base : List.of(workdir == null ? workspace : workdir, workspace)) {
            Path candidate = base.resolve("node_modules").resolve(".bin");
            if (Files.isDirectory(candidate)) {
                Path realCandidate = toRealOrNull(candidate);
                if (realCandidate != null && realCandidate.startsWith(realRoot)) {
                    found.add(realCandidate);
                }
            }
        }
        return List.copyOf(found);
    }

    /**
     * 提取工作区显式声明的静态规范要点（Checkstyle / Biome / Ruff 等），供首轮仓库简报提示
     */
    public static String detectQualityConstraints(Path workspace) {
        if (workspace == null || !Files.isDirectory(workspace)) {
            return "";
        }
        List<String> notes = new ArrayList<>();
        String checkstyle = inspectCheckstyle(workspace);
        if (!checkstyle.isEmpty()) {
            notes.add(checkstyle);
        }
        if (Files.isRegularFile(workspace.resolve("biome.json"))
                || Files.isRegularFile(workspace.resolve("biome.jsonc"))) {
            notes.add("Biome");
        }
        if (Files.isRegularFile(workspace.resolve("ruff.toml"))
                || Files.isRegularFile(workspace.resolve(".ruff.toml"))) {
            notes.add("Ruff");
        }
        if (Files.isRegularFile(workspace.resolve(".golangci.yml"))
                || Files.isRegularFile(workspace.resolve(".golangci.yaml"))) {
            notes.add("golangci-lint");
        }
        if (Files.isRegularFile(workspace.resolve("rustfmt.toml"))
                || Files.isRegularFile(workspace.resolve("clippy.toml"))) {
            notes.add("rustfmt/clippy");
        }
        return String.join("、", notes);
    }

    static OptionalInt parseJavaMajorToken(String raw) {
        if (raw == null || raw.isBlank()) {
            return OptionalInt.empty();
        }
        String clean = unquote(raw.strip());
        // 找到首段数字，兼容 temurin-17.0.10、1.8.0_392、17、21.0.5 等格式
        int i = 0;
        while (i < clean.length() && !Character.isDigit(clean.charAt(i))) {
            i++;
        }
        if (i >= clean.length()) {
            return OptionalInt.empty();
        }
        int j = i;
        while (j < clean.length() && Character.isDigit(clean.charAt(j))) {
            j++;
        }
        int first = parsePositiveInt(clean.substring(i, j));
        if (first <= 0) {
            return OptionalInt.empty();
        }
        if (first == 1 && j + 1 < clean.length() && clean.charAt(j) == '.') {
            int k = j + 1;
            int m = k;
            while (m < clean.length() && Character.isDigit(clean.charAt(m))) {
                m++;
            }
            int second = parsePositiveInt(clean.substring(k, m));
            return second >= 6 && second <= 99 ? OptionalInt.of(second) : OptionalInt.empty();
        }
        return first >= 8 && first <= 99 ? OptionalInt.of(first) : OptionalInt.empty();
    }

    static String unquote(String value) {
        if (value.length() >= 2
                && ((value.startsWith("\"") && value.endsWith("\""))
                        || (value.startsWith("'") && value.endsWith("'")))) {
            return value.substring(1, value.length() - 1).strip();
        }
        return value;
    }

    static String readBounded(Path file) {
        if (file == null || !Files.isRegularFile(file)) {
            return "";
        }
        try {
            byte[] all = Files.readAllBytes(file);
            int len = Math.min(all.length, MAX_MANIFEST_BYTES);
            return new String(all, 0, len, StandardCharsets.UTF_8);
        } catch (IOException | RuntimeException ignored) {
            return "";
        }
    }

    private static String inspectCheckstyle(Path workspace) {
        for (String rel : CHECKSTYLE_CANDIDATES) {
            Path file = workspace.resolve(rel);
            if (!Files.isRegularFile(file)) {
                continue;
            }
            String xml = readBounded(file);
            if (xml.isEmpty()) {
                continue;
            }
            int maxFileLines = extractCheckstyleModuleMax(xml, "FileLength");
            int maxLineLength = extractCheckstyleModuleMax(xml, "LineLength");
            List<String> limits = new ArrayList<>();
            if (maxFileLines > 0) {
                limits.add("单文件 <=" + maxFileLines + " 行");
            }
            if (maxLineLength > 0) {
                limits.add("单行 <=" + maxLineLength + " 列");
            }
            return limits.isEmpty()
                    ? "Checkstyle（" + rel + "）"
                    : "Checkstyle（" + rel + "：" + String.join("，", limits) + "）";
        }
        return "";
    }

    private static int extractCheckstyleModuleMax(String xml, String moduleName) {
        String marker = "name=\"" + moduleName + "\"";
        int idx = xml.indexOf(marker);
        if (idx < 0) {
            return -1;
        }
        int closeIdx = xml.indexOf("</module>", idx);
        int end = closeIdx < 0 ? Math.min(xml.length(), idx + 400) : Math.min(closeIdx, idx + 400);
        String block = xml.substring(idx, end);
        int propIdx = block.indexOf("name=\"max\"");
        if (propIdx < 0) {
            return -1;
        }
        int valIdx = block.indexOf("value=\"", propIdx);
        if (valIdx < 0) {
            return -1;
        }
        int valStart = valIdx + "value=\"".length();
        int valEnd = block.indexOf('"', valStart);
        if (valEnd <= valStart) {
            return -1;
        }
        return parsePositiveInt(block.substring(valStart, valEnd).strip());
    }

    private static OptionalInt parsePlainVersionFile(Path file) {
        String text = readBounded(file);
        if (text.isEmpty()) {
            return OptionalInt.empty();
        }
        int start = 0;
        while (start < text.length()) {
            int end = text.indexOf('\n', start);
            String line = (end < 0 ? text.substring(start) : text.substring(start, end)).strip();
            if (!line.isEmpty() && !line.startsWith("#")) {
                return parseJavaMajorToken(line);
            }
            start = end < 0 ? text.length() : end + 1;
        }
        return OptionalInt.empty();
    }

    private static OptionalInt parseSdkmanrc(Path file) {
        String text = readBounded(file);
        if (text.isEmpty()) {
            return OptionalInt.empty();
        }
        int start = 0;
        while (start < text.length()) {
            int end = text.indexOf('\n', start);
            String line = (end < 0 ? text.substring(start) : text.substring(start, end)).strip();
            if (line.startsWith("java=")) {
                return parseJavaMajorToken(line.substring("java=".length()).strip());
            }
            start = end < 0 ? text.length() : end + 1;
        }
        return OptionalInt.empty();
    }

    private static OptionalInt parsePomJavaMajor(Path pom) {
        String xml = stripXmlComments(readBounded(pom));
        if (xml.isEmpty()) {
            return OptionalInt.empty();
        }
        for (String tag : POM_JAVA_TAGS) {
            String open = "<" + tag + ">";
            String close = "</" + tag + ">";
            int from = 0;
            while (from < xml.length()) {
                int s = xml.indexOf(open, from);
                if (s < 0) {
                    break;
                }
                int vStart = s + open.length();
                int e = xml.indexOf(close, vStart);
                if (e < 0) {
                    break;
                }
                String raw = xml.substring(vStart, e).strip();
                OptionalInt major = parseJavaMajorToken(raw);
                if (major.isPresent()) {
                    return major;
                }
                from = e + close.length();
            }
        }
        return OptionalInt.empty();
    }

    private static OptionalInt parseGradleJavaMajor(Path gradle) {
        String text = readBounded(gradle);
        if (text.isEmpty()) {
            return OptionalInt.empty();
        }
        for (String marker : List.of("JavaLanguageVersion.of(", "jvmToolchain(", "VERSION_")) {
            int idx = text.indexOf(marker);
            if (idx >= 0) {
                String tail = text.substring(idx + marker.length(),
                        Math.min(text.length(), idx + marker.length() + 16));
                OptionalInt major = parseJavaMajorToken(tail.replace('_', '.'));
                if (major.isPresent()) {
                    return major;
                }
            }
        }
        int scIdx = text.indexOf("sourceCompatibility");
        if (scIdx >= 0) {
            int lineEnd = text.indexOf('\n', scIdx);
            String line = text.substring(scIdx, lineEnd < 0 ? text.length() : lineEnd);
            int eq = line.indexOf('=');
            if (eq >= 0) {
                return parseJavaMajorToken(line.substring(eq + 1).strip());
            }
        }
        return OptionalInt.empty();
    }

    private static int parsePositiveInt(String digits) {
        if (digits == null || digits.isEmpty() || digits.length() > 6) {
            return -1;
        }
        int value = 0;
        for (int i = 0; i < digits.length(); i++) {
            char ch = digits.charAt(i);
            if (ch < '0' || ch > '9') {
                return -1;
            }
            value = value * 10 + (ch - '0');
        }
        return value;
    }

    private static String stripXmlComments(String xml) {
        if (xml == null || xml.isEmpty() || !xml.contains("<!--")) {
            return xml == null ? "" : xml;
        }
        StringBuilder out = new StringBuilder(xml.length());
        int pos = 0;
        while (pos < xml.length()) {
            int start = xml.indexOf("<!--", pos);
            if (start < 0) {
                out.append(xml, pos, xml.length());
                break;
            }
            out.append(xml, pos, start);
            int end = xml.indexOf("-->", start + 4);
            if (end < 0) {
                break;
            }
            pos = end + 3;
        }
        return out.toString();
    }

    private static Path toRealOrNull(Path path) {
        try {
            return path.toRealPath();
        } catch (IOException | InvalidPathException ignored) {
            return null;
        }
    }
}
