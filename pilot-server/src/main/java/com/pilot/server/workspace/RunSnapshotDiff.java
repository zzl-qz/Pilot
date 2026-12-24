package com.pilot.server.workspace;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;

import com.pilot.core.multi.UnifiedDiff;
import com.pilot.kit.util.Checks;
import com.pilot.server.workspace.ChangeService.RunChangeReport;
import com.pilot.server.workspace.ChangeService.RunDiffBudget;
import com.pilot.server.workspace.ChangeService.RunFileChange;
import com.pilot.server.workspace.RunSnapshotService.SnapshotEntry;
import com.pilot.server.workspace.RunSnapshotService.SnapshotMeta;

import lombok.extern.slf4j.Slf4j;

/**
 * 用写前备份和完成态文件生成可持久保存的审阅差异。
 */
@Slf4j
final class RunSnapshotDiff {

    private static final String CHANGED_EXTERNALLY = "文件在本轮结束前被外部修改，无法确认逐行差异。";
    private static final String MISSING_BACKUP = "缺少可用的改前快照，无法显示逐行差异。";
    private static final String NON_TEXT = "文件是二进制或非 UTF-8 文本，无法显示逐行差异。";
    private static final String COMPLETED_MISMATCH = "本轮结束时的文件副本与记录不一致，无法确认逐行差异。";

    private RunSnapshotDiff() {
    }

    /**
     * 按写前备份与轮末完成态副本生成审阅差异，避免事后磁盘改动把本轮统计归零。
     */
    static RunChangeReport capture(SnapshotMeta meta, Path backups, Path completed, Set<String> unavailable) {
        Path workspace = Path.of(meta.workspace());
        List<RunFileChange> files = new ArrayList<>();
        RunDiffBudget budget = new RunDiffBudget();
        int added = 0;
        int removed = 0;
        boolean omitted = false;
        for (SnapshotEntry entry : meta.files()) {
            // 没读到结束状态时不能断言文件没变，要留一条说明给用户。
            boolean missing = unavailable.contains(entry.path());
            if (!missing && unchanged(entry)) {
                continue;
            }
            if (files.size() >= ChangeService.MAX_FILES) {
                omitted = true;
                break;
            }
            RunFileChange change = captureFile(workspace, backups, completed, entry, missing);
            // 先按完整差异统计增删行数，再限制页面实际展示的长度。
            added += change.added();
            removed += change.removed();
            files.add(new RunFileChange(change.path(), change.status(), change.added(), change.removed(),
                budget.limit(change.diff()), change.note(), change.countsKnown()));
        }
        return new RunChangeReport(meta.runId(), meta.workspace(), ChangeService.hasGitMetadata(workspace),
            List.copyOf(files), added, removed, omitted || budget.truncated(), null, true);
    }

    /** 原本没有、结束时也不存在的临时文件不算本轮留下的改动。 */
    private static boolean unchanged(SnapshotEntry entry) {
        if (!entry.existed()) {
            return entry.completedHash() == null;
        }
        return entry.originalHash() != null && entry.originalHash().equals(entry.completedHash());
    }

