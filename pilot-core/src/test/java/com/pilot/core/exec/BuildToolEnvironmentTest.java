package com.pilot.core.exec;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.util.HostOs;

class BuildToolEnvironmentTest {
    @TempDir
    Path workspace;

    @Test
    void upgradesOlderJavaHomeForBuildTools() throws IOException {
        Path pilot = jdk("pilot-jdk", "25.0.5");
        Path older = jdk("jdk-17", "17.0.11");
        Map<String, String> environment = environment(older.toString());

        BuildToolEnvironment.applyTo(environment, List.of("mvnw.cmd", "-q", "-pl", "pilot-core", "test"),
            pilot.toString());

        assertEquals(pilot.toString(), environment.get("JAVA_HOME"));
        assertTrue(environment.get("PATH").startsWith(pilot.resolve("bin").toString()), environment.get("PATH"));
    }

    @Test
    void upgradesLegacyVersionScheme() throws IOException {
        Path pilot = jdk("pilot-jdk", "25.0.5");
        Path older = jdk("jdk-8", "1.8.0_412");
        Map<String, String> environment = environment(older.toString());

        BuildToolEnvironment.applyTo(environment, List.of("mvn", "test"), pilot.toString());

        assertEquals(pilot.toString(), environment.get("JAVA_HOME"));
    }

    @Test
    void keepsUserJavaHomeThatIsNewer() throws IOException {
        Path pilot = jdk("pilot-jdk", "25.0.5");
        Path newer = jdk("jdk-26", "26.0.1");
        Map<String, String> environment = environment(newer.toString());

        BuildToolEnvironment.applyTo(environment, List.of("gradlew.bat", "build"), pilot.toString());

        assertEquals(newer.toString(), environment.get("JAVA_HOME"));
    }

    @Test
    void ignoresNonBuildCommands() throws IOException {
        Path pilot = jdk("pilot-jdk", "25.0.5");
        Path older = jdk("jdk-17", "17.0.11");
        Map<String, String> environment = environment(older.toString());

        BuildToolEnvironment.applyTo(environment, List.of("node", "--test", "scripts/package.test.mjs"),
            pilot.toString());

        assertEquals(older.toString(), environment.get("JAVA_HOME"));
    }

    @Test
    void fillsMissingJavaHome() throws IOException {
        Path pilot = jdk("pilot-jdk", "25.0.5");
        Map<String, String> environment = new LinkedHashMap<>();
        environment.put("PATH", "/usr/bin");

        BuildToolEnvironment.applyTo(environment, List.of("/opt/app/./mvnw", "verify"), pilot.toString());

        assertEquals(pilot.toString(), environment.get("JAVA_HOME"));
        assertEquals(pilot.resolve("bin") + File.pathSeparator + "/usr/bin", environment.get("PATH"));
    }

    @Test
    void ignoresPilotHomeWithoutCompiler() throws IOException {
        Path runtimeOnly = Files.createDirectory(workspace.resolve("jlink-runtime"));
        Path bin = Files.createDirectory(runtimeOnly.resolve("bin"));
        Files.createFile(bin.resolve(HostOs.isWindows() ? "java.exe" : "java"));
        Path older = jdk("jdk-17", "17.0.11");
        Map<String, String> environment = environment(older.toString());

        BuildToolEnvironment.applyTo(environment, List.of("mvn", "test"), runtimeOnly.toString());

        assertEquals(older.toString(), environment.get("JAVA_HOME"));
    }

    @Test
    void disablesIncrementalCompilationWhenBuildWritesIntoRunningClasspath() throws IOException {
        Path project = Files.createDirectory(workspace.resolve("project"));
        Path classes = Files.createDirectories(project.resolve("pilot-core/target/classes"));
        List<String> command = List.of("mvnw.cmd", "-q", "-pl", "pilot-core", "compile");

        List<String> protectedCommand =
            BuildToolEnvironment.protectRunningClasspath(command, project, classes.toString());

        assertEquals(List.of("mvnw.cmd", "-q", "-pl", "pilot-core", "compile",
            "-Dmaven.compiler.useIncrementalCompilation=false"), protectedCommand);
    }

    @Test
    void leavesBuildsOutsideRunningClasspathAlone() throws IOException {
        Path project = Files.createDirectory(workspace.resolve("project"));
        Path classes = Files.createDirectories(workspace.resolve("elsewhere/target/classes"));
        List<String> command = List.of("mvnw.cmd", "-q", "compile");

        List<String> untouched = BuildToolEnvironment.protectRunningClasspath(command, project, classes.toString());

        assertEquals(command, untouched);
    }

    @Test
    void keepsExistingIncrementalFlag() throws IOException {
        Path project = Files.createDirectory(workspace.resolve("project"));
        Path classes = Files.createDirectories(project.resolve("pilot-core/target/classes"));
        List<String> command = List.of("mvn", "compile", "-Dmaven.compiler.useIncrementalCompilation=false");

        List<String> untouched = BuildToolEnvironment.protectRunningClasspath(command, project, classes.toString());

        assertEquals(command, untouched);
    }

    @Test
    void protectsOnlyMavenBuilds() throws IOException {
        Path project = Files.createDirectory(workspace.resolve("project"));
        Path classes = Files.createDirectories(project.resolve("pilot-core/target/classes"));
        List<String> gradle = List.of("gradlew.bat", "build");
        List<String> node = List.of("node", "--test", "x.mjs");

        assertEquals(gradle, BuildToolEnvironment.protectRunningClasspath(gradle, project, classes.toString()));
        assertEquals(node, BuildToolEnvironment.protectRunningClasspath(node, project, classes.toString()));
    }

    private static Map<String, String> environment(String javaHome) {
        Map<String, String> environment = new LinkedHashMap<>();
        environment.put("JAVA_HOME", javaHome);
        environment.put("PATH", "/usr/bin");
        return environment;
    }

    private Path jdk(String name, String version) throws IOException {
        Path home = Files.createDirectory(workspace.resolve(name));
        Path bin = Files.createDirectory(home.resolve("bin"));
        Files.createFile(bin.resolve(HostOs.isWindows() ? "java.exe" : "java"));
        Files.createFile(bin.resolve(HostOs.isWindows() ? "javac.exe" : "javac"));
        Files.writeString(home.resolve("release"), "JAVA_VERSION=\"" + version + "\"\n");
        return home;
    }
}
