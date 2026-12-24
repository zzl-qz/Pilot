package com.pilot.server.skill;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import com.pilot.core.skill.SkillCatalog;
import com.pilot.core.skill.SkillManifest;
import com.pilot.core.skill.SkillProblem;
import com.pilot.kit.util.Checks;
import com.pilot.kit.wire.ApiStatus;
import com.pilot.server.store.PilotDataDir;

import lombok.Getter;

/**
 * 技能安装服务：将 Git 仓库或本机目录先暂存解析，再经事务复制安装到项目级或用户级技能目录。
 * 安装全程不执行包内脚本、不保留 .git 目录，同名冲突默认拒绝并在显式覆盖时原子切换。
 */
@Component
public class SkillInstallService {

    private static final SecureRandom RANDOM = new SecureRandom(); // 预览 token 随机数源
    private static final long DEFAULT_TOKEN_TTL_MS = 10L * 60 * 1000; // 预览 token 默认存活时长（10 分钟）
    private static final int DEFAULT_STAGE_MAX_FILES = 2000; // 暂存阶段单次复制最大文件数
    private static final long DEFAULT_STAGE_MAX_BYTES = 64L * 1024 * 1024; // 暂存阶段单次复制最大体积
    private static final int DEFAULT_SKILL_MAX_FILES = 500; // 单个技能安装最大文件数
    private static final long DEFAULT_SKILL_MAX_BYTES = 20L * 1024 * 1024; // 单个技能安装最大体积
    private static final String EMPTY_GUIDANCE_MESSAGE = "来源里没有找到技能：支持三种布局——根目录直接放 SKILL.md（单技能）、"
        + "每个一级子目录各一个（集合仓）、或 skills/<名字>/SKILL.md 包裹布局（如 anthropics/skills）";

    /** 安装器对用户可读的业务失败；由全局异常处理器统一映射为 400。 */
    @ApiStatus(value = 400, fallback = "安装失败")
    public static class InstallException extends RuntimeException {
        public InstallException(String message) {
            super(message);
        }
    }

    /** 远程来源拉取策略；生产使用 {@link SkillDownloader}，测试可注入假实现避免依赖网络。 */
    public interface Cloner {
        void clone(String url, Path targetDir) throws Exception;

        default void clone(String url, Path targetDir, String ref, String path) throws Exception {
            clone(url, targetDir);
        }
    }

    public record Candidate(String name, String description, String command, boolean valid, String reason) {
    }

    public record Preview(String token, String kind, List<Candidate> candidates, String message) {
    }

    public record Outcome(String name, String status, String reason) {
    }

    public record InstallResult(List<Outcome> results) {
    }

    private final SkillService skills; // 技能目录与开关管理服务
    private final PilotDataDir dataDir; // 应用数据目录（用于暂存与用户级目录定位）
    private final Cloner cloner; // 远程技能仓库下载/克隆策略
    private final long tokenTtlMs; // 暂存预览 token 过期时长（毫秒）
    private final int stageMaxFiles; // 暂存阶段允许的最大文件数
    private final long stageMaxBytes; // 暂存阶段允许的最大体积
    private final int skillMaxFiles; // 单个技能落盘允许的最大文件数
    private final long skillMaxBytes; // 单个技能落盘允许的最大体积
    private final ConcurrentHashMap<String, Staged> staged = new ConcurrentHashMap<>(); // 预览 token -> 暂存记录

    @Autowired
    public SkillInstallService(SkillService skills, PilotDataDir dataDir) {
        this(skills, dataDir, new SkillDownloader(new SkillGitCloner()), DEFAULT_TOKEN_TTL_MS, DEFAULT_STAGE_MAX_FILES,
            DEFAULT_STAGE_MAX_BYTES, DEFAULT_SKILL_MAX_FILES, DEFAULT_SKILL_MAX_BYTES);
    }

