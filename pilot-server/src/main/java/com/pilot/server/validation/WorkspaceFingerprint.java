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
 * 工作区产物的稳定指纹。
 *
 * <p>用于把校验结果绑定到「当时那份文件内容」。文件被删、被改、新增，指纹都会变，
 * 所以旧证据不会在代码变化后继续被当成通过。只读取文件，不修改任何东西。
 */
public final class WorkspaceFingerprint {
    private WorkspaceFingerprint() {
    }

    /** 没有改动文件时返回空串：它和任何非空指纹都不相等，语义是「没有可校验的产物」。 */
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
            if (!file.startsWith(root)) {
                entries.add(relative + "\0OUTSIDE");
                continue;
            }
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
        entries.sort(String::compareTo);
        return entries.isEmpty() ? "" : Sha256.hex(String.join("\n", entries));
    }

    /** 当前运行环境指纹（操作系统 / CPU 架构 / JDK 主版本），用于绑定校验证据。 */
    public static String environmentFingerprint() {
        return environmentFingerprint(null);
    }

    /** 优先记录工作区实际匹配的目标 JDK 版本（无匹配时回退宿主机 JVM），用于准确绑定校验证据。 */
    public static String environmentFingerprint(Path workspace) {
        return environmentFingerprint(workspace, ProjectToolchainResolver::findInstalledJdk, System.getenv("JAVA_HOME"));
    }

    static String environmentFingerprint(Path workspace, IntFunction<Optional<Path>> jdkFinder, String envJavaHome) {
        int javaMajor = resolveEffectiveJavaMajor(workspace, jdkFinder, envJavaHome);
        return HostOs.name() + "|" + System.getProperty("os.arch", "") + "|java" + javaMajor;
    }

    private static int resolveEffectiveJavaMajor(Path workspace, IntFunction<Optional<Path>> jdkFinder,
        String envJavaHome) {
        if (workspace != null) {
            OptionalInt required = ProjectToolchainResolver.detectRequiredJavaMajor(workspace);
            if (required.isPresent()) {
                int target = required.getAsInt();
                if (matchesJavaHome(envJavaHome, target)
                    || (jdkFinder != null && jdkFinder.apply(target).isPresent())) {
                    return target;
                }
            }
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
