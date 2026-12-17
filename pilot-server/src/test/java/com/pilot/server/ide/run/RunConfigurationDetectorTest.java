package com.pilot.server.ide.run;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.xml.sax.SAXException;

class RunConfigurationDetectorTest {
    private final RunConfigurationDetector detector = new RunConfigurationDetector();

    @TempDir
    Path temp;

    @Test
    void detectsMultiModuleMavenSpringBootJavaMainAndCrossPlatformWrappers() throws Exception {
        Path repo = Files.createDirectories(temp.resolve("maven-repo"));
        Files.writeString(repo.resolve("pom.xml"), """
            <project>
              <modelVersion>4.0.0</modelVersion>
              <modules>
                <module>backend</module>
                <module>cli</module>
                <module>../outside-evil</module>
              </modules>
            </project>
            """);
        Files.writeString(repo.resolve("mvnw"), "#!/bin/sh\n");
        Files.writeString(repo.resolve("mvnw.cmd"), "@echo off\n");

        Path bootFile = repo.resolve("backend/src/main/java/com/demo/ApiApplication.java");
        Files.createDirectories(bootFile.getParent());
        Files.writeString(bootFile, """
                        package com.demo;
                        import org.springframework.boot.autoconfigure.SpringBootApplication;
            import org.xml.sax.SAXException;
                        @SpringBootApplication
                        public class ApiApplication {
                            public static void main(String[] args) {}
                        }
                        """);
        // 注释与字符串字面量中的注解和 main 均不应被误判为真实入口
        Path commentOnly = repo.resolve("backend/src/main/java/com/demo/CommentOnly.java");
        Files.writeString(commentOnly, """
            package com.demo;
            /* @SpringBootApplication
               public static void main(String[] args) {} */
            public class CommentOnly {
                static final String MARKER = "@SpringBootApplication";
                static final String MAIN_SNIPPET = "public static void main(String[] args) {}";
                static final String HUGE_TEXT_BLOCK = \"\"\"
                    %s
                    @SpringBootApplication
                    public static void main(String[] args) {}
                    \"\"\";
            }
            """.formatted("x".repeat(30_000)));
        Path cliFile = repo.resolve("cli/src/main/java/com/demo/CliTool.java");
        Files.createDirectories(cliFile.getParent());
        Files.writeString(cliFile, """
            package com.demo;
            public class CliTool {
                public static void main(String... args) {}
            }
            """);

        Map<String, RunConfiguration> posix = byId(detector.detect(repo, false));
        RunConfiguration boot = posix.get("auto:spring_boot:backend:com.demo.apiapplication");
        assertNotNull(boot);
        assertEquals("Spring Boot: ApiApplication", boot.name());
        assertEquals(RunConfiguration.KIND_SPRING_BOOT, boot.kind());
        assertEquals("./mvnw -pl backend spring-boot:run", boot.command());
        assertTrue(boot.debugCommand().contains(
            "-Dspring-boot.run.jvmArguments=-agentlib:jdwp=transport=dt_socket,server=y,suspend=y,address=127.0.0.1:{{DEBUG_PORT}}"));
        assertEquals(RunConfiguration.DEBUG_JAVA_JDI, boot.debugKind());
        assertEquals("com.demo.ApiApplication", boot.mainClass());
        assertEquals("backend", boot.modulePath());
        assertFalse(posix.containsKey("auto:spring_boot:backend:com.demo.commentonly"));

        RunConfiguration cli = posix.get("auto:java_main:cli:com.demo.clitool");
        assertNotNull(cli);
        assertEquals("Java Main: CliTool", cli.name());
        assertEquals("./mvnw -pl cli -am -DskipTests compile", cli.beforeLaunchCommand());
        assertTrue(cli.debugCommand().contains("{{DEBUG_PORT}}"));

        assertEquals("./mvnw test", posix.get("auto:maven:test").command());
        assertEquals("./mvnw compile", posix.get("auto:maven:compile").command());

        Map<String, RunConfiguration> windows = byId(detector.detect(repo, true));
        assertEquals("mvnw.cmd -pl backend spring-boot:run",
            windows.get("auto:spring_boot:backend:com.demo.apiapplication").command());
        assertEquals("mvnw.cmd test", windows.get("auto:maven:test").command());

        Files.delete(repo.resolve("mvnw"));
        Files.delete(repo.resolve("mvnw.cmd"));
        assertEquals("mvn test", byId(detector.detect(repo, false)).get("auto:maven:test").command());
        assertEquals("mvn test", byId(detector.detect(repo, true)).get("auto:maven:test").command());
    }