    /** 完整构造：供测试注入自定义克隆器与限流上限。 */
    public SkillInstallService(SkillService skills, PilotDataDir dataDir, Cloner cloner, long tokenTtlMs,
        int stageMaxFiles, long stageMaxBytes, int skillMaxFiles, long skillMaxBytes) {
        this.skills = Checks.isNotNull(skills, "skills 不能为空");
        this.dataDir = Checks.isNotNull(dataDir, "dataDir 不能为空");
        this.cloner = Checks.isNotNull(cloner, "cloner 不能为空");
        this.tokenTtlMs = tokenTtlMs;
        this.stageMaxFiles = stageMaxFiles;
        this.stageMaxBytes = stageMaxBytes;
        this.skillMaxFiles = skillMaxFiles;
        this.skillMaxBytes = skillMaxBytes;
    }

    /** 拉取来源到暂存区并解析全部候选技能，不执行实际安装。 */
    public Preview preview(String source, String workspace) {
        return preview(source, workspace, null, null);
    }

    /** 按指定 ref 与相对子目录拉取来源到暂存区并解析候选技能。 */
    public Preview preview(String source, String workspace, String ref, String path) {
        requireEnabled();
        sweep();
        SkillInstallSource src = SkillInstallSource.parse(source, ref, path);
        String token = newToken();
        // 每次预览使用独立的临时目录，选好候选后再按编号取回这一份。
        Path stageRoot = dataDir.file("tmp", "skill-install", token);
        try {
            Files.createDirectories(stageRoot);
            Path repo = stageRoot.resolve("source").resolve(SkillInstallStaging.repoNameOf(src));
            Files.createDirectories(repo.getParent());
            if (src.isGit()) {
                cloner.clone(src.getValue(), repo, src.getRef(), src.getPath());
            } else {
                SkillInstallStaging.copyTree(Path.of(src.getValue()), repo, "来源", stageMaxFiles, stageMaxBytes);
            }

            // 用户可以只选仓库里的某个子目录，先确认它还在仓库里面。
            Path selected = src.getPath().isEmpty() ? repo : repo.resolve(src.getPath()).normalize();
            Checks.isTrue(selected.startsWith(repo) && Files.isDirectory(selected, LinkOption.NOFOLLOW_LINKS),
                () -> new InstallException("来源中没有找到技能目录：" + src.getPath()));

            Path scanRoot = SkillInstallStaging.stageCandidates(stageRoot, selected, stageMaxFiles, stageMaxBytes);
            SkillCatalog catalog = SkillCatalog.installationCandidates(scanRoot);
            List<Candidate> candidates = new ArrayList<>();
            for (SkillManifest manifest : catalog.list()) {
                candidates.add(new Candidate(manifest.name(), manifest.description(), manifest.command(), true, null));
            }
            // 校验失败的技能也列出来，用户才能知道是链接不对还是技能文件有问题。
            for (SkillProblem problem : catalog.invalid()) {
                candidates.add(new Candidate(problem.name(), null, null, false, problem.reason()));
            }
            String message = candidates.isEmpty() ? EMPTY_GUIDANCE_MESSAGE : null;
            staged.put(token, new Staged(stageRoot, scanRoot, System.currentTimeMillis()));
            return new Preview(token, src.isGit() ? "git" : "local", List.copyOf(candidates), message);
        } catch (InstallException e) {
            // 只有生成预览后才需要保留临时目录，出错或取消时都要清理。
            SkillInstallStaging.deleteTreeQuietly(stageRoot);
            throw e;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            SkillInstallStaging.deleteTreeQuietly(stageRoot);
            throw new InstallException("技能下载已取消");
        } catch (Exception e) {
            SkillInstallStaging.deleteTreeQuietly(stageRoot);
            throw new InstallException("读取来源失败：" + e.getMessage());
        }
    }

