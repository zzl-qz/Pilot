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
    private static final long MAX_SCAN_FILE_BYTES = 512L * 1024L;
    private static final List<String> PROJECT_TEST_MANIFESTS = List.of("pom.xml", "build.gradle", "build.gradle.kts",
        "package.json", "Cargo.toml", "go.mod", "pyproject.toml", "pytest.ini");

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

    static List<String> substantiveCodeFiles(Set<String> changedFiles) {
        return changedFiles.stream().filter(path -> path != null && !path.isBlank() && scratchToken(path) == null
            && VerificationCheck.touchesVerifiableCode(List.of(path))).toList();
    }

    static List<String> remainingScratchFiles(String goal, Set<String> changedFiles, Path workspace) {
        String lowerGoal = goal == null ? "" : goal.toLowerCase(Locale.ROOT);
        Path root = workspace == null ? null : workspace.toAbsolutePath().normalize();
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
        Map<String, List<DuplicateHit>> buckets = new LinkedHashMap<>();
        for (String path : codeFiles) {
            indexFileDuplicateWindows(workspace, path, qualityChanges, buckets);
        }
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

    private static List<NumberedLine> extractAddedSubstantiveLines(Path workspace, String path,
        Map<String, TextChange> qualityChanges) {
        TextChange change = findTextChange(qualityChanges, path);
        String afterText = change != null ? change.after() : readWorkspaceFile(workspace, path);
        if (afterText == null || afterText.isBlank()) return List.of();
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

    private static Set<String> collectNormalizedLines(String text) {
        if (text == null || text.isEmpty()) return Set.of();
        Set<String> lines = new HashSet<>();
        for (String line : text.split("\\R", -1)) {
            String norm = normalizeCodeLine(line);
            if (!norm.isEmpty()) lines.add(norm);
        }
        return lines;
    }

    private static TextChange findTextChange(Map<String, TextChange> qualityChanges, String path) {
        if (qualityChanges == null || qualityChanges.isEmpty() || path == null) {
            return null;
        }
        TextChange direct = qualityChanges.get(path);
        if (direct != null) {
            return direct;
        }
        String normalized = path.replace('\\', '/').strip();
        for (Map.Entry<String, TextChange> entry : qualityChanges.entrySet()) {
            if (entry.getKey() != null && normalized.equals(entry.getKey().replace('\\', '/').strip())) {
                return entry.getValue();
            }
        }
        return null;
    }

    private static String readWorkspaceFile(Path workspace, String relPath) {
        if (workspace == null || relPath == null || relPath.isBlank()) {
            return null;
        }
        Path root = workspace.toAbsolutePath().normalize();
        Path target = root.resolve(relPath).normalize();
        if (!target.startsWith(root) || !Files.isRegularFile(target)) {
            return null;
        }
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

    private static String normalizeCodeLine(String line) {
        if (line == null) {
            return "";
        }
        String trimmed = line.strip();
        if (trimmed.isEmpty() || trimmed.startsWith("//") || trimmed.startsWith("/*") || trimmed.startsWith("*")
            || trimmed.startsWith("#") || trimmed.startsWith("import ") || trimmed.startsWith("package ")
            || trimmed.startsWith("from ")) {
            return "";
        }
        String collapsed = trimmed.replaceAll("\\s+", " ");
        if (collapsed.matches("[{}\\[\\]();,]+")) {
            return "";
        }
        return collapsed;
    }
}
