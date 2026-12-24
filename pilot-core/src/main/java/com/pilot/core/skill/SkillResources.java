package com.pilot.core.skill;

import com.pilot.core.util.Texts;
import com.pilot.kit.util.Checks;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

/**
 * 技能附属资源清点、安全路径校验、受限文本读取与 scripts/ 脚本路径解析工具
 */
final class SkillResources {

    private static final long MAX_FILE_BYTES = 1024L * 1024; // 单文件读入上限（1MB），防大文件撑爆提示词

    private SkillResources() {
    }

    /**
     * 递归列出技能目录内附属文件（排除 SKILL.md 与 .git/ 目录），路径统一用 / 分隔并受 MAX_FILES 上限约束
     */
    static List<String> listFiles(Path dir) {
        List<String> files = new ArrayList<>();

        // 先解析出目录真实路径，后面做符号链接防越界都拿它当基准
        Path realDir;
        try {
            realDir = dir.toRealPath();
        } catch (IOException e) {
            return List.of();
        }

        // 最多往下扫 6 层，剔除越界链接、SKILL.md 本身和 .git 内部文件，再截断到 MAX_FILES
        try (Stream<Path> walk = Files.walk(realDir, 6)) {
            walk.filter(path -> isContainedRegularFile(realDir, path))
                    .filter(path -> !path.getFileName().toString().equals("SKILL.md"))
                    .filter(path -> !insideGit(realDir, path))
                    .limit(SkillCatalog.MAX_FILES)
                    .forEach(path -> files.add(realDir.relativize(path).toString().replace('\\', '/')));
        } catch (IOException e) {
            return List.of();
        }

        files.sort(String::compareTo);
        return List.copyOf(files);
    }

    /**
     * 从 classpath 里的 files.txt 索引读取内置技能附带的资源清单
     */
    static List<String> listBuiltinFiles(ClassLoader loader, String slug) {
        String text = readClasspathText(loader, "skills/" + slug + "/files.txt");
        if (text == null || text.isBlank()) {
            return List.of();
        }
        return text.lines()
                .map(String::strip)
                .filter(line -> !line.isEmpty() && !line.startsWith("#"))
                .sorted()
                .toList();
    }

    /**
     * 按 UTF-8 读取 classpath 文本资源；不存在或读失败时返回 null
     */
    static String readClasspathText(ClassLoader loader, String resource) {
        try (InputStream stream = loader.getResourceAsStream(resource)) {
            if (stream == null) {
                return null;
            }
            return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            return null;
        }
    }

    /**
     * 读取技能目录内的文本文件（渐进披露第三层）：拦截目录逃逸、符号链接越界、二进制内容并按行/字节截断
     */
    static String readFile(Skill skill, String file) {
        Checks.isNotNull(skill, "技能不能为空");
        Path normalizedRel = normalizeRelativeFile(file, "非法的文件路径：" + file);
        String normalizedPath = normalizedRel.toString().replace('\\', '/');

        if (skill.manifest().source() == SkillSource.BUILTIN) {
            String resource = "skills/" + skill.manifest().name() + "/" + normalizedPath;
            String text = readClasspathText(SkillCatalog.class.getClassLoader(), resource);
            return Checks.isNotNull(text, "文件不存在或无法访问：" + normalizedPath);
        }

        // 1. 词法边界与 realpath 双重校验，拦截指向技能目录之外的符号链接
        Path root = skill.manifest().directory().toAbsolutePath().normalize();
        Path target = root.resolve(normalizedRel).normalize();
        Checks.isTrue(target.startsWith(root), "文件路径越出技能目录：" + file);

        Path realTarget;
        try {
            Path realRoot = root.toRealPath();
            realTarget = target.toRealPath();
            Checks.isTrue(realTarget.startsWith(realRoot) && Files.isRegularFile(realTarget),
                    "文件路径越出技能目录（符号链接）：" + file);
        } catch (IOException e) {
            throw new IllegalArgumentException("文件不存在或无法访问：" + file);
        }

        // 2. 读取字节、拦截二进制并按最大行数与字节数截断
        byte[] raw;
        try {
            raw = Files.readAllBytes(realTarget);
        } catch (IOException | OutOfMemoryError e) {
            throw new IllegalArgumentException("读取文件失败：" + normalizedPath);
        }
        Checks.isTrue(!Texts.isBinary(raw), "疑似二进制文件，不进入提示词：" + normalizedPath);
        String text = new String(raw, StandardCharsets.UTF_8);
        List<String> lines = text.lines().toList();
        if (lines.size() > SkillCatalog.MAX_FILE_LINES || raw.length > MAX_FILE_BYTES) {
            return String.join("\n", lines.subList(0, Math.min(lines.size(), SkillCatalog.MAX_FILE_LINES)))
                    + "\n…（超出 " + SkillCatalog.MAX_FILE_LINES + " 行上限，已截断）";
        }
        return text;
    }

