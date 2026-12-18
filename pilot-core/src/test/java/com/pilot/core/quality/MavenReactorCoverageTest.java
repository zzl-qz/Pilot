package com.pilot.core.quality;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class MavenReactorCoverageTest {

    @TempDir
    Path tempDir;

    @Test
    void blocksDownstreamPlTestWithoutAlsoMakeWhenUpstreamMainChanged() throws Exception {
        createThreeModuleReactor(tempDir);

        String gap = MavenReactorCoverage.staleUpstreamGap(tempDir,
            List.of("rover-common/src/main/java/com/rover/DatabaseConfig.java",
                "rover-gateway-core/src/test/java/com/rover/GatewayStoreTest.java"),
            List.of("mvn -pl rover-gateway-core -Dtest=GatewayStoreTest test → exit 0",
                "mvn -pl rover-common -Dtest=RoverDataSourceTest test → exit 0"));

        assertNotNull(gap);
        assertTrue(gap.contains("rover-gateway-core"));
        assertTrue(gap.contains("rover-common"));
        assertTrue(gap.contains("-am"));
    }

    @Test
    void allowsAlsoMakeMultiModulePlAndRootReactorCommands() throws Exception {
        createThreeModuleReactor(tempDir);
        List<String> changed = List.of("rover-common\\src\\main\\java\\com\\rover\\DatabaseConfig.java",
            "rover-gateway-core/src/test/java/com/rover/GatewayStoreTest.java");

        assertNull(MavenReactorCoverage.staleUpstreamGap(tempDir, changed,
            List.of("mvn -pl rover-gateway-core -am -Dtest=GatewayStoreTest test → exit 0")));
        assertNull(MavenReactorCoverage.staleUpstreamGap(tempDir, changed,
            List.of("mvn -pl rover-common,rover-gateway-core -Dtest=GatewayStoreTest test → exit 0")));
        assertNull(MavenReactorCoverage.staleUpstreamGap(tempDir, changed,
            List.of("mvn -Dtest=GatewayStoreTest test → exit 0")));
    }

    @Test
    void honorsChronologicalInstallBeforeTestOnly() throws Exception {
        createThreeModuleReactor(tempDir);
        List<String> changed = List.of("rover-common/src/main/java/com/rover/DatabaseConfig.java");

        // install 在前、下游 test 在后：放行
        assertNull(MavenReactorCoverage.staleUpstreamGap(tempDir, changed,
            List.of("mvn -pl rover-common -DskipTests install → exit 0",
                "mvn -pl rover-gateway-core -Dtest=GatewayStoreTest test → exit 0")));

        // 下游 test 在前、install 在后：下游测试跑在旧 ~/.m2 快照上，仍拦截
        assertNotNull(MavenReactorCoverage.staleUpstreamGap(tempDir, changed,
            List.of("mvn -pl rover-gateway-core -Dtest=GatewayStoreTest test → exit 0",
                "mvn -pl rover-common -DskipTests install → exit 0")));
    }

    @Test
    void detectsTransitiveUpstreamCdAndDashFInvocations() throws Exception {
        createThreeModuleReactor(tempDir);
        List<String> changed = List.of("rover-common/src/main/java/com/rover/DatabaseConfig.java");

        assertNotNull(MavenReactorCoverage.staleUpstreamGap(tempDir, changed,
            List.of("mvn -pl rover-app -Dtest=AppTest test → exit 0")));
        assertNotNull(MavenReactorCoverage.staleUpstreamGap(tempDir, changed,
            List.of("cd rover-gateway-core && mvn test → exit 0")));
        assertNotNull(MavenReactorCoverage.staleUpstreamGap(tempDir, changed,
            List.of("mvn -f rover-gateway-core/pom.xml test → exit 0")));
    }

    @Test
    void noFalsePositivesForTestOnlyUpstreamUnrelatedModuleOrExcludedArtifact() throws Exception {
        createThreeModuleReactor(tempDir);

        // 仅修改上游 src/test/ 不影响下游主产物
        assertNull(MavenReactorCoverage.staleUpstreamGap(tempDir,
            List.of("rover-common/src/test/java/com/rover/RoverDataSourceTest.java"),
            List.of("mvn -pl rover-gateway-core test → exit 0")));

        // 无依赖模块（rover-tools 仅在 exclusions 中提及 rover-common）不误报
        assertNull(MavenReactorCoverage.staleUpstreamGap(tempDir,
            List.of("rover-common/src/main/java/com/rover/DatabaseConfig.java"),
            List.of("mvn -pl rover-tools test → exit 0")));
    }

    private static void createThreeModuleReactor(Path root) throws Exception {
        Files.writeString(root.resolve("pom.xml"), """
            <project>
              <artifactId>rover-parent</artifactId>
              <modules>
                <module>rover-common</module>
                <module>rover-gateway-core</module>
                <module>rover-app</module>
                <module>rover-tools</module>
              </modules>
            </project>
            """);
        writePom(root, "rover-common", """
            <project>
              <parent><artifactId>rover-parent</artifactId></parent>
              <artifactId>rover-common</artifactId>
            </project>
            """);
        writePom(root, "rover-gateway-core", """
            <project>
              <parent><artifactId>rover-parent</artifactId></parent>
              <artifactId>rover-gateway-core</artifactId>
              <dependencies>
                <dependency><artifactId>rover-common</artifactId></dependency>
              </dependencies>
            </project>
            """);
        writePom(root, "rover-app", """
            <project>
              <parent><artifactId>rover-parent</artifactId></parent>
              <artifactId>rover-app</artifactId>
              <dependencies>
                <dependency><artifactId>rover-gateway-core</artifactId></dependency>
              </dependencies>
            </project>
            """);
        writePom(root, "rover-tools", """
            <project>
              <parent><artifactId>rover-parent</artifactId></parent>
              <artifactId>rover-tools</artifactId>
              <dependencies>
                <dependency>
                  <artifactId>some-lib</artifactId>
                  <exclusions>
                    <exclusion><artifactId>rover-common</artifactId></exclusion>
                  </exclusions>
                </dependency>
              </dependencies>
            </project>
            """);
    }

    private static void writePom(Path root, String module, String xml) throws Exception {
        Path dir = root.resolve(module);
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("pom.xml"), xml);
    }
}
