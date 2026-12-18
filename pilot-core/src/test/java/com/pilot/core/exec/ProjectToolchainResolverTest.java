package com.pilot.core.exec;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ProjectToolchainResolverTest {
    @TempDir
    Path tempDir;

    @Test
    void detectsJavaMajorAcrossPomGradleDotJavaVersionAndSdkmanrc() throws Exception {
        Path pomRepo = Files.createDirectories(tempDir.resolve("maven-repo"));
        Files.writeString(pomRepo.resolve("pom.xml"), """
            <project>
              <!-- <java.version>25</java.version> -->
              <properties>
                <maven.compiler.release>17</maven.compiler.release>
              </properties>
            </project>
            """);
        assertEquals(OptionalInt.of(17), ProjectToolchainResolver.detectRequiredJavaMajor(pomRepo));

        Path gradleRepo = Files.createDirectories(tempDir.resolve("gradle-repo"));
        Files.writeString(gradleRepo.resolve("build.gradle.kts"), """
            java {
                toolchain {
                    languageVersion.set(JavaLanguageVersion.of(21))
                }
            }
            """);
        assertEquals(OptionalInt.of(21), ProjectToolchainResolver.detectRequiredJavaMajor(gradleRepo));

        Path dotJavaRepo = Files.createDirectories(tempDir.resolve("dotjava-repo"));
        Files.writeString(dotJavaRepo.resolve(".java-version"), "temurin-1.8.0_392\n");
        assertEquals(OptionalInt.of(8), ProjectToolchainResolver.detectRequiredJavaMajor(dotJavaRepo));

        Path sdkRepo = Files.createDirectories(tempDir.resolve("sdk-repo"));
        Files.writeString(sdkRepo.resolve(".sdkmanrc"), "# comment\njava=17.0.10-tem\n");
        assertEquals(OptionalInt.of(17), ProjectToolchainResolver.detectRequiredJavaMajor(sdkRepo));
    }

    @Test
    void findsMatchingInstalledJdkAcrossMacLinuxAndWindowsLayouts() throws Exception {
        Path macRoot = Files.createDirectories(tempDir.resolve("mac-jvms"));
        Path macJdk17 = Files.createDirectories(macRoot.resolve("microsoft-17.jdk/Contents/Home"));
        createFakeJdk(macJdk17, "17.0.14", false);
        Path macJdk25 = Files.createDirectories(macRoot.resolve("openjdk-25.jdk/Contents/Home"));
        createFakeJdk(macJdk25, "25.0.1", false);

        Optional<Path> macFound = ProjectToolchainResolver.findInstalledJdk(17, false, true, null, List.of(macRoot));
        assertTrue(macFound.isPresent());
        assertEquals(macJdk17.toAbsolutePath().normalize(), macFound.get());

        Path winRoot = Files.createDirectories(tempDir.resolve("win-jvms"));
        Path winJdk17 = Files.createDirectories(winRoot.resolve("jdk-17.0.12"));
        createFakeJdk(winJdk17, "17.0.12", true);
        Optional<Path> winFound = ProjectToolchainResolver.findInstalledJdk(17, true, false, null, List.of(winRoot));
        assertTrue(winFound.isPresent());
        assertEquals(winJdk17.toAbsolutePath().normalize(), winFound.get());
        assertFalse(ProjectToolchainResolver.findInstalledJdk(11, true, false, null, List.of(winRoot)).isPresent());
    }

    @Test
    void detectsLocalPythonVenvNodeBinsAndQualityConstraints() throws Exception {
        Path repo = Files.createDirectories(tempDir.resolve("polyglot-repo"));
        Path posixBin = Files.createDirectories(repo.resolve(".venv/bin"));
        Files.writeString(posixBin.resolve("python"), "#!/bin/sh\n");
        Path winBin = Files.createDirectories(repo.resolve(".venv/Scripts"));
        Files.writeString(winBin.resolve("python.exe"), "exe");
        Path rootNodeBin = Files.createDirectories(repo.resolve("node_modules/.bin"));
        Path subDir = Files.createDirectories(repo.resolve("frontend"));
        Path subNodeBin = Files.createDirectories(subDir.resolve("node_modules/.bin"));
        Path csDir = Files.createDirectories(repo.resolve("config/checkstyle"));
        Files.writeString(csDir.resolve("checkstyle.xml"), """
            <module name="Checker">
              <module name="FileLength"><property name="max" value="750"/></module>
              <module name="LineLength"><property name="max" value="120"/></module>
            </module>
            """);
        Files.writeString(repo.resolve("biome.json"), "{}");

        assertTrue(ProjectToolchainResolver.detectLocalPythonVenv(repo, false).isPresent());
        assertTrue(ProjectToolchainResolver.detectLocalPythonVenv(repo, true).isPresent());

        List<Path> bins = ProjectToolchainResolver.detectLocalNodeBins(repo, subDir);
        assertEquals(2, bins.size());
        assertEquals(subNodeBin.toRealPath(), bins.get(0));
        assertEquals(rootNodeBin.toRealPath(), bins.get(1));

        String constraints = ProjectToolchainResolver.detectQualityConstraints(repo);
        assertTrue(constraints.contains("750"), constraints);
        assertTrue(constraints.contains("120"), constraints);
        assertTrue(constraints.contains("Biome"), constraints);
    }

    private static void createFakeJdk(Path home, String version, boolean windows) throws Exception {
        Path bin = Files.createDirectories(home.resolve("bin"));
        Files.writeString(bin.resolve(windows ? "java.exe" : "java"), "bin");
        Files.writeString(bin.resolve(windows ? "javac.exe" : "javac"), "bin");
        Files.writeString(home.resolve("release"), "JAVA_VERSION=\"" + version + "\"\n");
    }
}
