package com.pilot.core.loop;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import com.pilot.core.quality.TextChange;
import com.pilot.core.quality.VerificationCheck;
import com.pilot.core.util.Sha256;
import com.pilot.core.util.Texts;
import com.pilot.core.verify.VerifyCoordinator;

import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

/**
 * 收尾门工作区扫描与跨文件查重工具：检测跨文件新增重复逻辑块、残留临时文件、可验证源码与测试入口清单。
 */
@Slf4j
final class CompletionGateWorkspaceScanner {

    private static final int DUPLICATE_MIN_FILES = 3; // 跨文件查重最少涉及文件数
    private static final int DUPLICATE_WINDOW_LINES = 8; // 滑动窗口行数
    private static final int DUPLICATE_MIN_WINDOW_CHARS = 100; // 窗口最小有效字符数
    private static final int MAX_DUPLICATE_CLUSTERS = 3; // 最多报告重复簇数量
    private static final long MAX_SCAN_FILE_BYTES = 512L * 1024L; // 单文件查重上限 512KB，跳过大文件防 OOM
    private static final List<String> PROJECT_TEST_MANIFESTS = List.of("pom.xml", "build.gradle", "build.gradle.kts", // 常见多语言构建/测试清单
        "package.json", "Cargo.toml", "go.mod", "pyproject.toml", "pytest.ini");

    /** 带原始行号和归一化文本的单行代码快照 */
    @Getter
    private static class NumberedLine {

        private final int lineNumber; // 原文件行号（1 基）
        private final String normalized; // 归一化后的代码文本
        private final String preview; // 去除首尾空白的原始行预览

        NumberedLine(int lineNumber, String normalized, String preview) {
            this.lineNumber = lineNumber;
            this.normalized = normalized;
            this.preview = preview;
        }
    }

    /** 单个文件内命中的重复窗口位置 */
    @Getter
    private static class DuplicateHit {

        private final String file; // 命中文件路径
        private final int startLine; // 重复窗口起始行号
        private final String preview; // 起始行预览

        DuplicateHit(String file, int startLine, String preview) {
            this.file = file;
            this.startLine = startLine;
            this.preview = preview;
        }
    }

    private CompletionGateWorkspaceScanner() {
    }

    /** 改动里是否包含可验证代码文件；纯文档、元信息与临时文件不强制跑构建 */
    static boolean touchesCode(Collection<String> changedFiles) {
        return VerificationCheck.touchesVerifiableCode(changedFiles);
    }

    /** 判断改动里有没有碰非纯配置文件的源码，避免只改 yml/properties 也硬催跑单测 */
    static boolean touchesNonConfigSource(Set<String> changedFiles) {
        for (String path : changedFiles) {
            if (!VerificationCheck.isVerifiableFile(path)) {
                continue;
            }
            String lower = path.strip().toLowerCase(Locale.ROOT);
            if (!lower.endsWith(".yml") && !lower.endsWith(".yaml") && !lower.endsWith(".properties")
                && !lower.endsWith(".ini") && !lower.endsWith(".conf") && !lower.endsWith(".cfg")
                && !lower.endsWith(".env")) {
                return true;
            }
        }
        return false;
    }

    /** 判断项目有没有可执行的测试入口（优先查增量推荐测试，兜底看根目录构建清单） */
    static boolean hasAvailableTestCommand(VerifyCoordinator verifyCoordinator, Path workspace,
        Set<String> changedFiles) {
        if (workspace == null) {
            return false;
        }
        if (!verifyCoordinator.suggestIncrementalTests(workspace, changedFiles, 1).isEmpty()) {
            return true;
        }
        for (String manifest : PROJECT_TEST_MANIFESTS) {
            if (Files.isRegularFile(workspace.resolve(manifest))) {
                return true;
            }
        }
        return false;
    }

    /** 过滤掉临时/备份文件后，筛出真正的实质可验证源码文件 */
    static List<String> substantiveCodeFiles(Set<String> changedFiles) {
        return changedFiles.stream().filter(path -> path != null && !path.isBlank() && scratchToken(path) == null
            && VerificationCheck.touchesVerifiableCode(List.of(path))).toList();
    }

