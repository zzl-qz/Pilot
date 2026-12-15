package com.pilot.core.tool.file;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

import com.pilot.core.message.ToolNames;
import com.pilot.core.permission.SensitiveFileGuard;
import com.pilot.core.tool.BoundTool;
import com.pilot.core.workspace.PathValidator;
import com.pilot.kit.schema.Param;
import com.pilot.kit.tool.ToolMeta;

/** 列出工作区内的一个目录，标记子目录与文件大小。 */
@ToolMeta(name = ToolNames.LIST_DIR, parallelSafe = true)
public final class ListDirTool extends BoundTool.ParallelReadOnly<ListDirTool.Args> {
    private static final int MAX_ENTRIES = 300;

    public record Args(@Param(required = false, desc = "工作区内的相对目录路径，省略表示根目录") String path) {
    }

    private final PathValidator paths;

    public ListDirTool(PathValidator paths) {
        super(Args.class);
        this.paths = paths;
    }

    @Override
    public String execute(Args args) {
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
        SensitiveFileGuard.WorkspaceGuard sensitiveGuard = SensitiveFileGuard.forWorkspace(paths.root());
        if (!dir.equals(paths.root())) {
            SensitiveFileGuard.Decision dirDecision = sensitiveGuard.checkDirectory(target, dir);
            if (dirDecision.blocked()) {
                return dirDecision.reason() == SensitiveFileGuard.BlockReason.WORKSPACE_IGNORE
                    ? "ERROR: 拒绝列出被忽略规则排除的目录: " + paths.display(dir) + "（命中 " + dirDecision.source() + "）"
                    : "ERROR: 拒绝列出敏感目录: " + paths.display(dir) + "（受 SensitiveFileGuard 保护）";
            }
        }
        try (Stream<Path> stream = Files.list(dir)) {
            List<Path> entries = stream
                // 白名单之外与敏感/被排除的文件在工具眼里直接隐藏，而不是「列出来但读不了」
                .filter(entry -> Files.isDirectory(entry)
                    ? paths.allowsDirectory(entry) && !sensitiveGuard.isDirectoryBlocked(entry)
                    : paths.allows(entry) && !sensitiveGuard.isFileBlocked(entry))
                .sorted(Comparator.comparing(path -> path.getFileName().toString())).toList();
            int limit = Math.min(entries.size(), MAX_ENTRIES);
            StringBuilder out = new StringBuilder().append("目录: ").append(paths.display(dir)).append("（")
                .append(entries.size()).append(" 项）");
            for (int i = 0; i < limit; i++) {
                Path entry = entries.get(i);
                out.append('\n');
                if (Files.isDirectory(entry)) {
                    out.append(entry.getFileName()).append('/');
                } else {
                    out.append(entry.getFileName()).append("  (").append(sizeOf(entry)).append(" B)");
                }
            }
            if (entries.size() > limit) {
                out.append("\n… 已截断（仅显示前 ").append(limit).append(" 项）");
            }
            return out.toString();
        } catch (IOException e) {
            return "ERROR: 读取目录失败: " + e.getMessage();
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