    @Test
    void guardsPomXmlAgainstXxeAndFallsBackSafely() throws Exception {
        // 标准合法 pom.xml 必须通过 DOM 安全解析（绝不能因未知 XML 特性回退正则）
        var doc = BuildModuleScanner
            .parseXmlSafely("<project><modules><module>api</module><module>web</module></modules></project>");
        assertEquals(2, doc.getElementsByTagName("module").getLength());

        // 含 DOCTYPE 的 XXE 负载必须被 SAXException 拦截（而非 ParserConfigurationException）
        String xxePom = """
            <?xml version="1.0" encoding="UTF-8"?>
            <!DOCTYPE foo [ <!ENTITY xxe SYSTEM "file:///etc/passwd"> ]>
            <project><modules><module>app</module></modules></project>
            """;
        assertThrows(SAXException.class, () -> BuildModuleScanner.parseXmlSafely(xxePom));

        Path repo = Files.createDirectories(temp.resolve("xxe-repo"));
        Files.writeString(repo.resolve("pom.xml"), xxePom);
        Path mainFile = repo.resolve("app/src/main/java/App.java");
        Files.createDirectories(mainFile.getParent());
        Files.writeString(mainFile, "public class App { public static void main(String[] args) {} }");

        Map<String, RunConfiguration> configs = byId(detector.detect(repo, false));
        assertTrue(configs.containsKey("auto:java_main:app:app"));
        assertTrue(configs.containsKey("auto:maven:test"));
    }

    @Test
    void detectsGradleWithCrossPlatformWrapperAndSpringBootPlugin() throws Exception {
        Path repo = Files.createDirectories(temp.resolve("gradle-repo"));
        Files.writeString(repo.resolve("build.gradle.kts"), """
            plugins {
                id("org.springframework.boot") version "4.0.0"
            }
            """);
        Files.writeString(repo.resolve("gradlew"), "#!/bin/sh\n");
        Files.writeString(repo.resolve("gradlew.bat"), "@echo off\n");
        Path boot = repo.resolve("src/main/java/demo/BootApp.java");
        Files.createDirectories(boot.getParent());
        Files.writeString(boot, "package demo; @SpringBootApplication public class BootApp {}");

        Map<String, RunConfiguration> posix = byId(detector.detect(repo, false));
        assertEquals("./gradlew bootRun", posix.get("auto:gradle:run").command());
        assertEquals("./gradlew test", posix.get("auto:gradle:test").command());
        assertNotNull(posix.get("auto:spring_boot:demo.bootapp"));

        Map<String, RunConfiguration> win = byId(detector.detect(repo, true));
        assertEquals("gradlew.bat bootRun", win.get("auto:gradle:run").command());
        assertEquals("gradlew.bat test", win.get("auto:gradle:test").command());
    }

    @Test
    void detectsNodeUpToDepthTwoWithNodeInspectorAndPackageManager() throws Exception {
        Path repo = Files.createDirectories(temp.resolve("node-repo"));
        Files.writeString(repo.resolve("pnpm-lock.yaml"), "lockfileVersion: '9.0'\n");
        Path frontend = Files.createDirectories(repo.resolve("pilot-web/frontend"));
        Files.writeString(frontend.resolve("package.json"), """
            {
              "name": "frontend",
              "scripts": {
                "dev": "vite",
                "start": "node src/server.mjs",
                "build": "vite build",
                "test": "vitest run",
                "check": "tsc --noEmit",
                "prebuild": "echo pre"
              }
            }
            """);
        // 深度 3 与 node_modules 均不应被扫描
        Path tooDeep = Files.createDirectories(repo.resolve("a/b/c"));
        Files.writeString(tooDeep.resolve("package.json"), "{\"scripts\":{\"dev\":\"vite\"}}");
        Path ignored = Files.createDirectories(repo.resolve("node_modules/pkg"));
        Files.writeString(ignored.resolve("package.json"), "{\"scripts\":{\"dev\":\"vite\"}}");

        Map<String, RunConfiguration> configs = byId(detector.detect(repo, false));
        RunConfiguration dev = configs.get("auto:npm:pilot-web-frontend:dev");
        assertNotNull(dev);
        assertEquals("pnpm run dev", dev.command());
        assertEquals("pilot-web/frontend", dev.workdir());
        assertEquals(RunConfiguration.DEBUG_NONE, dev.debugKind());

        RunConfiguration start = configs.get("auto:npm:pilot-web-frontend:start");
        assertNotNull(start);
        assertEquals("node --inspect-brk=127.0.0.1:{{DEBUG_PORT}} src/server.mjs", start.debugCommand());
        assertEquals(RunConfiguration.DEBUG_NODE_INSPECTOR, start.debugKind());

        assertTrue(configs.containsKey("auto:npm:pilot-web-frontend:build"));
        assertTrue(configs.containsKey("auto:npm:pilot-web-frontend:test"));
        assertTrue(configs.containsKey("auto:npm:pilot-web-frontend:check"));
        assertFalse(configs.containsKey("auto:npm:pilot-web-frontend:prebuild"));
        assertFalse(configs.containsKey("auto:npm:a-b-c:dev"));
        assertFalse(configs.containsKey("auto:npm:node_modules-pkg:dev"));
    }

