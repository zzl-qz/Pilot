package com.pilot.server.skill;

import java.io.IOException;
import java.net.URI;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

import com.pilot.core.skill.SkillCatalog;
import com.pilot.core.util.FileTrees;
import com.pilot.kit.util.Checks;

import lombok.extern.slf4j.Slf4j;

/**
 * 技能安装暂存与落盘工具：负责候选技能布局发现、有界纯文件复制、事务切换与失败回滚。
 */
@Slf4j
final class SkillInstallStaging {

    private static final Pattern REPO_NAME = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$"); // 合法暂存目录段（防路径穿越）
    private static final int MAX_SCAN_DEPTH = 8; // 候选目录递归扫描最大深度
    private static final int MAX_CANDIDATES = 256; // 单次来源允许发现的最大候选技能数
    private static final Set<String> SKIPPED_DIRS = Set.of(".git", "node_modules"); // 扫描时忽略的目录名
    private static final List<String> STANDARD_SKILL_ROOTS = List.of("skills", ".agents/skills", ".claude/skills"); // 优先识别的标准集合目录

    private SkillInstallStaging() {
    }

    /** 提取来源目录名（URL 末段去除 .git 或本机末段目录名），异常段统一回退为 repository。 */
    static String repoNameOf(SkillInstallSource src) {
        String raw;
        if (src.isGit()) {
            String trimmed = URI.create(src.getValue()).getPath();
            while (trimmed.endsWith("/")) {
                trimmed = trimmed.substring(0, trimmed.length() - 1);
            }
            if (trimmed.endsWith(".git")) {
                trimmed = trimmed.substring(0, trimmed.length() - 4);
            }
            int slash = Math.max(trimmed.lastIndexOf('/'), trimmed.lastIndexOf('\\'));
            raw = slash >= 0 ? trimmed.substring(slash + 1) : trimmed;
        } else {
            Path path = Path.of(src.getValue()).normalize();
            raw = path.getFileName() == null ? "" : path.getFileName().toString();
        }
        if (raw.isEmpty() || ".".equals(raw) || "..".equals(raw)) {
            return "repository";
        }
        return raw;
    }

