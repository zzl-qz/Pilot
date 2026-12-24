package com.pilot.core.lint;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * 同目录生产源码导出名抽取器：仅读取短行并跳过压缩产物，供写入结果对照复用；
 * 任何越界或读失败均安全返回空串
 */
final class SiblingNames {

    static final int MAX_SIBLINGS = 8; // 最多汇总的同目录兄弟文件数
    static final int MAX_NAMES_PER_FILE = 6; // 单文件最多提取的导出名数
    static final int MAX_NAMES = 24; // 单次提示最多返回的导出名总数

    private static final int MAX_FILE_BYTES = 48 * 1024; // 单文件体积上限（48KB）
    private static final int MAX_LINE_CHARS = 180; // 单行最大长度，过滤压缩/生成代码行
    private static final int MAX_LINES = 500; // 单文件最多扫描行数
    private static final int LIST_LIMIT = 40; // 同目录最多枚举条目数
    private static final Pattern CONSTANT = Pattern.compile("\\b([A-Z][A-Z0-9_]{2,40})\\b\\s*="); // 大写常量声明
    private static final Pattern METHOD = Pattern.compile(
            "\\b(?:public|protected)\\s+(?:static\\s+)?[\\w<>,.?\\[\\]]+\\s+([a-z][A-Za-z0-9]{1,40})\\s*\\("); // Java/Kotlin 公开或受保护方法名
    private static final Pattern EXPORTED = Pattern.compile(
            "^\\s*export\\s+(?:default\\s+)?(?:async\\s+)?(?:function|const|class|type|interface|enum)\\s+([A-Za-z_]\\w{0,40})"); // JS/TS export 符号名
    private static final Pattern PYTHON = Pattern.compile("^def\\s+([a-z_]\\w{1,40})\\s*\\("); // Python 顶层函数
    private static final Pattern GO = Pattern.compile("^func\\s+(?:\\([^)]{0,80}\\)\\s+)?([A-Z]\\w{1,40})\\s*\\("); // Go 导出函数

    private SiblingNames() {
    }

    /**
     * 提取同目录其他生产源码的导出名字；无匹配、越界或读取失败时返回空串
     */
    static String describe(Path workspace, String relativePath) {
        try {
            return scan(workspace, relativePath);
        } catch (RuntimeException | IOException e) {
            return "";
        }
    }

    /** 在工作区边界内枚举同目录其他生产源码，逐个抽取导出名并拼成一行对照文本 */
    private static String scan(Path workspace, String relativePath) throws IOException {
        if (workspace == null || relativePath == null || !SourceFiles.isProductionSource(relativePath)) {
            return "";
        }
        // 1. 校验目标文件与父目录都在工作区内，且父目录不是符号链接
        Path root = workspace.toAbsolutePath().normalize();
        Path file = root.resolve(relativePath.replace('\\', '/')).normalize();
        if (!file.startsWith(root)) {
            return "";
        }
        Path dir = file.getParent();
        if (dir == null || !dir.startsWith(root) || !Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) {
            return "";
        }

        // 2. 限量列出同目录文件，挑出体积受控的兄弟生产源码并汇总它们的导出名
        List<Path> candidates;
        try (Stream<Path> list = Files.list(dir)) {
            candidates = list.limit(LIST_LIMIT).toList();
        }
        List<String> rows = new ArrayList<>();
        int names = 0;
        for (Path candidate : candidates) {
            if (rows.size() >= MAX_SIBLINGS || names >= MAX_NAMES) break;
            if (candidate.equals(file) || !Files.isRegularFile(candidate, LinkOption.NOFOLLOW_LINKS)) continue;
            if (Files.size(candidate) > MAX_FILE_BYTES) continue;
            String relative = root.relativize(candidate).toString().replace('\\', '/');
            if (!SourceFiles.isProductionSource(relative)) continue;
            List<String> found = namesIn(candidate);
            if (found.isEmpty()) continue;
            names += found.size();
            rows.add(candidate.getFileName() + ": " + String.join(", ", found));
        }
        return String.join("；", rows);
    }

    /** 扫描单个兄弟源码的前 500 行短行，抽取 JS/Python/Go/Java 的公开导出名与常量名 */
    private static List<String> namesIn(Path file) {
        List<String> lines;
        try {
            lines = Files.readAllLines(file);
        } catch (IOException e) {
            return List.of();
        }
        // 跳过超长压缩行与注释行，单文件最多收集 MAX_NAMES_PER_FILE 个不重复符号
        Set<String> names = new LinkedHashSet<>();
        int seen = 0;
        for (String raw : lines) {
            if (seen++ >= MAX_LINES || names.size() >= MAX_NAMES_PER_FILE) break;
            String line = raw.strip();
            if (line.length() > MAX_LINE_CHARS || line.startsWith("//") || line.startsWith("*")
                    || line.startsWith("/*") || line.startsWith("#")) continue;
            collect(EXPORTED.matcher(line), names);
            collect(PYTHON.matcher(line), names);
            collect(GO.matcher(line), names);
            collect(CONSTANT.matcher(line), names);
            collect(METHOD.matcher(line), names);
        }
        return List.copyOf(names);
    }

    /** 若未达单文件上限且正则命中，把第一捕获组记入符号集合 */
    private static void collect(Matcher matcher, Set<String> names) {
        if (names.size() >= MAX_NAMES_PER_FILE) {
            return;
        }
        if (matcher.find()) {
            names.add(matcher.group(1));
        }
    }
}