    @Test
    void detectsPythonGoRustAndSuggestsFullstackCompound() throws Exception {
        Path repo = Files.createDirectories(temp.resolve("polyglot-repo"));
        Files.writeString(repo.resolve("pyproject.toml"), "[project]\nname = \"demo\"\n");
        Files.writeString(repo.resolve("main.py"), "print('hi')\n");
        Files.writeString(repo.resolve("app.py"), "print('app')\n");
        Path posixVenv = repo.resolve(".venv/bin/python");
        Files.createDirectories(posixVenv.getParent());
        Files.writeString(posixVenv, "#!/bin/sh\n");
        Path winVenv = repo.resolve(".venv/Scripts/python.exe");
        Files.createDirectories(winVenv.getParent());
        Files.writeString(winVenv, "exe");
        Files.writeString(repo.resolve("go.mod"), "module example.com/demo\n");
        Files.writeString(repo.resolve("Cargo.toml"), "[package]\nname = \"demo\"\n");
        Path web = Files.createDirectories(repo.resolve("web"));
        Files.writeString(web.resolve("package.json"), "{\"scripts\":{\"dev\":\"vite\"}}");

        Map<String, RunConfiguration> posix = byId(detector.detect(repo, false));
        assertEquals(".venv/bin/python main.py", posix.get("auto:python:main.py").command());
        assertEquals(".venv/bin/python app.py", posix.get("auto:python:app.py").command());
        assertEquals(".venv/bin/python -m pytest", posix.get("auto:python:pytest").command());
        assertEquals("go run .", posix.get("auto:go:run").command());
        assertEquals("go test ./...", posix.get("auto:go:test").command());
        assertEquals("cargo run", posix.get("auto:rust:run").command());
        assertEquals("cargo test", posix.get("auto:rust:test").command());

        RunConfiguration compound = posix.get("auto:compound:fullstack");
        assertNotNull(compound);
        assertEquals("全栈联调（后端 + 前端）", compound.name());
        assertEquals(RunConfiguration.KIND_COMPOUND, compound.kind());
        assertEquals(2, compound.compoundIds().size());
        assertTrue(compound.compoundIds().contains("auto:npm:web:dev"));

        Map<String, RunConfiguration> win = byId(detector.detect(repo, true));
        assertEquals(".venv\\Scripts\\python.exe main.py", win.get("auto:python:main.py").command());
    }

    @Test
    void detectsRealPilotWorkspaceIncludingSpringBootFrontendAndFullstackCompound() {
        Path pilotRoot = Path.of(System.getProperty("basedir", ".")).resolve("..").toAbsolutePath().normalize();
        if (!Files.isRegularFile(pilotRoot.resolve("pom.xml"))) {
            return;
        }
        List<RunConfiguration> ordered = detector.detect(pilotRoot);
        Map<String, RunConfiguration> configs = byId(ordered);
        RunConfiguration server = configs.get("auto:spring_boot:pilot-server:com.pilot.server.pilotserverapplication");
        assertNotNull(server, "应在真实 Pilot 仓库探测到 PilotServerApplication");
        assertEquals("Spring Boot: PilotServerApplication", server.name());
        assertEquals(server.id(), ordered.get(0).id(), "Spring Boot 主入口应排在默认运行配置首位");
        assertTrue(configs.containsKey("auto:npm:pilot-web-frontend:dev-ui"), "应探测到 pilot-web/frontend 的 dev:ui 脚本");
        RunConfiguration feBuild = configs.get("auto:npm:pilot-web-frontend:build");
        assertNotNull(feBuild, "应探测到 pilot-web/frontend 的 build 脚本");
        assertEquals(RunConfiguration.DEBUG_NODE_INSPECTOR, feBuild.debugKind());
        RunConfiguration fullstack = configs.get("auto:compound:fullstack");
        assertNotNull(fullstack, "应自动生成全栈联调复合配置");
        assertEquals(fullstack.id(), ordered.get(1).id(), "全栈联调复合配置应排在次位");
        assertEquals(List.of(server.id(), "auto:npm:pilot-web-frontend:dev-ui"), fullstack.compoundIds());
    }

