package com.pilot.server.validation;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class WorkspaceFingerprintTest {
    @TempDir
    Path workspace;

    @Test
    void fingerprintsBinaryFileAndDetectsByteChanges() throws Exception {
        Path artifact = workspace.resolve("artifact.png");
        Files.write(artifact, new byte[] {(byte)0x89, 'P', 'N', 'G', 0, (byte)0xff});
        String before = WorkspaceFingerprint.of(workspace, List.of("artifact.png"));
        Files.write(artifact, new byte[] {(byte)0x89, 'P', 'N', 'G', 1, (byte)0xff});
        String after = WorkspaceFingerprint.of(workspace, List.of("artifact.png"));

        assertNotEquals(before, after);
        assertFalse("UNREADABLE".equals(before));
        assertFalse("UNREADABLE".equals(after));
    }

    @Test
    void environmentFingerprintAlignsWithMatchedWorkspaceJdkAndFallsBackToHostJvm() throws Exception {
        Path java17Repo = Files.createDirectories(workspace.resolve("jdk17-repo"));
        Files.writeString(java17Repo.resolve("pom.xml"),
            "<project><properties><maven.compiler.release>17</maven.compiler.release></properties></project>\n");
        Path fakeJdk17 = Files.createDirectories(workspace.resolve("fake-jdk-17"));
        Files.writeString(fakeJdk17.resolve("release"), "JAVA_VERSION=\"17.0.12\"\n");

        // 匹配到本机安装的 JDK 17 时记录 java17
        String matched = WorkspaceFingerprint.environmentFingerprint(java17Repo,
            major -> major == 17 ? Optional.of(fakeJdk17) : Optional.empty(), null);
        assertTrue(matched.endsWith("|java17"), matched);

        // 现有 JAVA_HOME 已匹配目标 JDK 17 时同样记录 java17
        String viaEnvHome = WorkspaceFingerprint.environmentFingerprint(java17Repo, major -> Optional.empty(),
            fakeJdk17.toString());
        assertTrue(viaEnvHome.endsWith("|java17"), viaEnvHome);

        // 无匹配 JDK 安装时回退宿主机 JVM 版本
        String hostTag = "|java" + Runtime.version().feature();
        String fallbackMissingJdk =
            WorkspaceFingerprint.environmentFingerprint(java17Repo, major -> Optional.empty(), null);
        assertTrue(fallbackMissingJdk.endsWith(hostTag), fallbackMissingJdk);

        // 非 Java 工作区与无参重载回退宿主机 JVM 版本
        Path pyRepo = Files.createDirectories(workspace.resolve("py-repo"));
        Files.writeString(pyRepo.resolve("pyproject.toml"), "[project]\nname='demo'\n");
        assertTrue(WorkspaceFingerprint.environmentFingerprint(pyRepo).endsWith(hostTag));
        assertTrue(WorkspaceFingerprint.environmentFingerprint().endsWith(hostTag));
    }
}
