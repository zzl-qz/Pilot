package com.pilot.server.validation;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.function.IntFunction;

import com.pilot.core.exec.ProjectToolchainResolver;
import com.pilot.core.util.HostOs;
import com.pilot.core.util.Sha256;

/**
 * 工作区产物与运行环境的只读稳定指纹工具：将校验结果绑定到当时文件内容，文件发生增删改后指纹立即变化
 */
public final class WorkspaceFingerprint {

    private WorkspaceFingerprint() {
    }

    /** 计算指定相对路径集合的组合 SHA-256 指纹；无有效路径时返回空串表示无可校验产物 */
    public static String of(Path workspace, List<String> paths) {
        if (workspace == null || paths == null || paths.isEmpty()) {
            return "";
        }
        Path root = workspace.toAbsolutePath().normalize();
        List<String> entries = new ArrayList<>();
        for (String relative : paths) {
            if (relative == null || relative.isBlank()) {
                continue;
            }
            Path file;
            try {
                file = root.resolve(relative).normalize();
            } catch (RuntimeException e) {
                continue;
            }
            // 路径指到工作区外时只记下这个情况，避免直接读取外部文件。
            if (!file.startsWith(root)) {
                entries.add(relative + "\0OUTSIDE");
                continue;
            }
            // 文件被删和暂时读不了要分开记，否则两次状态不同也可能得到相同的指纹。
            if (!Files.isRegularFile(file)) {
                entries.add(relative + "\0MISSING");
                continue;
            }
            try {
                entries.add(relative + "\0" + Sha256.hex(file));
            } catch (IOException | RuntimeException e) {
                entries.add(relative + "\0UNREADABLE");
            }
        }
        // 先排序再合并，同一批文件换个顺序传入也应该得到同样的结果。
        entries.sort(String::compareTo);
        return entries.isEmpty() ? "" : Sha256.hex(String.join("\n", entries));
    }

    /** 当前宿主机运行环境指纹（操作系统 / CPU 架构 / JDK 主版本） */
    public static String environmentFingerprint() {
        return environmentFingerprint(null);
    }

    /** 计算绑定工作区的运行环境指纹：优先采用工作区匹配的目标 JDK 主版本，无匹配时回退宿主机 JVM */
    public static String environmentFingerprint(Path workspace) {
        return environmentFingerprint(workspace, ProjectToolchainResolver::findInstalledJdk, System.getenv("JAVA_HOME"));
    }

    static String environmentFingerprint(Path workspace, IntFunction<Optional<Path>> jdkFinder, String envJavaHome) {
        int javaMajor = resolveEffectiveJavaMajor(workspace, jdkFinder, envJavaHome);
        return HostOs.name() + "|" + System.getProperty("os.arch", "") + "|java" + javaMajor;
    }

    /** 项目要求的 JDK 在本机能找到时才按它计，否则沿用当前进程的版本。 */
    private static int resolveEffectiveJavaMajor(Path workspace, IntFunction<Optional<Path>> jdkFinder,
        String envJavaHome) {
        if (workspace == null) return Runtime.version().feature();
        OptionalInt required = ProjectToolchainResolver.detectRequiredJavaMajor(workspace);
        if (required.isEmpty()) return Runtime.version().feature();
        int target = required.getAsInt();
        if (matchesJavaHome(envJavaHome, target) || (jdkFinder != null && jdkFinder.apply(target).isPresent())) {
            return target;
        }
        return Runtime.version().feature();
    }

    private static boolean matchesJavaHome(String envJavaHome, int targetMajor) {
        if (envJavaHome == null || envJavaHome.isBlank()) {
            return false;
        }
        try {
            return ProjectToolchainResolver.readJdkMajor(Path.of(envJavaHome.strip())) == targetMajor;
        } catch (InvalidPathException ignored) {
            return false;
        }
    }
}
