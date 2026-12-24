package com.pilot.core.plugin;

import com.pilot.kit.util.Checks;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;

/**
 * 插件包文件安全校验、受限拷贝与六类组件目录发现工具
 */
@Slf4j
final class PluginBundleFiles {

    private static final int MAX_COPY_FILES = 500;
    private static final long MAX_COPY_BYTES = 32L * 1024 * 1024;
    private static final String EXTERNAL_TOOL_MANIFEST = "manifest.json";

    private PluginBundleFiles() {
    }

    /**
     * 清点插件包内的技能、代理、规则、MCP、Hook 与外部工具组件路径
     */
    static PluginBundle.ComponentInventory inspectComponents(Path rootDir, PluginManifest.Components components) {
        Path skillsRoot = safeResolveInside(rootDir, components.skillsDir());
        int skillCount = skillsRoot != null && isSafeDir(skillsRoot) ? countSkills(skillsRoot) : 0;
        List<Path> skillDirs = skillCount > 0 ? List.of(skillsRoot) : List.of();
        List<Path> agentFiles = listMarkdownFiles(safeResolveInside(rootDir, components.agentsDir()));
        List<Path> ruleFiles = listMarkdownFiles(safeResolveInside(rootDir, components.rulesDir()));
        List<Path> mcpFiles = singleRegularFile(safeResolveInside(rootDir, components.mcpConfig()));
        List<Path> hookFiles = singleRegularFile(safeResolveInside(rootDir, components.hooksConfig()));
        List<Path> toolDirs = discoverToolDirs(safeResolveInside(rootDir, components.toolsDir()));
        return new PluginBundle.ComponentInventory(skillDirs, agentFiles, ruleFiles, mcpFiles, hookFiles, toolDirs,
                skillCount);
    }

    /**
     * 安全递归拷贝插件源目录到目标暂存目录：拒绝符号链接、路径穿越与超限文件/体积
     */
    static void copyDirectorySafely(Path sourceRoot, Path targetRoot) throws IOException {
        Path normalizedTarget = targetRoot.toAbsolutePath().normalize();
        AtomicInteger fileCount = new AtomicInteger();
        AtomicLong totalBytes = new AtomicLong();

        // 逐个目录和文件递归拷贝：拒掉所有符号链接，实时卡住文件数（<=500）与总字节（<=32 MiB）并防路径穿越
        Files.walkFileTree(sourceRoot, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                Checks.isTrue(!Files.isSymbolicLink(dir), "插件包内不允许包含符号链接目录：" + dir.getFileName());
                Path relative = sourceRoot.relativize(dir);
                Path dest = normalizedTarget.resolve(relative).normalize();
                Checks.isTrue(dest.startsWith(normalizedTarget), "检测到非法目录路径穿越：" + relative);
                Files.createDirectories(dest);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                Checks.isTrue(!Files.isSymbolicLink(file) && !attrs.isSymbolicLink(),
                        "插件包内不允许包含符号链接文件：" + file.getFileName());
                Checks.isTrue(fileCount.incrementAndGet() <= MAX_COPY_FILES,
                        "插件包文件数超过上限 " + MAX_COPY_FILES);
                Checks.isTrue(totalBytes.addAndGet(attrs.size()) <= MAX_COPY_BYTES,
                        "插件包总大小超过 32 MiB 上限");
                Path relative = sourceRoot.relativize(file);
                Path dest = normalizedTarget.resolve(relative).normalize();
                Checks.isTrue(dest.startsWith(normalizedTarget), "检测到非法文件路径穿越：" + relative);
                Files.copy(file, dest, StandardCopyOption.REPLACE_EXISTING);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    /**
     * 校验插件 id 并解析其在安装根目录下的直接子目录（防目录越界）
     */
    static Path resolveChildDirectory(Path rootDir, String id) {
        validateId(id);
        Path normalizedRoot = rootDir.toAbsolutePath().normalize();
        Path child = normalizedRoot.resolve(id).toAbsolutePath().normalize();
        Checks.isTrue(child.startsWith(normalizedRoot) && normalizedRoot.equals(child.getParent()),
                "插件目录越界：" + id);
        return child;
    }

    static void validateId(String id) {
        Checks.isTrue(PluginManifest.isValidId(id), "非法的插件 id：" + id);
    }

    static boolean isSafeDir(Path dir) {
        return !Files.isSymbolicLink(dir) && Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS);
    }

    // 尽量解析真实磁盘路径用于目录包含关系校验，目录尚未落盘或无权限时退回规范化路径
    static Path realPathOrNormalized(Path path) {
        try {
            return path.toRealPath();
        } catch (IOException e) {
            log.warn("解析插件路径 realpath 失败，退回规范化路径（{}）：{}", path, e.getMessage());
            return path.toAbsolutePath().normalize();
        }
    }

    // 统计技能个数：根目录直接含 SKILL.md 算 1 个，否则数一层子目录里有 SKILL.md 的数量
    private static int countSkills(Path skillsRoot) {
        if (Files.isRegularFile(skillsRoot.resolve("SKILL.md"), LinkOption.NOFOLLOW_LINKS)) {
            return 1;
        }
        try (Stream<Path> entries = Files.list(skillsRoot)) {
            return (int) entries.filter(PluginBundleFiles::isSafeDir)
                    .filter(dir -> Files.isRegularFile(dir.resolve("SKILL.md"), LinkOption.NOFOLLOW_LINKS))
                    .count();
        } catch (IOException e) {
            log.warn("统计插件技能目录失败（{}）：{}", skillsRoot, e.getMessage());
            return 0;
        }
    }

    // 列出目录下直属的普通 .md 文件（跳过符号链接），按文件名排序保证加载顺序稳定
    private static List<Path> listMarkdownFiles(Path dir) {
        if (dir == null || !isSafeDir(dir)) {
            return List.of();
        }

        // 用 NOFOLLOW_LINKS 拒绝软链，排序后再返回避免不同文件系统枚举顺序漂移
        try (Stream<Path> entries = Files.list(dir)) {
            return entries.filter(path -> !Files.isSymbolicLink(path))
                    .filter(path -> Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS))
                    .filter(path -> path.getFileName().toString().endsWith(".md"))
                    .sorted(Comparator.comparing(path -> path.getFileName().toString()))
                    .toList();
        } catch (IOException e) {
            log.warn("扫描插件 Markdown 组件失败（{}）：{}", dir, e.getMessage());
            return List.of();
        }
    }

