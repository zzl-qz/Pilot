package com.pilot.core.tool.file;

import com.pilot.core.permission.SensitiveFileGuard;
import com.pilot.core.tool.BoundTool;
import com.pilot.core.tool.SnapshotSink;
import com.pilot.core.tool.WritesFiles;
import com.pilot.core.tool.runtime.ReadGuard;
import com.pilot.core.workspace.PathValidator;
import com.pilot.kit.util.Checks;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * 工作区文件写入类类型化工具公共基类：统一持有路径校验、快照接收器与先读后改守卫
 */
abstract class FileWriteTool<T> extends BoundTool<T> implements WritesFiles {

    private static final List<String> PATH_ARG_KEYS = List.of("path", "from", "to", "source", "target");

    protected final PathValidator paths; // 工作区路径校验器
    protected final SnapshotSink snapshots; // 写前写后快照接收器
    protected final ReadGuard reads; // 先读后改与新鲜度守卫

    FileWriteTool(Class<T> argsType, PathValidator paths, SnapshotSink snapshots, ReadGuard reads) {
        super(argsType);
        this.paths = Checks.isNotNull(paths, "paths 不能为空");
        this.snapshots = Checks.isNotNull(snapshots, "snapshots 不能为空");
        this.reads = reads == null ? ReadGuard.allowAll() : reads;
    }

    @Override
    public String execute(T args) {
        return executeResult(args).text();
    }

    /**
     * 检查原始路径及经工作区规范化后的目标路径是否命中敏感凭据守卫或工作区忽略规则
     */
    static boolean isSensitiveTarget(PathValidator validator, String rawPath) {
        if (rawPath == null || rawPath.isBlank()) {
            return false;
        }

        // 先用路径名模式快速判定（如 .env、id_rsa），命中直接拦截
        if (SensitiveFileGuard.isSensitivePath(rawPath)) {
            return true;
        }
        if (validator == null) {
            return false;
        }

        // 再结合工作区忽略规则与规范化后的真实路径复核；解析越界时退回原始路径判定
        SensitiveFileGuard.WorkspaceGuard guard = SensitiveFileGuard.forWorkspace(validator.root());
        try {
            Path resolved = validator.resolve(rawPath);
            return guard.checkFile(rawPath, resolved).blocked();
        } catch (RuntimeException ignored) {
            return guard.isBlocked(rawPath);
        }
    }

    /**
     * 涉及敏感凭据或私钥文件时，即便在 AUTO 模式下也要求用户明确审批确认
     */
    @Override
    public boolean confirm(Map<String, Object> args) {
        // 先检查子类声明的写入路径列表
        if (writtenPaths(args).stream().anyMatch(path -> isSensitiveTarget(paths, path))) {
            return true;
        }
        if (args == null) {
            return false;
        }

        // 再兜底扫描常见路径字段名，防止有子类漏报或用了别的参数名
        for (String key : PATH_ARG_KEYS) {
            Object raw = args.get(key);
            if (raw instanceof String value && isSensitiveTarget(paths, value)) {
                return true;
            }
        }
        return false;
    }
}
