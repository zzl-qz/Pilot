package com.pilot.server.workspace;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;

import com.pilot.core.multi.UnifiedDiff;
import com.pilot.core.nativebridge.PilotNativeGit;
import com.pilot.core.util.Texts;
import com.pilot.kit.util.Checks;

import lombok.Getter;

/**
 * 工作区与单轮运行的 Git 差异巡检器：生成工作区总览 diff、运行级变更清单、单文件补丁与未跟踪合成补丁。
 */
final class ChangeServiceDiffInspector {

    private static final int MAX_UNTRACKED_LINES = 400; // 合成未跟踪补丁最多展示的正文行数

    private ChangeServiceDiffInspector() {
    }

    /** 扫描工作区相对 HEAD 的全部改动文件、增删行数与整体 unified diff。 */
    static ChangeService.ChangeReport inspect(Path workspace) {
        String root = workspace.toString();
        if (!ChangeServiceGitSupport.hasGitMetadata(workspace)) {
            return new ChangeService.ChangeReport(root, false, List.of(), "", false, null);
        }
        ChangeServiceGitSupport.StatusScan scan = ChangeServiceGitSupport.statuses(workspace);
        // 相对 HEAD 取补丁，已暂存的改动才不会在工作区审阅面板里消失
        boolean head = ChangeServiceGitSupport.hasHead(workspace);
        String diff;
        Map<String, int[]> stats;
        var nativeDiff = head && scan.getRenameSources().isEmpty()
            ? PilotNativeGit.workingDiff(workspace, null, "head", 3).filter(res -> res.gitRepo() && !res.truncated())
            : Optional.<PilotNativeGit.WorkingDiffResult>empty();
        if (nativeDiff.isPresent()) {
            diff = nativeDiff.get().diff();
            stats = new LinkedHashMap<>();
            for (PilotNativeGit.WorkingFileDiff file : nativeDiff.get().files()) {
                stats.put(file.path(), new int[] {file.added(), file.removed()});
            }
        } else {
            List<String> diffCommand =
                new ArrayList<>(List.of("git", "-c", "core.quotePath=false", "diff", "--no-color", "--no-ext-diff"));
            if (head) {
                diffCommand.add("HEAD");
            }
            diffCommand.add("--");
            diffCommand.add(".");
            diff = ChangeServiceGitSupport.stripNoise(ChangeServiceGitSupport.exec(workspace, diffCommand));
            // 行数用 numstat，不从可能被截断的补丁正文里数，否则大改动会显示成 +0 −0
            stats = numstat(workspace, head);
        }

        List<ChangeService.FileChange> files = new ArrayList<>();
        boolean truncated = false;
        for (Map.Entry<String, String> entry : scan.getCodes().entrySet()) {
            if (files.size() >= ChangeService.MAX_FILES) {
                truncated = true;
                break;
            }
            String path = entry.getKey();
            String code = entry.getValue();
            int[] stat = stats.get(path);
            // 新文件还没进 Git 时查不到行数，按整个文件新增来算。
            if (stat == null && countsAsWholeFile(code)) {
                stat = new int[] {countTextLines(workspace.resolve(path)), 0};
            }
            if (stat == null) {
                stat = new int[] {0, 0};
            }
            files.add(new ChangeService.FileChange(code, path, stat[0], stat[1]));
        }
        boolean diffTruncated = diff.length() > ChangeServiceGitSupport.MAX_DIFF_CHARS;
        String body = diffTruncated
            ? ChangeServiceGitSupport.completeDiffLines(diff, ChangeServiceGitSupport.MAX_DIFF_CHARS)
                + ChangeServiceGitSupport.DIFF_TRUNCATED
            : diff;
        return new ChangeService.ChangeReport(root, true, List.copyOf(files), body, truncated || diffTruncated, null);
    }

