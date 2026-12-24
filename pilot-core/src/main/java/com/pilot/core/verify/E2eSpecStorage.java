package com.pilot.core.verify;

import com.pilot.core.util.FileTrees;
import com.pilot.core.workspace.WorkspaceViolationException;
import com.pilot.kit.util.Checks;
import com.pilot.kit.wire.Jsons;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;

/**
 * E2E 验收契约与报告的工作区安全持久化协作类：负责 `.pilot/e2e/` 契约的读写列举与 `.pilot/workflows/<sessionId>/e2e-report.md` 原子落盘
 */
@Slf4j
final class E2eSpecStorage {

    static final long MAX_FILE_READ_BYTES = 4L * 1024 * 1024; // 契约与落盘校验文件单次读取大小上限

    private E2eSpecStorage() {
    }

    /**
     * 将 E2E 验收报告以 Markdown 原子写入 `.pilot/workflows/<sessionId>/e2e-report.md`
     */
    static String saveReport(Path workspace, String sessionId, E2eSpecReport report) {
        if (workspace == null || report == null) {
            return "";
        }

        // 计算报告在工作区里的相对路径，先写回报告正文再原子落盘
        Path root = workspace.toAbsolutePath().normalize();
        Path target = FileTrees.workflowDir(root, sessionId).resolve("e2e-report.md");
        String relative = root.relativize(target.toAbsolutePath().normalize()).toString().replace('\\', '/');
        try {
            FileTrees.writeAtomic(target, report.withPersistedReportPath(relative).toMarkdown());
            return relative;
        } catch (IOException e) {
            // 报告落盘失败只打告警不拖垮主流程，返回空串表示未生成文件
            log.warn("写入 E2E 验收报告失败 ({}): {}", target, e.getMessage());
            return "";
        }
    }

    /**
     * 将 E2E 验收契约持久化到 `.pilot/e2e/<name>.json`，沉淀为回归套件
     */
    static String saveSpec(Path workspace, String specName, E2eAcceptanceSpec spec) throws IOException {
        Checks.isNotNull(workspace, "workspace 不能为空");
        Checks.isNotNull(spec, "E2E 验收契约不能为空");
        spec.validate();

        // 规范化契约文件名并逐层复核目录符号链接与路径边界
        String safeName = E2eAcceptanceSpec.sanitizeSpecName(
                specName == null || specName.isBlank() ? spec.name() : specName);
        Path root = workspace.toAbsolutePath().normalize().toRealPath();
        Path pilotDir = root.resolve(".pilot");
        assertSafeOptionalWorkspaceDir(root, pilotDir, ".pilot");
        Path e2eDir = pilotDir.resolve("e2e");
        assertSafeOptionalWorkspaceDir(root, e2eDir, ".pilot/e2e");

        Path target = e2eDir.resolve(safeName + ".json").normalize();
        Checks.isTrue(target.startsWith(e2eDir), () -> new WorkspaceViolationException("契约路径越界: " + safeName));
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            Checks.isTrue(!Files.isSymbolicLink(target),
                    () -> new WorkspaceViolationException("拒绝通过符号链接写入契约文件: " + safeName));
        }

        // 美化序列化并原子写入
        String json = Jsons.mapper().writerWithDefaultPrettyPrinter().writeValueAsString(spec) + "\n";
        FileTrees.writeAtomic(target, json);
        return root.relativize(target).toString().replace('\\', '/');
    }

    /**
     * 从工作区 `.pilot/e2e/` 安全加载指定名称或相对路径的 E2E 契约
     */
    static E2eAcceptanceSpec loadSpec(Path workspace, String nameOrPath) throws IOException {
        Checks.isNotNull(workspace, "workspace 不能为空");
        String raw = Checks.isNotBlank(nameOrPath, "specPath 不能为空");

        Path root = workspace.toAbsolutePath().normalize().toRealPath();
        Path pilotDir = root.resolve(".pilot");
        assertSafeOptionalWorkspaceDir(root, pilotDir, ".pilot");
        Path e2eDir = pilotDir.resolve("e2e");
        Checks.isTrue(Files.isDirectory(e2eDir, LinkOption.NOFOLLOW_LINKS) && !Files.isSymbolicLink(e2eDir)
                && e2eDir.toRealPath().startsWith(root), "工作区尚无 .pilot/e2e 契约目录");
        Path realE2eDir = e2eDir.toRealPath();

        String normalized = raw.replace('\\', '/');
        while (normalized.startsWith("./")) {
            normalized = normalized.substring(2);
        }
        Path candidate = normalized.startsWith(".pilot/e2e/")
                ? realE2eDir.resolve(normalized.substring(".pilot/e2e/".length())).normalize()
                : realE2eDir.resolve(E2eAcceptanceSpec.sanitizeSpecName(normalized) + ".json").normalize();

        // 先校验路径边界，再探测文件存在性，杜绝跨目录存在性探测
        Checks.isTrue(candidate.startsWith(realE2eDir),
                () -> new WorkspaceViolationException("拒绝读取 .pilot/e2e 目录之外的文件: " + raw));
        Checks.isTrue(!Files.isSymbolicLink(candidate),
                () -> new WorkspaceViolationException("拒绝通过符号链接读取 E2E 契约: " + raw));
        Checks.isTrue(Files.isRegularFile(candidate, LinkOption.NOFOLLOW_LINKS), "未找到 E2E 验收契约: " + raw);

        Path realFile = candidate.toRealPath();
        Checks.isTrue(realFile.startsWith(realE2eDir),
                () -> new WorkspaceViolationException("拒绝读取 .pilot/e2e 目录之外的文件: " + raw));
        Checks.isTrue(Files.size(realFile) <= MAX_FILE_READ_BYTES, "E2E 契约文件过大: " + raw);
        return E2eAcceptanceSpec.parse(Files.readString(realFile, StandardCharsets.UTF_8));
    }

    /**
     * 列举工作区 `.pilot/e2e/` 下的所有契约相对路径
     */
    static List<String> listSpecs(Path workspace) {
        if (workspace == null || !Files.isDirectory(workspace)) {
            return List.of();
        }
        try {
            // 校验 .pilot/e2e 是真实子目录且不是符号链接，防路径逃逸
            Path root = workspace.toAbsolutePath().normalize().toRealPath();
            Path e2eDir = root.resolve(".pilot").resolve("e2e");
            if (!Files.isDirectory(e2eDir) || Files.isSymbolicLink(e2eDir) || !e2eDir.toRealPath().startsWith(root)) {
                return List.of();
            }

            // 只收集普通 JSON 契约文件，过滤掉符号链接并按路径排序
            try (Stream<Path> entries = Files.list(e2eDir)) {
                return entries.filter(Files::isRegularFile)
                        .filter(p -> !Files.isSymbolicLink(p))
                        .filter(p -> p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".json"))
                        .sorted()
                        .map(p -> root.relativize(p).toString().replace('\\', '/'))
                        .toList();
            }
        } catch (IOException e) {
            log.debug("列举 .pilot/e2e 契约失败: {}", e.getMessage());
            return List.of();
        }
    }

    /** 目录若已存在，必须确认是工作区内的普通真实目录，拒绝符号链接偷渡 */
    private static void assertSafeOptionalWorkspaceDir(Path realRoot, Path dir, String label) throws IOException {
        if (!Files.exists(dir, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        Checks.isTrue(!Files.isSymbolicLink(dir) && Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)
                && dir.toRealPath().startsWith(realRoot),
                () -> new WorkspaceViolationException(label + " 目录越界或为符号链接"));
    }
}