    @Test
    void detectsSubdirectoryMavenBackendWithFrontendMonorepo() throws Exception {
        Path mono = Files.createDirectories(temp.resolve("monorepo"));
        Path backend = Files.createDirectories(mono.resolve("backend"));
        Files.writeString(backend.resolve("pom.xml"), "<project><modelVersion>4.0.0</modelVersion></project>");
        Files.writeString(backend.resolve("mvnw"), "#!/bin/sh\n");
        Files.writeString(backend.resolve("mvnw.cmd"), "@echo off\n");
        Path app = backend.resolve("src/main/java/com/acme/ServerApp.java");
        Files.createDirectories(app.getParent());
        Files.writeString(app, "package com.acme; @SpringBootApplication public class ServerApp {}");
        Path frontend = Files.createDirectories(mono.resolve("frontend"));
        Files.writeString(frontend.resolve("package.json"), "{\"scripts\":{\"dev\":\"vite\"}}");

        Map<String, RunConfiguration> posix = byId(detector.detect(mono, false));
        RunConfiguration boot = posix.get("auto:spring_boot:backend:com.acme.serverapp");
        assertNotNull(boot);
        assertEquals("backend", boot.workdir());
        assertEquals("./mvnw spring-boot:run", boot.command());
        assertEquals("backend", posix.get("auto:maven:backend:test").workdir());
        RunConfiguration compound = posix.get("auto:compound:fullstack");
        assertNotNull(compound);
        assertEquals(List.of(boot.id(), "auto:npm:frontend:dev"), compound.compoundIds());

        Map<String, RunConfiguration> win = byId(detector.detect(mono, true));
        assertEquals("mvnw.cmd spring-boot:run", win.get(boot.id()).command());
    }

    @Test
    void detectsNestedMultiLevelMavenModulesAndFallbackChildPomDirs() throws Exception {
        // 场景 A：多层嵌套 Maven 聚合工程 parent -> services -> crm-app
        Path nested = Files.createDirectories(temp.resolve("nested-maven"));
        Files.writeString(nested.resolve("pom.xml"), "<project><modules><module>services</module></modules></project>");
        Path services = Files.createDirectories(nested.resolve("services"));
        Files.writeString(services.resolve("pom.xml"),
            "<project><modules><module>crm-app</module></modules></project>");
        Path crmApp = nested.resolve("services/crm-app/src/main/java/com/rst/crm/CrmApplication.java");
        Files.createDirectories(crmApp.getParent());
        Files.writeString(crmApp, "package com.rst.crm; @SpringBootApplication public class CrmApplication {}");

        Map<String, RunConfiguration> nestedConfigs = byId(detector.detect(nested, false));
        RunConfiguration crmBoot = nestedConfigs.get("auto:spring_boot:services-crm-app:com.rst.crm.crmapplication");
        assertNotNull(crmBoot, "应递归探测到 2 层嵌套 Maven 子模块中的 Spring Boot 入口");
        assertEquals("mvn -pl services/crm-app spring-boot:run", crmBoot.command());
        assertEquals("services/crm-app", crmBoot.modulePath());

        // 场景 B：根 pom 未声明 <modules>，兜底扫描一级子目录 pom.xml
        Path fallback = Files.createDirectories(temp.resolve("fallback-maven"));
        Files.writeString(fallback.resolve("pom.xml"), "<project><modelVersion>4.0.0</modelVersion></project>");
        Path apiDir = Files.createDirectories(fallback.resolve("crm-api"));
        Files.writeString(apiDir.resolve("pom.xml"), "<project><modelVersion>4.0.0</modelVersion></project>");
        Path apiBoot = apiDir.resolve("src/main/java/com/rst/ApiApp.java");
        Files.createDirectories(apiBoot.getParent());
        Files.writeString(apiBoot, "package com.rst; @SpringBootApplication public class ApiApp {}");

        Map<String, RunConfiguration> fallbackConfigs = byId(detector.detect(fallback, false));
        RunConfiguration foundApi = fallbackConfigs.get("auto:spring_boot:crm-api:com.rst.apiapp");
        assertNotNull(foundApi, "父 pom 未列出 modules 时仍应补扫一级子目录 pom.xml");
        assertEquals("mvn -pl crm-api spring-boot:run", foundApi.command());
    }