    /**
     * 旧运行没有保存逐行快照时，复查本轮写过的路径相对当前 HEAD 的改动。
     * 工作区不是 git 仓库时仍列出文件，但不计算行级统计与 diff。
     */
    static ChangeService.RunChangeReport inspectRun(String runId, Path workspace, List<String> paths) {
        Path root = workspace.toAbsolutePath().normalize();
        boolean gitRepository = ChangeServiceGitSupport.hasGitMetadata(root);
        List<String> wanted = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        // 一次任务可能反复改同一个文件，保留首次出现的顺序，每个路径只统计一次。
        for (String raw : paths == null ? List.<String>of() : paths) {
            String path = ChangeServiceGitSupport.safeRelative(raw);
            if (path != null && seen.add(path)) {
                wanted.add(path);
            }
        }
        if (wanted.isEmpty()) {
            return new ChangeService.RunChangeReport(runId, root.toString(), gitRepository, List.of(), 0, 0, false);
        }
        if (!gitRepository) {
            List<ChangeService.RunFileChange> files = new ArrayList<>();
            for (String path : wanted) {
                String status = Files.isRegularFile(root.resolve(path)) ? "M" : "D";
                files.add(new ChangeService.RunFileChange(path, status, 0, 0, ""));
            }
            return new ChangeService.RunChangeReport(runId, root.toString(), false, List.copyOf(files), 0, 0, false);
        }

        boolean head = ChangeServiceGitSupport.hasHead(root);
        ChangeServiceGitSupport.StatusScan scan = ChangeServiceGitSupport.statuses(root);
        Map<String, String> statuses = scan.getCodes();
        // 重命名要连同旧路径一起交给 git，否则 pathspec 会把旧路径排除导致重命名检测失效
        Set<String> diffPaths = new LinkedHashSet<>(wanted);
        diffPaths.addAll(scan.getRenameSources());
        Map<String, String> chunks = diffChunks(root, List.copyOf(diffPaths), head);

        List<ChangeService.RunFileChange> files = new ArrayList<>();
        int addedTotal = 0;
        int removedTotal = 0;
        ChangeService.RunDiffBudget budget = new ChangeService.RunDiffBudget();
        boolean truncated = false;
        for (String path : wanted) {
            if (files.size() >= ChangeService.MAX_FILES) {
                truncated = true;
                break;
            }
            String status = statuses.get(path);
            String chunk = chunks.get(path);
            if (chunk == null && status == null) {
                // 写过但内容又回到 HEAD 一致，或文件已被删除，不算本轮可见改动
                continue;
            }
            ResolvedPatch resolved =
                resolveFilePatch(root, path, chunk, "??".equals(status) || (!head && "A".equals(status)));
            truncated = truncated || resolved.isTruncated();
            // 先累加行数，再按整轮的显示上限截短补丁，避免把没显示的改动漏算。
            addedTotal += resolved.getAdded();
            removedTotal += resolved.getRemoved();
            files.add(new ChangeService.RunFileChange(path, status == null ? "M" : status, resolved.getAdded(),
                resolved.getRemoved(), budget.limit(resolved.getDiff())));
        }
        return new ChangeService.RunChangeReport(runId, root.toString(), true, List.copyOf(files), addedTotal,
            removedTotal, truncated || budget.truncated());
    }

    /** 按需获取单个文件的文本补丁（越界路径直接拒绝）。 */
    static ChangeService.FilePatch fileDiff(Path workspace, String path) {
        Path root = workspace.toAbsolutePath().normalize();
        String relative = ChangeServiceGitSupport.safeRelative(path);
        Checks.isNotNull(relative, "路径不在工作区内：" + path);
        if (!ChangeServiceGitSupport.hasGitMetadata(root)) {
            return new ChangeService.FilePatch(relative, "M", 0, 0, "", false);
        }
        boolean head = ChangeServiceGitSupport.hasHead(root);
        ChangeServiceGitSupport.StatusScan scan = ChangeServiceGitSupport.statuses(root);
        String status = scan.getCodes().get(relative);
        ChangeService.FilePatch nativePatch = nativeSingleFileDiff(root, relative, head, status);
        if (nativePatch != null) return nativePatch;
        // 重命名的补丁头写的是旧路径 -> 新路径，只带新路径会被 git 过滤掉
        Set<String> wanted = new LinkedHashSet<>();
        wanted.add(relative);
        if (status != null && status.indexOf('R') >= 0) {
            wanted.addAll(scan.getRenameSources());
        }
        String chunk = diffChunks(root, List.copyOf(wanted), head).get(relative);
        // Git 可能没有给出新文件的补丁，这时要从磁盘内容补出新增的行。
        ResolvedPatch resolved = resolveFilePatch(root, relative, chunk,
            "??".equals(status) || "A".equals(status) || (!head && status == null));
        boolean truncated =
            resolved.isTruncated() || resolved.getDiff().length() > ChangeServiceGitSupport.MAX_FILE_DIFF_CHARS;
        String body =
            ChangeServiceGitSupport.completeDiffLines(resolved.getDiff(), ChangeServiceGitSupport.MAX_FILE_DIFF_CHARS);
        return new ChangeService.FilePatch(relative, status == null ? "M" : status, resolved.getAdded(),
            resolved.getRemoved(), body, truncated);
    }

