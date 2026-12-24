package com.pilot.core.lint;

import com.pilot.core.util.FileNames;

import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import java.util.stream.Stream;

/**
 * 工作区本地源码读取与轻量静态检查聚合器：负责安全读取当前文件内容、收集同目录样本，
 * 并汇总抑制注释、内置浅检查与复制代码扫描结果
 */
final class LintLocalChecks {

    private static final int MAX_READ_CHARS = 200_000; // 单文件最大读取字符数，避免超大生成物拖慢检查
    private static final int MAX_SIBLING_SCAN = 24; // 同目录最多枚举的文件条目数
    private static final int MAX_SIBLING_TEXTS = 12; // 同目录最多纳入对照的兄弟文件数
    private static final long MAX_SIBLING_BYTES = 48 * 1024L; // 兄弟样本单文件大小上限（48KB）

    private LintLocalChecks() {
    }

    /**
     * 汇总本次改动文件中新加入的抑制注释；续跑缺少写前基线的文件跳过以避免误拦
     */
    static String addedSuppressions(Path workspace, List<String> sources, Function<String, String> originalText) {
        StringBuilder out = new StringBuilder();
        for (String path : sources) {
            String before;
            try {
                before = originalText.apply(path);
            } catch (IllegalStateException noBaseline) {
                // 续跑时上一轮写过的文件不在本轮写前快照里，缺基线时无法判定是否新增抑制，跳过此条
                continue;
            }
            String after = readCurrent(workspace, path);
            for (String line : SuppressionScan.added(path, before, after)) {
                appendLine(out, path + ": " + line);
            }
        }
        return out.toString();
    }

    /**
     * 汇总内置通用浅检查（裸数字与重复字符串）命中项；缺少写前基线时按新文件扫描
     */
    static String builtinLines(Path workspace, List<String> sources, Function<String, String> originalText) {
        StringBuilder out = new StringBuilder();
        for (String path : sources) {
            String before = originalOrNull(originalText, path);
            for (String item : BuiltinLint.scan(path, before, readCurrent(workspace, path))) {
                appendLine(out, item);
            }
        }
        return out.toString();
    }

    /**
     * 汇总本次新增代码与既有实现/同目录文件的复制造轮子命中项；缺少写前基线时跳过以免误报旧代码
     */
    static String reuseText(Path workspace, List<String> sources, Function<String, String> originalText) {
        StringBuilder out = new StringBuilder();
        for (String path : sources) {
            String before;
            try {
                before = originalText.apply(path);
            } catch (IllegalStateException noBaseline) {
                // 续跑缺少写前基线时若按 null 当新文件扫描，会把整份旧代码误报为本次新增复制
                continue;
            }
            String after = readCurrent(workspace, path);
            for (String item : ReuseScan.scan(path, before, after, siblings(workspace, path))) {
                appendLine(out, item);
            }
        }
        return out.toString();
    }

    /**
     * 读取改动前原文；续跑缺少快照时返回 null，避免收尾检查因缺一条快照中断
     */
    static String originalOrNull(Function<String, String> originalText, String path) {
        try {
            return originalText.apply(path);
        } catch (IllegalStateException noBaseline) {
            return null;
        }
    }

    /**
     * 在工作区边界内安全读取文件当前文本，不跟随符号链接并截断超大文件
     */
    static String readCurrent(Path workspace, String relative) {
        if (workspace == null || relative == null || relative.isBlank()) {
            return "";
        }
        // 校验解析后的路径仍在工作区内且不是符号链接，防路径穿越读到外部文件
        Path root = workspace.normalize();
        Path file = root.resolve(relative).normalize();
        if (!file.startsWith(root) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            return "";
        }
        try {
            String text = Files.readString(file);
            return text.length() <= MAX_READ_CHARS ? text : text.substring(0, MAX_READ_CHARS);
        } catch (Exception e) {
            return "";
        }
    }

    /** 读取同目录下同扩展名的生产源码作为复制扫描对照组（跳过自身、测试、符号链接与超大文件） */
    private static List<String> siblings(Path workspace, String relative) {
        if (workspace == null || relative == null) {
            return List.of();
        }
        // 1. 校验父目录仍在工作区内，并限量枚举同目录文件条目
        Path root = workspace.normalize();
        Path file = root.resolve(relative).normalize();
        if (!file.startsWith(root) || file.getParent() == null) {
            return List.of();
        }
        String ext = FileNames.extension(relative);
        List<Path> candidates;
        try (Stream<Path> list = Files.list(file.getParent())) {
            candidates = list.limit(MAX_SIBLING_SCAN).toList();
        } catch (Exception ignored) {
            return List.of();
        }

        // 2. 筛出同语言、非测试、体积在上限内的兄弟生产源码，最多采集 12 份
        List<String> texts = new ArrayList<>();
        for (Path candidate : candidates) {
            if (texts.size() >= MAX_SIBLING_TEXTS || candidate.equals(file)
                    || !Files.isRegularFile(candidate, LinkOption.NOFOLLOW_LINKS)) continue;
            if (candidate.toFile().length() > MAX_SIBLING_BYTES) continue;
            String name = candidate.getFileName().toString();
            if (!ext.equals(FileNames.extension(name)) || SourceFiles.isTestSource(name)) continue;
            String rel = root.relativize(candidate.normalize()).toString();
            String text = readCurrent(workspace, rel);
            if (!text.isEmpty()) texts.add(text);
        }
        return texts;
    }

    /** 往汇总缓冲追加一行诊断，自动在非空时补换行 */
    private static void appendLine(StringBuilder out, String line) {
        if (!out.isEmpty()) out.append('\n');
        out.append(line);
    }
}