    @Test
    void detectsSubdirectoryAndMultiProjectGradleSpringBoot() throws Exception {
        Path mono = Files.createDirectories(temp.resolve("gradle-mono"));
        Path backend = Files.createDirectories(mono.resolve("backend"));
        Files.writeString(backend.resolve("settings.gradle.kts"), "include(\":crm-server\", \":crm-common\")\n");
        Files.writeString(backend.resolve("gradlew"), "#!/bin/sh\n");
        Files.writeString(backend.resolve("gradlew.bat"), "@echo off\n");
        Path app = backend.resolve("crm-server/src/main/java/com/rst/CrmGradleApp.java");
        Files.createDirectories(app.getParent());
        Files.writeString(app, "package com.rst; @SpringBootApplication public class CrmGradleApp {}");

        Map<String, RunConfiguration> posix = byId(detector.detect(mono, false));
        RunConfiguration boot = posix.get("auto:spring_boot:backend-crm-server:com.rst.crmgradleapp");
        assertNotNull(boot, "应探测到 backend/settings.gradle.kts 中的子项目 Spring Boot 入口");
        assertEquals("backend", boot.workdir());
        assertEquals("./gradlew :crm-server:bootRun", boot.command());
        assertEquals("backend", posix.get("auto:gradle:backend:test").workdir());

        Map<String, RunConfiguration> win = byId(detector.detect(mono, true));
        assertEquals("gradlew.bat :crm-server:bootRun", win.get(boot.id()).command());
    }

    @Test
    void addsBeforeLaunchForMultiModuleSpringBootDisambiguatesDuplicateNamesAndBuildsAllServicesCompound()
        throws Exception {
        Path repo = Files.createDirectories(temp.resolve("multi-service"));
        Files.writeString(repo.resolve("pom.xml"),
            "<project><modules><module>crm-common</module><module>order-service</module><module>crm-service</module></modules></project>");
        Files.createDirectories(repo.resolve("crm-common/src/main/java"));
        Path orderApp = repo.resolve("order-service/src/main/java/com/rst/order/Application.java");
        Files.createDirectories(orderApp.getParent());
        Files.writeString(orderApp, "package com.rst.order; @SpringBootApplication public class Application {}");
        Path crmApp = repo.resolve("crm-service/src/main/java/com/rst/crm/Application.java");
        Files.createDirectories(crmApp.getParent());
        Files.writeString(crmApp, "package com.rst.crm; @SpringBootApplication public class Application {}");
        Path web = Files.createDirectories(repo.resolve("web"));
        Files.writeString(web.resolve("package.json"), "{\"scripts\":{\"dev\":\"vite\"}}");

        Map<String, RunConfiguration> configs = byId(detector.detect(repo, false));
        RunConfiguration orderBoot = configs.get("auto:spring_boot:order-service:com.rst.order.application");
        RunConfiguration crmBoot = configs.get("auto:spring_boot:crm-service:com.rst.crm.application");
        assertNotNull(orderBoot);
        assertNotNull(crmBoot);
        assertEquals("Spring Boot: Application (order-service)", orderBoot.name(), "多模块同名启动类应自动附带模块名消歧");
        assertEquals("Spring Boot: Application (crm-service)", crmBoot.name(), "多模块同名启动类应自动附带模块名消歧");
        assertEquals("mvn -pl order-service -am -DskipTests install", orderBoot.beforeLaunchCommand(),
            "多模块 Spring Boot 应自动前置 -am install 确保兄弟模块依赖可用");
        assertEquals("mvn -pl crm-service -am -DskipTests install", crmBoot.beforeLaunchCommand());

        RunConfiguration allServices = configs.get("auto:compound:all-services");
        assertNotNull(allServices, "存在多个后端服务时应自动生成多模块组合配置");
        assertEquals(List.of(orderBoot.id(), crmBoot.id()), allServices.compoundIds());
        RunConfiguration fullstack = configs.get("auto:compound:fullstack");
        assertNotNull(fullstack);
        assertEquals(List.of(orderBoot.id(), crmBoot.id(), "auto:npm:web:dev"), fullstack.compoundIds());
    }

    private static Map<String, RunConfiguration> byId(List<RunConfiguration> configs) {
        return configs.stream().collect(Collectors.toMap(RunConfiguration::id, Function.identity()));
    }
}