    /** 单文件优先用原生库查，返回空值时交给调用方换一种方式取。 */
    private static ChangeService.FilePatch nativeSingleFileDiff(Path root, String relative, boolean head,
        String status) {
        // 重命名要对照两个路径，新文件还没有可供比较的旧内容。
        if (!head || status == null || status.indexOf('R') >= 0 || "??".equals(status)) return null;
        PilotNativeGit.WorkingDiffResult res = PilotNativeGit.workingDiff(root, List.of(relative), "head", 3)
            .filter(PilotNativeGit.WorkingDiffResult::gitRepo).orElse(null);
        if (res == null) return null;
        for (PilotNativeGit.WorkingFileDiff file : res.files()) {
            if (!relative.equals(file.path())) continue;
            // 二进制文件只列统计数据，不把原始内容塞进文本预览。
            String rawDiff = file.binary() ? "" : file.diff();
            boolean truncated = res.truncated() || rawDiff.length() > ChangeServiceGitSupport.MAX_FILE_DIFF_CHARS;
            String body =
                ChangeServiceGitSupport.completeDiffLines(rawDiff, ChangeServiceGitSupport.MAX_FILE_DIFF_CHARS);
            return new ChangeService.FilePatch(relative, status, file.added(), file.removed(), body, truncated);
        }
        return null;
    }

    /** 优先用 Git 给出的补丁，还未跟踪的新文件才需要自己拼。 */
    private static ResolvedPatch resolveFilePatch(Path root, String path, String chunk, boolean allowSynthetic) {
        if (chunk != null) {
            // 二进制补丁只有一行「Binary files … differ」，没有可读内容
            String text = isBinaryPatch(chunk) ? "" : chunk;
            int[] stat = UnifiedDiff.countChanges(text);
            return new ResolvedPatch(text, stat[0], stat[1], false);
        }
        if (allowSynthetic) {
            // 未跟踪/新增文件不在 git diff 里，按当前内容合成一份全新增补丁
            SyntheticDiff synthetic = untrackedDiff(root.resolve(path), path);
            return new ResolvedPatch(synthetic.getText(), synthetic.getAdded(), 0, synthetic.isTruncated());
        }
        return new ResolvedPatch("", 0, 0, false);
    }

    /** 一次 git diff 取全部文件的补丁，再按文件头切开；路径用字面量 pathspec，避免被当成通配符。 */
    private static Map<String, String> diffChunks(Path root, List<String> paths, boolean head) {
        List<String> command = new ArrayList<>(
            List.of("git", "-c", "core.quotePath=false", "diff", "--no-color", "--no-ext-diff", "--unified=3"));
        // 有提交历史就和最近一次提交比，暂存与未暂存的改动都能看到。
        if (head) {
            command.add("HEAD");
        }
        String output = ChangeServiceGitSupport.exec(root, ChangeServiceGitSupport.withPathspec(command, paths));
        Map<String, String> chunks = new LinkedHashMap<>();
        String current = null;
        StringBuilder buffer = new StringBuilder();
        for (String line : output.split("\n", -1)) {
            if (line.startsWith("diff --git ")) {
                // 读到下一个文件头才知道上一份补丁结束，最后一份在循环外另存。
                flushChunk(chunks, current, buffer);
                current = matchPath(line, paths);
            }
            if (current == null) continue;
            buffer.append(line).append('\n');
        }
        flushChunk(chunks, current, buffer);
        return chunks;
    }

    private static void flushChunk(Map<String, String> chunks, String current, StringBuilder buffer) {
        if (current != null) chunks.put(current, buffer.toString());
        buffer.setLength(0);
    }

    /** 从补丁头找对应文件，先完整匹配，再考虑重命名。 */
    private static String matchPath(String header, List<String> paths) {
        for (String path : paths) {
            if (header.equals("diff --git a/" + path + " b/" + path)) {
                return path;
            }
        }
        // 旧名和新名不同时，按目标路径归到新文件下面。
        int marker = header.lastIndexOf(" b/");
        if (marker < 0) {
            return null;
        }
        String target = header.substring(marker + 3);
        for (String path : paths) {
            if (path.equals(target)) {
                return path;
            }
        }
        return null;
    }

    /** 按相同的文件范围查行数，避免预览截短后少算改动。 */
    private static Map<String, int[]> numstat(Path root, boolean head) {
        List<String> command = new ArrayList<>(
            List.of("git", "-c", "core.quotePath=false", "diff", "--numstat", "--no-color", "--no-ext-diff"));
        command.add(head ? "HEAD" : "--cached");
        command.add("--");
        command.add(".");
        return parseNumstat(ChangeServiceGitSupport.exec(root, command));
    }

    /** 每行依次是新增行数、删除行数和路径，以最后使用的路径为准。 */
    private static Map<String, int[]> parseNumstat(String output) {
        Map<String, int[]> result = new LinkedHashMap<>();
        if (output == null || output.isBlank()) {
            return result;
        }
        for (String line : output.lines().toList()) {
            String[] parts = line.split("\t", 3);
            if (parts.length < 3 || parts[2].isBlank()) {
                continue;
            }
            result.put(renameDestination(parts[2].strip()), new int[] {parseStat(parts[0]), parseStat(parts[1])});
        }
        return result;
    }

