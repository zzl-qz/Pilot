package com.pilot.core.tool.file;

import java.nio.file.Path;
import java.util.List;

/**
 * 写盘后的轻量内联诊断钩子：在严格短超时预算内返回本次新引入或本文件阻塞级错误摘要（Fail-Open）
 */
@FunctionalInterface
public interface PostEditDiagnostics {

    PostEditDiagnostics NONE = files -> "";

    /**
     * 写盘前捕获零开销内存基线（如已热启动 LSP 的诊断快照），不得在此阶段启动耗时外部进程
     */
    default Object captureBaseline(List<Path> files) {
        return null;
    }

    /**
     * 写盘成功后拉取快速内联诊断；无新错误、非代码文件或跳过时返回空串
     */
    String diagnoseAfterWrite(List<Path> writtenFiles);

    /**
     * 结合写前基线执行写后内联诊断；默认委托 {@link #diagnoseAfterWrite(List)}
     */
    default String diagnoseAfterWrite(List<Path> writtenFiles, Object baseline) {
        return diagnoseAfterWrite(writtenFiles);
    }

    static PostEditDiagnostics none() {
        return NONE;
    }

    /**
     * 容错捕获写前基线：未装配诊断器或回调异常时零开销静默返回 null
     */
    static Object captureBaselineSafe(PostEditDiagnostics diagnostics, List<Path> files) {
        if (diagnostics == null || diagnostics == NONE || files == null || files.isEmpty()) {
            return null;
        }
        try {
            return diagnostics.captureBaseline(files);
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    /**
     * 容错追加写后诊断：任何异常或空输出均不污染原始成功文案
     */
    static String appendDiagnosticsSafe(String baseResult, PostEditDiagnostics diagnostics, List<Path> files,
                                        Object baseline) {
        if (diagnostics == null || diagnostics == NONE || files == null || files.isEmpty()) {
            return baseResult;
        }
        try {
            String note = diagnostics.diagnoseAfterWrite(files, baseline);
            if (note == null || note.isBlank()) {
                return baseResult;
            }
            return baseResult + "\n" + note.strip();
        } catch (RuntimeException ignored) {
            return baseResult;
        }
    }
}