    /**
     * 将暂存预览中选中的技能逐个复制到目标根目录，返回 installed / conflict / invalid / error 逐项结果。
     */
    public synchronized InstallResult install(String token, List<String> names, boolean project, String workspace,
        boolean overwrite) {
        requireEnabled();
        sweep();
        Staged entry = Checks.isNotNull(token == null ? null : staged.get(token),
            () -> new InstallException("预览不存在或已过期（10 分钟），请重新查看内容"));
        Checks.isTrue(names != null && !names.isEmpty(), () -> new InstallException("请选择要安装的技能"));

        SkillCatalog catalog = SkillCatalog.installationCandidates(entry.getScanRoot());
        Set<String> valid = catalog.list().stream().map(SkillManifest::name).collect(Collectors.toSet());
        Path root = (project ? skills.projectRootFor(workspace) : skills.userRootOf()).toAbsolutePath().normalize();
        Path scanRootNormalized = entry.getScanRoot().normalize();
        try {
            Files.createDirectories(root);
        } catch (IOException e) {
            throw new InstallException("创建目标目录失败：" + root);
        }

        List<Outcome> results = new ArrayList<>();
        for (String requested : names) {
            String name = requested == null ? "" : requested.strip();
            if (!valid.contains(name)) {
                results.add(new Outcome(name.isEmpty() ? "（空）" : name, "invalid", "该技能在来源中无效或不存在，无法安装"));
                continue;
            }
            // 目录名已受合法规则约束，这里仍做 normalize + startsWith 兜底防路径穿越
            Path from = entry.getScanRoot().resolve(name).normalize();
            Path to = root.resolve(name).normalize();
            if (!from.startsWith(scanRootNormalized) || !to.startsWith(root)) {
                results.add(new Outcome(name, "invalid", "非法的技能目录路径"));
                continue;
            }
            if (Files.isSymbolicLink(to)) {
                results.add(new Outcome(name, "error", "目标是符号链接，请先处理目标目录"));
                continue;
            }
            if (Files.exists(to) && !overwrite) {
                results.add(new Outcome(name, "conflict", "目标目录已存在（同名技能或遗留目录）"));
                continue;
            }
            try {
                SkillInstallStaging.replaceSkill(from, to, root, name, skillMaxFiles, skillMaxBytes);
                results.add(new Outcome(name, "installed", null));
            } catch (IOException e) {
                results.add(new Outcome(name, "error", e.getMessage()));
            }
        }

        // token 仅由 TTL 回收，支持同一次预览分批安装或冲突后立即覆盖
        return new InstallResult(List.copyOf(results));
    }

    /** 清理已超过 TTL 的暂存目录；在 preview 与 install 入口按需触发，不额外起定时任务。 */
    synchronized void sweep() {
        long now = System.currentTimeMillis();
        for (var entry : staged.entrySet()) {
            if (now - entry.getValue().getCreatedAt() >= tokenTtlMs) {
                staged.remove(entry.getKey());
                SkillInstallStaging.deleteTreeQuietly(entry.getValue().getRoot());
            }
        }
    }

    private void requireEnabled() {
        Checks.isTrue(skills.enabled(), () -> new InstallException("技能功能已关闭（pilot.skills.enabled=false）"));
    }

    /** 预览编号同时用作临时目录名，每次生成一份新的随机值。 */
    private static String newToken() {
        byte[] bytes = new byte[16];
        RANDOM.nextBytes(bytes);
        StringBuilder text = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            text.append(Character.forDigit((b >> 4) & 0xf, 16)).append(Character.forDigit(b & 0xf, 16));
        }
        return text.toString();
    }

    @Getter
    private static class Staged {
        private final Path root; // 本次预览的暂存根目录
        private final Path scanRoot; // 归一化候选技能扫描目录
        private final long createdAt; // 暂存创建时间戳（毫秒）

        Staged(Path root, Path scanRoot, long createdAt) {
            this.root = root;
            this.scanRoot = scanRoot;
            this.createdAt = createdAt;
        }
    }
}