    /** 用任务前后的两份内容生成文件差异，无法预览时也保留文件状态。 */
    private static RunFileChange captureFile(Path workspace, Path backups, Path completed, SnapshotEntry entry,
        boolean missing) {
        String path = entry.path();
        boolean present = entry.completedHash() != null;
        // 读不到完成时的内容和确认文件已删除是两回事。
        String status = !entry.existed() ? "A" : present || missing ? "M" : "D";
        if (missing) {
            return unavailable(path, status, "无法读取本轮完成时的文件内容。");
        }
        if (path.indexOf('\n') >= 0 || path.indexOf('\r') >= 0) {
            return unavailable(path, status, "文件名含换行，无法显示逐行差异。");
        }

        try {
            Path entryRoot = RunSnapshotStore.entryRoot(workspace, entry);
            Path backupPath = RunSnapshotStore.storagePath(backups, entry);
            String before =
                entry.existed() ? readText(backups, backupPath, entry.originalHash(), MISSING_BACKUP) : null;
            String after = present ? completedText(entryRoot, completed, entry) : null;
            // 空文件没有可展示的文本行，但新增和删除仍是有效改动。
            if (before == null && "".equals(after)) {
                return empty(path, status, "已新建空文件。");
            }
            if (after == null && "".equals(before)) {
                return empty(path, status, "已删除空文件。");
            }
            String diff = present ? UnifiedDiff.create(path, before, after) : UnifiedDiff.deleteFile(path, before);
            if (diff.isEmpty()) {
                // 只换了换行符时，字节确实不同，却没有哪一行文字改变。
                return empty(path, status, "文件内容有字节变化，标准化换行后的文本行相同。");
            }
            int[] stats = UnifiedDiff.countChanges(diff);
            return new RunFileChange(path, status, stats[0], stats[1], diff);
        } catch (PreviewUnavailable e) {
            return unavailable(path, status, e.getMessage());
        } catch (IOException e) {
            log.debug("读取本轮文件差异失败 {}", path, e);
            return unavailable(path, status, "无法读取本轮文件快照。");
        }
    }

    /** 优先读轮末副本；超过备份上限未复制的大文件退回当前磁盘按哈希校验。 */
    private static String completedText(Path entryRoot, Path completed, SnapshotEntry entry) throws IOException {
        Path kept = RunSnapshotStore.storagePath(completed, entry);
        if (!Files.isRegularFile(kept, LinkOption.NOFOLLOW_LINKS)) {
            return readText(entryRoot, RunSnapshotStore.entryTarget(entryRoot, entry), entry.completedHash(),
                CHANGED_EXTERNALLY);
        }
        try {
            return readText(completed, kept, entry.completedHash(), COMPLETED_MISMATCH);
        } catch (PreviewUnavailable e) {
            // 副本损坏时退回磁盘，避免一份坏副本丢掉整条差异
            log.debug("完成态副本不可用，改用当前磁盘 {}", entry.path(), e);
            return readText(entryRoot, RunSnapshotStore.entryTarget(entryRoot, entry), entry.completedHash(),
                CHANGED_EXTERNALLY);
        }
    }

    /** 行数算不出来时标记为未知，界面不能显示成 +0 -0。 */
    private static RunFileChange unavailable(String path, String status, String note) {
        return new RunFileChange(path, status, 0, 0, "", note, false);
    }

    /** 空文件或仅行尾变化时，0 是真实变更行数。 */
    private static RunFileChange empty(String path, String status, String note) {
        return new RunFileChange(path, status, 0, 0, "", note);
    }

    /** 预览必须是当时那一版文本，不能用后来改过的同名文件代替。 */
    private static String readText(Path root, Path path, String expectedHash, String changedMessage)
        throws IOException {
        Checks.isTrue(RunSnapshotStore.safePath(root, path) && Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS),
            () -> new PreviewUnavailable(changedMessage));
        byte[] content;
        try (InputStream input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
            // 多读一个字节辨别超限，不把整个大文件读入内存。
            content = input.readNBytes(ChangeService.MAX_TEXT_PREVIEW_BYTES + 1);
        }
        Checks.isTrue(content.length <= ChangeService.MAX_TEXT_PREVIEW_BYTES,
            () -> new PreviewUnavailable("文件超过 " + ChangeService.MAX_TEXT_PREVIEW_BYTES / 1024 + " KiB 的文本预览上限。"));
        // 先对照记录的指纹，再尝试解码；乱码和二进制内容不强行展示。
        Checks.isTrue(Objects.equals(RunSnapshotStore.hash(content), expectedHash),
            () -> new PreviewUnavailable(changedMessage));
        try {
            String text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(content)).toString();
            Checks.isTrue(text.indexOf('\0') < 0, () -> new PreviewUnavailable(NON_TEXT));
            return text;
        } catch (CharacterCodingException e) {
            throw new PreviewUnavailable(NON_TEXT, e);
        }
    }

    private static class PreviewUnavailable extends IOException {

        PreviewUnavailable(String message) {
            super(message);
        }

        PreviewUnavailable(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
