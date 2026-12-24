package com.pilot.core.tool.file;

import com.pilot.core.message.ToolNames;
import com.pilot.core.permission.SensitiveFileGuard;
import com.pilot.core.tool.BoundTool;
import com.pilot.core.workspace.PathValidator;
import com.pilot.kit.schema.Param;
import com.pilot.kit.tool.ToolMeta;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

/**
 * 列出工作区内指定目录的一级子项，标记子目录与文件大小并自动过滤敏感及忽略条目
 */
@ToolMeta(name = ToolNames.LIST_DIR, parallelSafe = true)
public class ListDirTool extends BoundTool.ParallelReadOnly<ListDirTool.Args> {

    private static final int MAX_ENTRIES = 300; // 单次最多列出的目录项数

    public record Args(
            @Param(required = false, desc = "工作区内的相对目录路径，省略表示根目录") String path) {
    }

    private final PathValidator paths; // 工作区路径校验器

    public ListDirTool(PathValidator paths) {
        super(Args.class);
        this.paths = paths;
    }

    /** 列出指定目录的一级子项，自动过滤无权访问、敏感和被忽略的条目并按名称排序。 */
    @Override
    public String execute(Args args) {
        // 解析路径并确认目标确实是存在的目录
        String target = args.path() == null ? "." : args.path();
        Path dir;
        try {
            dir = paths.resolve(target);
        } catch (RuntimeException e) {
            return "ERROR: " + e.getMessage();
        }
        if (!Files.isDirectory(dir)) {
            return "ERROR: 不是目录: " + target;
        }

        // 先拦住敏感目录和被工作区忽略规则排除的目录
        SensitiveFileGuard.WorkspaceGuard sensitiveGuard = SensitiveFileGuard.forWorkspace(paths.root());
        String blockedError = checkDirectoryBlocked(target, dir, sensitiveGuard);
        if (blockedError != null) return blockedError;

        try (Stream<Path> stream = Files.list(dir)) {
            // 隐藏白名单之外、敏感凭据及工作区忽略的条目
            List<Path> entries = stream
                    .filter(entry -> Files.isDirectory(entry)
                            ? paths.allowsDirectory(entry) && !sensitiveGuard.isDirectoryBlocked(entry)
                            : paths.allows(entry) && !sensitiveGuard.isFileBlocked(entry))
                    .sorted(Comparator.comparing(path -> path.getFileName().toString()))
                    .toList();

            // 最多展示前 MAX_ENTRIES 项，超出时给出截断提示
            int limit = Math.min(entries.size(), MAX_ENTRIES);
            StringBuilder out = new StringBuilder()
                    .append("目录: ").append(paths.display(dir)).append("（").append(entries.size()).append(" 项）");
            for (int i = 0; i < limit; i++) {
                appendEntryLine(out, entries.get(i));
            }
            if (entries.size() > limit) {
                out.append("\n… 已截断（仅显示前 ").append(limit).append(" 项）");
            }
            return out.toString();
        } catch (IOException e) {
            return "ERROR: 读取目录失败: " + e.getMessage();
        }
    }

    /** 检查非根目录是否命中敏感目录或忽略规则，命中时返回对应中文拒绝提示。 */
    private String checkDirectoryBlocked(String target, Path dir, SensitiveFileGuard.WorkspaceGuard sensitiveGuard) {
        if (dir.equals(paths.root())) return null;
        SensitiveFileGuard.Decision dirDecision = sensitiveGuard.checkDirectory(target, dir);
        if (!dirDecision.blocked()) return null;
        return dirDecision.reason() == SensitiveFileGuard.BlockReason.WORKSPACE_IGNORE
                ? "ERROR: 拒绝列出被忽略规则排除的目录: " + paths.display(dir) + "（命中 " + dirDecision.source() + "）"
                : "ERROR: 拒绝列出敏感目录: " + paths.display(dir) + "（受 SensitiveFileGuard 保护）";
    }

    private static void appendEntryLine(StringBuilder out, Path entry) {
        out.append('\n');
        if (Files.isDirectory(entry)) {
            out.append(entry.getFileName()).append('/');
        } else {
            out.append(entry.getFileName()).append("  (").append(sizeOf(entry)).append(" B)");
        }
    }

    private static long sizeOf(Path entry) {
        try {
            return Files.size(entry);
        } catch (IOException e) {
            return -1;
        }
    }
}