    /**
     * 安全解析技能目录下 scripts/ 脚本的真实绝对路径，拒绝目录穿越与符号链接逃逸
     */
    static Path resolveScriptPath(Skill skill, String scriptFile) {
        // 先拦住空参和内置技能，内置技能打包在 jar 里没有本地 scripts 目录
        Checks.isNotNull(skill, "技能不能为空");
        Checks.isTrue(skill.manifest().source() != SkillSource.BUILTIN,
                "内置技能没有本地 scripts 目录：" + skill.manifest().name());

        // 规范化相对路径，并强制限定必须在 scripts/ 子目录下
        Path normalizedRel = normalizeRelativeFile(scriptFile, "仅允许引用技能目录 scripts/ 下的脚本文件：" + scriptFile);
        Checks.isTrue(normalizedRel.getNameCount() >= 2 && "scripts".equals(normalizedRel.getName(0).toString()),
                "仅允许引用技能目录 scripts/ 下的脚本文件：" + scriptFile);

        // 先做词法边界检查，提前挡掉拼接后越出目录的路径
        Path root = skill.manifest().directory().toAbsolutePath().normalize();
        Path scriptsRoot = root.resolve("scripts").normalize();
        Path target = root.resolve(normalizedRel).normalize();
        Checks.isTrue(target.startsWith(root) && target.startsWith(scriptsRoot), "脚本路径越出技能目录：" + scriptFile);

        // 再拿 realpath 复核一遍，防止 scripts/ 或脚本文件本身是跳出技能目录的软链接
        try {
            Path realRoot = root.toRealPath();
            Path realScripts = scriptsRoot.toRealPath();
            Path realTarget = target.toRealPath();
            Checks.isTrue(
                    realScripts.startsWith(realRoot)
                            && realTarget.startsWith(realRoot)
                            && realTarget.startsWith(realScripts)
                            && Files.isRegularFile(realTarget),
                    "脚本不存在或符号链接越出技能目录：" + scriptFile);
            return realTarget;
        } catch (IOException e) {
            throw new IllegalArgumentException("脚本不存在或无法访问：" + scriptFile);
        }
    }

    /**
     * 校验技能附属资源清单中的路径不会越出技能目录（含符号链接 realpath 复核）
     */
    static boolean isSafeFileEntry(Skill skill, String file) {
        if (skill == null || file == null || file.isBlank()) {
            return false;
        }

        // 先做纯相对路径语法校验，内置技能资源走 classpath 只需过这一关
        Path normalizedRel;
        try {
            normalizedRel = normalizeRelativeFile(file, "非法的文件路径");
        } catch (IllegalArgumentException e) {
            return false;
        }
        if (skill.manifest().source() == SkillSource.BUILTIN) {
            return true;
        }

        // 外部磁盘技能必须同时过词法边界、存在性和 realpath 复核，防软链接逃逸
        Path root = skill.manifest().directory().toAbsolutePath().normalize();
        Path target = root.resolve(normalizedRel).normalize();
        if (!target.startsWith(root)) {
            return false;
        }
        if (!Files.exists(target, LinkOption.NOFOLLOW_LINKS) && !Files.exists(target)) {
            return false;
        }
        try {
            Path realRoot = root.toRealPath();
            Path realTarget = target.toRealPath();
            return realTarget.startsWith(realRoot) && Files.isRegularFile(realTarget);
        } catch (IOException e) {
            return false;
        }
    }

    /**
     * 确认是普通文件且解析符号链接后依然落在技能真实目录内
     */
    private static boolean isContainedRegularFile(Path realDir, Path path) {
        if (!Files.isRegularFile(path)) {
            return false;
        }
        try {
            return path.toRealPath().startsWith(realDir);
        } catch (IOException e) {
            return false;
        }
    }

    /**
     * 判断路径在技能目录之后是否经过了 .git 目录，扫描附属文件时要避开仓库元数据
     */
    private static boolean insideGit(Path dir, Path path) {
        for (int i = dir.getNameCount(); i < path.getNameCount(); i++) {
            if (".git".equals(path.getName(i).toString())) {
                return true;
            }
        }
        return false;
    }

    /**
     * 把外部传入的相对路径统一成安全 Path：拒绝空串、绝对路径、Windows 盘符和 .. 上跳段
     */
    private static Path normalizeRelativeFile(String raw, String errorMessage) {
        // 先统一斜杠，挡住首尾斜杠和 Windows 盘符写法
        String cleaned = raw == null ? "" : raw.strip().replace('\\', '/');
        Checks.isTrue(
                !cleaned.isEmpty() && !cleaned.startsWith("/") && !cleaned.endsWith("/") && !hasWindowsDrive(cleaned),
                errorMessage);

        // 解析成 Path 并做 normalize，再拦截任何残留的 "." 或 ".." 段
        Path parsed;
        try {
            parsed = Path.of(cleaned);
        } catch (InvalidPathException e) {
            throw new IllegalArgumentException(errorMessage);
        }
        Checks.isTrue(!parsed.isAbsolute(), errorMessage);
        Path normalized = parsed.normalize();
        String text = normalized.toString().replace('\\', '/');
        Checks.isTrue(!text.isEmpty() && !".".equals(text) && !hasParentSegment(normalized), errorMessage);
        return normalized;
    }

    private static boolean hasWindowsDrive(String path) {
        return path.length() >= 2 && path.charAt(1) == ':';
    }

    /**
     * 检查路径分段里是否藏着 .. 上跳段
     */
    private static boolean hasParentSegment(Path path) {
        for (Path part : path) {
            if ("..".equals(part.toString())) {
                return true;
            }
        }
        return false;
    }
}
