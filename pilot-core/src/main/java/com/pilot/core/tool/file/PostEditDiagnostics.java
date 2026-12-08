package com.pilot.core.tool.file;

import java.nio.file.Path;
import java.util.List;

/**
 * 写盘后的轻量内联诊断钩子：在严格短超时预算内返回本次新引入或本文件阻塞级错误摘要。
 *
 * <p>默认 {@link #none()} 为零开销空实现，保证未装配场景与既有单测行为完全不变。
 * 实现类必须保证 Fail-Open（任何异常、中断或超时均静默返回空串，绝不影响已落盘的文件操作）。
 */
@FunctionalInterface
public interface PostEditDiagnostics {
    PostEditDiagnostics NONE = files -> "";

    /**
     * 写盘前捕获零开销内存基线（例如已热启动 LSP 的当前诊断快照），用于写后精准计算增量。
     * 实现类不得在此阶段启动耗时外部进程。
     */
    default Object captureBaseline(List<Path> files) {
        return null;
    }

    /** 写盘成功后拉取快速内联诊断；无新错误、非代码文件或跳过时返回空串。 */
    String diagnoseAfterWrite(List<Path> writtenFiles);

    /** 结合写前基线执行写后内联诊断；默认委托 {@link #diagnoseAfterWrite(List)}。 */
    default String diagnoseAfterWrite(List<Path> writtenFiles, Object baseline) {
        return diagnoseAfterWrite(writtenFiles);
    }

    static PostEditDiagnostics none() {
        return NONE;
    }

    /** 容错捕获写前基线：未装配诊断器或回调抛异常时零开销静默返回 {@code null}。 */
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

    /** 容错追加写后诊断：任何异常或空输出都不污染原始成功文案。 */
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