    /** 二进制文件用横杠表示没有行数，不能直接转数字。 */
    private static int parseStat(String raw) {
        if (raw == null || raw.isBlank() || "-".equals(raw)) {
            return 0;
        }
        try {
            return Math.max(0, Integer.parseInt(raw.trim()));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /** Git 可能只写出重命名时变化的那一段，公共目录和后缀要保留。 */
    private static String renameDestination(String path) {
        int arrow = path.indexOf(" => ");
        if (arrow < 0) {
            return path;
        }
        int open = path.indexOf('{');
        int close = path.lastIndexOf('}');
        if (open < 0 || close <= arrow) return path.substring(arrow + 4);
        String inner = path.substring(open + 1, close);
        int innerArrow = inner.indexOf(" => ");
        String dest = innerArrow < 0 ? inner : inner.substring(innerArrow + 4);
        return path.substring(0, open) + dest + path.substring(close + 1);
    }

    private static boolean countsAsWholeFile(String code) {
        return code.indexOf('?') >= 0 || code.indexOf('A') >= 0;
    }

    /** 只为可预览的小文本统计行数，别为了一个数字读完整个大文件。 */
    private static int countTextLines(Path absolute) {
        try {
            if (!Files.isRegularFile(absolute) || Files.size(absolute) > ChangeService.MAX_TEXT_PREVIEW_BYTES
                || isBinary(absolute)) {
                return 0;
            }
            try (Stream<String> stream = Files.lines(absolute, StandardCharsets.UTF_8)) {
                return (int)Math.min(Integer.MAX_VALUE, stream.count());
            }
        } catch (IOException | UncheckedIOException e) {
            return 0;
        }
    }

    private static boolean isBinaryPatch(String chunk) {
        return chunk.startsWith("Binary files ") || chunk.contains("\nBinary files ");
    }

    /** 先取一小段判断，读不到时也不冒险按文本展示。 */
    private static boolean isBinary(Path path) {
        try (InputStream input = Files.newInputStream(path)) {
            return Texts.isBinary(input.readNBytes(Texts.BINARY_SAMPLE_BYTES));
        } catch (IOException e) {
            return true;
        }
    }

    /** 新增文件不在 git diff 里，按当前内容合成一份全新增补丁。 */
    private static SyntheticDiff untrackedDiff(Path absolute, String path) {
        if (!Files.isRegularFile(absolute, LinkOption.NOFOLLOW_LINKS)) {
            return new SyntheticDiff("", 0, false);
        }
        String text;
        try {
            // 文件太大就先判断是不是文本，只给可读文本提示已截断。
            if (Files.size(absolute) > ChangeService.MAX_TEXT_PREVIEW_BYTES) {
                return isBinary(absolute) ? new SyntheticDiff("", 0, false)
                    : new SyntheticDiff(ChangeServiceGitSupport.FILE_DIFF_TRUNCATED, 0, true);
            }
            byte[] bytes = Files.readAllBytes(absolute);
            if (Texts.isBinary(bytes)) {
                return new SyntheticDiff("", 0, false);
            }
            text = new String(bytes, StandardCharsets.UTF_8);
        } catch (IOException e) {
            return new SyntheticDiff("", 0, false);
        }
        // 新文件没有旧内容，按从空文件开始逐行新增的格式展示。
        List<String> lines = text.lines().toList();
        List<String> shown = lines.subList(0, Math.min(lines.size(), MAX_UNTRACKED_LINES));
        StringBuilder out = new StringBuilder();
        out.append("diff --git a/").append(path).append(" b/").append(path).append('\n');
        out.append("new file mode 100644\n");
        out.append("--- /dev/null\n");
        out.append("+++ b/").append(path).append('\n');
        out.append("@@ -0,0 +1,").append(lines.size()).append(" @@\n");
        for (String line : shown) {
            out.append('+').append(line).append('\n');
        }
        // 展示时可以省略后面的行，行数统计仍按整个文件算。
        boolean truncated = lines.size() > shown.size();
        if (truncated) {
            out.append("… 已省略 ").append(lines.size() - shown.size()).append(" 行 …\n");
        }
        return new SyntheticDiff(out.toString(), lines.size(), truncated);
    }

    @Getter
    private static class ResolvedPatch {
        private final String diff; // 最终补丁正文
        private final int added; // 新增行数
        private final int removed; // 删除行数
        private final boolean truncated; // 是否触发截断

        ResolvedPatch(String diff, int added, int removed, boolean truncated) {
            this.diff = diff;
            this.added = added;
            this.removed = removed;
            this.truncated = truncated;
        }
    }

    @Getter
    private static class SyntheticDiff {
        private final String text; // 合成补丁文本
        private final int added; // 文件真实总行数
        private final boolean truncated; // 正文是否被行数上限截断

        SyntheticDiff(String text, int added, boolean truncated) {
            this.text = text;
            this.added = added;
            this.truncated = truncated;
        }
    }
}