    /** 找出本轮产生的、用户目标里没显式点名且磁盘上还残留着的临时/备份文件 */
    static List<String> remainingScratchFiles(String goal, Set<String> changedFiles, Path workspace) {
        String lowerGoal = goal == null ? "" : goal.toLowerCase(Locale.ROOT);
        Path root = workspace == null ? null : workspace.toAbsolutePath().normalize();

        // 逐个校验：命中临时文件名特征、不是用户明确要建的文件、且在工作区内依然存在
        return changedFiles.stream().filter(path -> {
            String token = scratchToken(path);
            if (token == null || (!lowerGoal.isEmpty() && lowerGoal.contains(token))) {
                return false;
            }
            if (root == null) {
                return true;
            }
            Path resolved = root.resolve(path).normalize();
            return resolved.startsWith(root) && Files.exists(resolved);
        }).sorted().toList();
    }

    static String scratchToken(String rawPath) {
        return VerificationCheck.scratchToken(rawPath);
    }

    /** 向上查找 .git 标记判断是不是 Git 仓库（workspace 为 null 时默认放行兼容纯内存单测） */
    static boolean isGitWorkspace(Path workspace) {
        if (workspace == null) {
            return true;
        }
        Path current = workspace.toAbsolutePath().normalize();
        while (current != null) {
            if (Files.exists(current.resolve(".git"))) {
                return true;
            }
            current = current.getParent();
        }
        return false;
    }

    /** 零 LLM 确定性查重：识别 >=3 个修改文件中新增的 >=8 行相同归一化逻辑块 */
    static List<String> detectCrossFileDuplicateBlocks(Path workspace, List<String> codeFiles,
        Map<String, TextChange> qualityChanges) {
        if (codeFiles == null || codeFiles.size() < DUPLICATE_MIN_FILES) {
            return List.of();
        }

        // 1. 为每个改动文件提取新增逻辑行的 8 行滑动窗口哈希，归桶汇总
        Map<String, List<DuplicateHit>> buckets = new LinkedHashMap<>();
        for (String path : codeFiles) {
            indexFileDuplicateWindows(workspace, path, qualityChanges, buckets);
        }

        // 2. 筛出跨 >=3 个文件命中的桶，按文件集合去重（避免相邻滑动窗口重复报同一组文件），最多报 3 簇
        List<String> findings = new ArrayList<>();
        Set<String> reportedFileSets = new HashSet<>();
        for (List<DuplicateHit> hits : buckets.values()) {
            if (hits.size() < DUPLICATE_MIN_FILES) {
                continue;
            }
            String fileSetKey = hits.stream().map(DuplicateHit::getFile).sorted().collect(Collectors.joining("|"));
            if (!reportedFileSets.add(fileSetKey)) {
                continue;
            }
            String locations =
                hits.stream().map(h -> h.getFile() + ":L" + h.getStartLine()).collect(Collectors.joining("、"));
            findings.add(locations + "（约 " + DUPLICATE_WINDOW_LINES + "+ 行相同逻辑，起始：` "
                + Texts.oneLine(hits.getFirst().getPreview(), 60) + " `）");
            if (findings.size() >= MAX_DUPLICATE_CLUSTERS) {
                break;
            }
        }
        return findings;
    }

    /** 对单个文件的新增行做 8 行滑动窗口哈希并写入全局桶（同文件同哈希只记一次防自重复凑数） */
    private static void indexFileDuplicateWindows(Path workspace, String path, Map<String, TextChange> qualityChanges,
        Map<String, List<DuplicateHit>> buckets) {
        List<NumberedLine> added = extractAddedSubstantiveLines(workspace, path, qualityChanges);
        if (added.size() < DUPLICATE_WINDOW_LINES) return;
        Set<String> seenInFile = new HashSet<>();
        for (int i = 0; i + DUPLICATE_WINDOW_LINES <= added.size(); i++) {
            String key = buildWindowHash(added, i);
            if (key == null || !seenInFile.add(key)) continue;
            NumberedLine first = added.get(i);
            buckets.computeIfAbsent(key, ignored -> new ArrayList<>())
                .add(new DuplicateHit(path, first.getLineNumber(), first.getPreview()));
        }
    }

    /** 计算 8 行窗口的 SHA-256 指纹，有效字符太少（如纯样板短行）返回 null 避免误报 */
    private static String buildWindowHash(List<NumberedLine> added, int start) {
        StringBuilder window = new StringBuilder();
        int chars = 0;
        for (int k = 0; k < DUPLICATE_WINDOW_LINES; k++) {
            String norm = added.get(start + k).getNormalized();
            window.append(norm).append('\n');
            chars += norm.length();
        }
        return chars < DUPLICATE_MIN_WINDOW_CHARS ? null : Sha256.hex(window.toString());
    }