    // 检查单个配置文件是否为非符号链接的普通文件，存在则返回单元素列表
    private static List<Path> singleRegularFile(Path file) {
        if (file == null || Files.isSymbolicLink(file) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            return List.of();
        }
        return List.of(file);
    }

    // 发现外部工具目录：既支持 tools/ 本身放 manifest.json，也支持 tools/<子目录>/manifest.json 多工具打包
    private static List<Path> discoverToolDirs(Path toolsRoot) {
        if (toolsRoot == null || !isSafeDir(toolsRoot)) {
            return List.of();
        }

        // 先检查 tools 根目录自身，再扫直接子目录中带 manifest.json 的安全目录
        List<Path> found = new ArrayList<>();
        if (Files.isRegularFile(toolsRoot.resolve(EXTERNAL_TOOL_MANIFEST), LinkOption.NOFOLLOW_LINKS)) {
            found.add(toolsRoot);
        }
        try (Stream<Path> entries = Files.list(toolsRoot)) {
            entries.filter(PluginBundleFiles::isSafeDir)
                    .filter(dir -> Files.isRegularFile(dir.resolve(EXTERNAL_TOOL_MANIFEST), LinkOption.NOFOLLOW_LINKS))
                    .sorted(Comparator.comparing(path -> path.getFileName().toString()))
                    .forEach(found::add);
        } catch (IOException e) {
            log.warn("扫描插件工具目录失败（{}）：{}", toolsRoot, e.getMessage());
        }
        return List.copyOf(found);
    }

    // 把组件相对路径解析到插件根目录内，越界时返回 null 拦截
    private static Path safeResolveInside(Path rootDir, String relativePath) {
        Path resolved = rootDir.resolve(relativePath).toAbsolutePath().normalize();
        return resolved.startsWith(rootDir) ? resolved : null;
    }
}