    /** 优先标准技能集合目录并递归发现嵌套分类目录，统一归一化复制到暂存 candidates 目录。 */
    static Path stageCandidates(Path stageRoot, Path repo, int stageMaxFiles, long stageMaxBytes) throws IOException {
        Path base = resolveScanBase(repo);
        List<Path> found = new ArrayList<>();
        Files.walkFileTree(base, Set.of(), MAX_SCAN_DEPTH, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                if (SKIPPED_DIRS.contains(dir.getFileName().toString())) return FileVisitResult.SKIP_SUBTREE;
                if (!Files.isRegularFile(dir.resolve("SKILL.md"), LinkOption.NOFOLLOW_LINKS)) {
                    return FileVisitResult.CONTINUE;
                }
                found.add(dir);
                Checks.isTrue(found.size() <= MAX_CANDIDATES,
                    () -> new IOException("来源超过 256 个技能，请使用具体技能目录链接"));
                return FileVisitResult.SKIP_SUBTREE;
            }
        });

        Path normalized = Files.createDirectories(stageRoot.resolve("candidates"));
        for (Path source : found.stream().sorted().toList()) {
            String name = SkillCatalog.installationName(source);
            Checks.isTrue(REPO_NAME.matcher(name).matches(),
                () -> new SkillInstallService.InstallException("技能名称不能作为安装目录：" + name));
            Path target = normalized.resolve(name);
            Checks.isTrue(!Files.exists(target),
                () -> new SkillInstallService.InstallException("来源包含多个同名技能 " + name + "，请使用具体技能目录链接"));
            copyTree(source, target, "技能候选", stageMaxFiles, stageMaxBytes);
        }
        return normalized;
    }

    /** 在同级临时目录完整复制并校验后再切换目标；切换失败时尽力恢复旧版本。 */
    static void replaceSkill(Path from, Path to, Path root, String name, int skillMaxFiles, long skillMaxBytes)
        throws IOException {
        Path transaction = Files.createTempDirectory(root.getParent(), ".pilot-skill-install-");
        Path next = transaction.resolve(name);
        Path previous = transaction.resolve(".previous");
        boolean[] retainedBackup = {false};
        try {
            copyTree(from, next, "技能", skillMaxFiles, skillMaxBytes);
            Checks.isTrue(!SkillCatalog.installationCandidates(transaction).find(name).isEmpty(),
                () -> new IOException("复制后的技能校验失败"));

            boolean hadPrevious = Files.exists(to, LinkOption.NOFOLLOW_LINKS);
            if (hadPrevious) Files.move(to, previous);
            moveIntoPlace(next, to, previous, hadPrevious, retainedBackup);
        } finally {
            if (!retainedBackup[0]) deleteTreeQuietly(transaction);
        }
    }

    private static void moveIntoPlace(Path next, Path to, Path previous, boolean hadPrevious, boolean[] retainedBackup)
        throws IOException {
        try {
            Files.move(next, to);
        } catch (IOException failure) {
            if (!hadPrevious) throw failure;
            restoreBackupOrThrow(previous, to, retainedBackup);
            throw failure;
        }
    }

    private static void restoreBackupOrThrow(Path previous, Path to, boolean[] retainedBackup) throws IOException {
        try {
            Files.move(previous, to);
        } catch (IOException recovery) {
            retainedBackup[0] = true;
            throw new IOException("安装失败；旧版本保留在 " + previous + "，请恢复此目录", recovery);
        }
    }

    /** 复制纯文件目录树，跳过 .git、拒绝符号链接与特殊文件，超过数量或体积上限立即中止。 */
    static void copyTree(Path from, Path to, String what, int maxFiles, long maxBytes) throws IOException {
        CopyBudget budget = new CopyBudget();
        Files.walkFileTree(from, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                if (".git".equals(dir.getFileName().toString())) {
                    return FileVisitResult.SKIP_SUBTREE;
                }
                Path target = to.resolve(from.relativize(dir).toString());
                Files.createDirectories(target);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                if (".git".equals(file.getFileName().toString())) {
                    return FileVisitResult.CONTINUE;
                }
                Checks.isTrue(attrs.isRegularFile() && !attrs.isSymbolicLink(),
                    () -> new IOException(what + "包含符号链接或特殊文件，无法安全导入：" + from.relativize(file)));
                budget.files += 1;
                budget.bytes += attrs.size();
                Checks.isTrue(budget.files <= maxFiles,
                    () -> new IOException(what + "文件数超过上限（" + maxFiles + "），已中止"));
                Checks.isTrue(budget.bytes <= maxBytes,
                    () -> new IOException(what + "体积超过上限（" + (maxBytes / 1024 / 1024) + "MB），已中止"));
                Files.copy(file, to.resolve(from.relativize(file).toString()), StandardCopyOption.REPLACE_EXISTING);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    static void deleteTreeQuietly(Path path) {
        try {
            deleteTree(path);
        } catch (IOException e) {
            log.warn("清理技能安装暂存目录失败：{}", path, e);
        }
    }

    static void deleteTree(Path path) throws IOException {
        if (Files.exists(path)) {
            FileTrees.delete(path);
        }
    }

    private static Path resolveScanBase(Path repo) {
        if (Files.isRegularFile(repo.resolve("SKILL.md"), LinkOption.NOFOLLOW_LINKS)) {
            return repo;
        }
        for (String candidateDir : STANDARD_SKILL_ROOTS) {
            Path known = repo.resolve(candidateDir);
            if (Files.isDirectory(known, LinkOption.NOFOLLOW_LINKS)) {
                return known;
            }
        }
        return repo;
    }

    private static class CopyBudget {
        private int files; // 已复制文件计数
        private long bytes; // 已复制总字节数
    }
}