    /** 提取文件里本次新增的有效逻辑行（优先用内存中的 TextChange.after，再减去改前已有的归一化行） */
    private static List<NumberedLine> extractAddedSubstantiveLines(Path workspace, String path,
        Map<String, TextChange> qualityChanges) {
        TextChange change = findTextChange(qualityChanges, path);
        String afterText = change != null ? change.after() : readWorkspaceFile(workspace, path);
        if (afterText == null || afterText.isBlank()) return List.of();

        // 收集改动前的有效行集合，下面扫描新文本时剔除掉原本就存在的老代码
        Set<String> priorLines = collectNormalizedLines(change == null ? null : change.before());
        String[] afterLines = afterText.split("\\R", -1);
        List<NumberedLine> result = new ArrayList<>();
        for (int i = 0; i < afterLines.length; i++) {
            String raw = afterLines[i];
            String norm = normalizeCodeLine(raw);
            if (norm.isEmpty() || (!priorLines.isEmpty() && priorLines.contains(norm))) continue;
            result.add(new NumberedLine(i + 1, norm, raw.strip()));
        }
        return result;
    }

    /** 把一段源码里的非空归一化逻辑行收集成集合，用于和改动后做差集 */
    private static Set<String> collectNormalizedLines(String text) {
        if (text == null || text.isEmpty()) return Set.of();
        Set<String> lines = new HashSet<>();
        for (String line : text.split("\\R", -1)) {
            String norm = normalizeCodeLine(line);
            if (!norm.isEmpty()) lines.add(norm);
        }
        return lines;
    }

    /** 在 qualityChanges 里查对应路径的前后文本（先直查，未命中再统一斜杠兼容 Windows 路径） */
    private static TextChange findTextChange(Map<String, TextChange> qualityChanges, String path) {
        if (qualityChanges == null || qualityChanges.isEmpty() || path == null) {
            return null;
        }
        TextChange direct = qualityChanges.get(path);
        if (direct != null) {
            return direct;
        }

        // 兜底把反斜杠统一成正斜杠后再比对一次
        String normalized = path.replace('\\', '/').strip();
        for (Map.Entry<String, TextChange> entry : qualityChanges.entrySet()) {
            if (entry.getKey() != null && normalized.equals(entry.getKey().replace('\\', '/').strip())) {
                return entry.getValue();
            }
        }
        return null;
    }

    /** 安全读取工作区内的普通文件文本：校验防路径穿越与 512KB 上限，读失败返回 null */
    private static String readWorkspaceFile(Path workspace, String relPath) {
        if (workspace == null || relPath == null || relPath.isBlank()) {
            return null;
        }

        // 规范化后确认目标仍在工作区目录下，防止越界读取
        Path root = workspace.toAbsolutePath().normalize();
        Path target = root.resolve(relPath).normalize();
        if (!target.startsWith(root) || !Files.isRegularFile(target)) {
            return null;
        }

        // 跳过超大文件，读取异常降级记 debug 日志返回 null
        try {
            if (Files.size(target) > MAX_SCAN_FILE_BYTES) {
                return null;
            }
            return Files.readString(target);
        } catch (IOException e) {
            log.debug("跨文件查重读取文件失败 {}: {}", relPath, e.getMessage());
            return null;
        }
    }

    /** 归一化单行代码：剔除空行、注释、import/package 和纯标点括号行，压平连续空白 */
    private static String normalizeCodeLine(String line) {
        if (line == null) {
            return "";
        }

        // 注释、导包与声明语句跨文件本来就容易雷同，直接滤掉避免假阳性
        String trimmed = line.strip();
        if (trimmed.isEmpty() || trimmed.startsWith("//") || trimmed.startsWith("/*") || trimmed.startsWith("*")
            || trimmed.startsWith("#") || trimmed.startsWith("import ") || trimmed.startsWith("package ")
            || trimmed.startsWith("from ")) {
            return "";
        }

        // 压平空白并过滤只剩大括号/括号/分号的纯结构行
        String collapsed = trimmed.replaceAll("\\s+", " ");
        if (collapsed.matches("[{}\\[\\]();,]+")) {
            return "";
        }
        return collapsed;
    }
}
