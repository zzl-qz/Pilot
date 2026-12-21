package com.pilot.core.exec;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.util.HostOs;

class BuildToolEnvironmentTest {
    @TempDir
    Path workspace;

    @Test
    void preservesValidUserJavaHomeForNormalProjectBuilds() throws IOException {
        Path pilot = jdk("pilot-jdk", "25.0.5");
        for (String[] spec : List.of(new String[] {"jdk-8", "1.8.0_412"}, new String[] {"jdk-11", "11.0.22"},
            new String[] {"jdk-17", "17.0.11"}, new String[] {"jdk-21", "21.0.5"})) {
            Path userJdk = jdk(spec[0], spec[1]);
            Map<String, String> environment = environment(userJdk.toString());

            BuildToolEnvironment.applyTo(environment, List.of("mvnw.cmd", "-q", "test"), pilot.toString());

            assertEquals(userJdk.toString(), environment.get("JAVA_HOME"), "应保留用户配置的 " + spec[0]);
            assertFalse(environment.get("PATH").contains(pilot.resolve("bin").toString()), environment.get("PATH"));
        }
    }

    @Test
    void upgradesOlderJavaHomeOnlyWhenBuildingPilotOwnRunningClasspath() throws IOException {
        Path pilot = jdk("pilot-jdk", "25.0.5");
        Path older = jdk("jdk-17", "17.0.11");
        Path project = Files.createDirectory(workspace.resolve("pilot-self"));
        Path classes = Files.createDirectories(project.resolve("pilot-core/target/classes"));
        Map<String, String> environment = environment(older.toString());

        BuildToolEnvironment.applyTo(environment, List.of("mvn", "test"), project, classes.toString(),
            pilot.toString());

        assertEquals(pilot.toString(), environment.get("JAVA_HOME"));
        assertTrue(environment.get("PATH").startsWith(pilot.resolve("bin").toString()), environment.get("PATH"));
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
    void guardsInTreeMavenBuildAgainstClasspathWipe() throws IOException {
        Path project = Files.createDirectory(workspace.resolve("project"));
        Path classes = Files.createDirectories(project.resolve("pilot-core/target/classes"));
        Map<String, String> environment = environment("/jdk");
        List<String> command = List.of("cmd", "/c", "set JAVA_HOME=D:\\jdk-25&& mvnw.cmd -q -pl pilot-core compile");

        BuildToolEnvironment.applyMavenIncrementalGuard(environment, command, project, classes.toString());

        assertEquals("-Dmaven.compiler.useIncrementalCompilation=false", environment.get("MAVEN_ARGS"));
    }

    @Test
    void keepsExistingMavenArgsWhenGuarding() throws IOException {
        Path project = Files.createDirectory(workspace.resolve("project"));
        Path classes = Files.createDirectories(project.resolve("pilot-core/target/classes"));
        Map<String, String> environment = environment("/jdk");
        environment.put("MAVEN_ARGS", "-X");

        BuildToolEnvironment.applyMavenIncrementalGuard(environment, List.of("mvn", "compile"), project,
            classes.toString());

        assertEquals("-Dmaven.compiler.useIncrementalCompilation=false -X", environment.get("MAVEN_ARGS"));
    }

    @Test
    void leavesBuildsOutsideRunningClasspathAlone() throws IOException {
        Path project = Files.createDirectory(workspace.resolve("project"));
        Path classes = Files.createDirectories(workspace.resolve("elsewhere/target/classes"));
        Map<String, String> environment = environment("/jdk");

        BuildToolEnvironment.applyMavenIncrementalGuard(environment, List.of("mvn", "compile"), project,
            classes.toString());

        assertFalse(environment.containsKey("MAVEN_ARGS"));
    }

    @Test
    void guardsOnlyMavenBuilds() throws IOException {
        Path project = Files.createDirectory(workspace.resolve("project"));
        Path classes = Files.createDirectories(project.resolve("pilot-core/target/classes"));
        Map<String, String> gradle = environment("/jdk");
        Map<String, String> node = environment("/jdk");
        Map<String, String> guarded = environment("/jdk");
        guarded.put("MAVEN_ARGS", "-Dmaven.compiler.useIncrementalCompilation=false");

        BuildToolEnvironment.applyMavenIncrementalGuard(gradle, List.of("gradlew.bat", "build"), project,
            classes.toString());
        BuildToolEnvironment.applyMavenIncrementalGuard(node, List.of("node", "--test", "x.mjs"), project,
            classes.toString());
        BuildToolEnvironment.applyMavenIncrementalGuard(guarded, List.of("mvn", "compile"), project,
            classes.toString());

        assertFalse(gradle.containsKey("MAVEN_ARGS"));
        assertFalse(node.containsKey("MAVEN_ARGS"));
        assertEquals("-Dmaven.compiler.useIncrementalCompilation=false", guarded.get("MAVEN_ARGS"));
    }

    @Test
    void applyExplicitJavaHomeUpdatesCaseInsensitiveKeysAndPrependsBinToPath() throws IOException {
        Path jdk17 = jdk("jdk-17-explicit", "17.0.10");
        Map<String, String> environment = new LinkedHashMap<>();
        environment.put("Java_Home", "/old/jdk25");
        environment.put("Path", "/usr/bin");

        BuildToolEnvironment.applyExplicitJavaHome(environment, jdk17.toString());

        assertEquals(jdk17.toString(), environment.get("Java_Home"));
        assertEquals(jdk17.resolve("bin") + File.pathSeparator + "/usr/bin", environment.get("Path"));

        // 非存在目录时不破坏原 PATH，只写入 JAVA_HOME 供命令返回原始错误
        Map<String, String> missing = environment("/old/jdk25");
        BuildToolEnvironment.applyExplicitJavaHome(missing, workspace.resolve("missing-jdk").toString());
        assertEquals(workspace.resolve("missing-jdk").toString(), missing.get("JAVA_HOME"));
        assertEquals("/usr/bin", missing.get("PATH"));
    }

    @Test
    void alignsProjectJdkFromPomWhenJavaHomeIsUnsetOrMismatched() throws IOException {
        Path pilot = jdk("pilot-jdk-25", "25.0.5");
        Path jdk17 = jdk("local-jdk-17", "17.0.12");
        Path project = Files.createDirectory(workspace.resolve("crm-api"));
        Files.writeString(project.resolve("pom.xml"),
            "<project><properties><java.version>17</java.version></properties></project>");

        Map<String, String> env = environment(pilot.toString());
        BuildToolEnvironment.applyTo(env, List.of("mvn", "test-compile", "-B"), project, "", pilot.toString(),
            major -> major == 17 ? Optional.of(jdk17) : Optional.empty());

        assertEquals(jdk17.toString(), env.get("JAVA_HOME"));
        assertTrue(env.get("PATH").startsWith(jdk17.resolve("bin").toString()), env.get("PATH"));

        Map<String, String> unsetEnv = new LinkedHashMap<>();
        unsetEnv.put("PATH", "/usr/bin");
        BuildToolEnvironment.applyTo(unsetEnv, List.of("mvn", "test-compile"), project, "", pilot.toString(),
            major -> major == 17 ? Optional.of(jdk17) : Optional.empty());
        assertEquals(jdk17.toString(), unsetEnv.get("JAVA_HOME"));

        // 当本机缺少目标 JDK 时报告 mismatched 且不破坏已有有效 JDK
        Map<String, String> fallbackEnv = environment(pilot.toString());
        BuildToolEnvironment.JdkAlignment missingAlignment =
            BuildToolEnvironment.alignProjectJdk(fallbackEnv, project, major -> Optional.empty());
        assertFalse(missingAlignment.aligned());
        assertTrue(missingAlignment.mismatched());
        assertEquals(17, missingAlignment.requiredMajor());
        assertEquals(25, missingAlignment.effectiveMajor());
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
