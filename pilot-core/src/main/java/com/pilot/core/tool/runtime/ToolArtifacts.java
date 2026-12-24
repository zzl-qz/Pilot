package com.pilot.core.tool.runtime;

import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * 工具运行期二进制产物（截图、PDF 渲染页等）的落盘目录管理
 * <p>
 * 服务启动时通过系统属性 {@value #PROPERTY} 注入产物根目录，使产物随会话数据一起保留与清理；
 * 未配置时退回系统临时目录，避免污染用户工作区。
 */
public final class ToolArtifacts {

    public static final String PROPERTY = "pilot.artifacts.dir"; // 产物根目录系统属性键

    private ToolArtifacts() {
    }

    /**
     * 返回并按需创建指定子桶目录，例如 {@code directory("browser/session-1")}
     */
    public static Path directory(String bucket) {
        Checks.isNotNull(bucket, "bucket 不能为空");

        // 优先用服务注入的产物根目录，否则退回系统临时目录，并校验 bucket 没往根目录外穿越
        String configured = Copies.trimmed(System.getProperty(PROPERTY));
        Path root = configured.isEmpty()
                ? Path.of(System.getProperty("java.io.tmpdir"), "pilot-artifacts")
                : Path.of(configured);
        Path normalizedRoot = root.toAbsolutePath().normalize();
        Path dir = normalizedRoot.resolve(bucket).toAbsolutePath().normalize();
        Checks.isTrue(dir.startsWith(normalizedRoot), "产物目录越界：" + bucket);
        try {
            return Files.createDirectories(dir);
        } catch (IOException e) {
            throw new UncheckedIOException("无法创建产物目录: " + dir, e);
        }
    }
}
