package com.pilot.core.tool.command;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.tool.command.ProjectServiceDetector.DetectedService;

class ProjectServiceDetectorTest {

    @TempDir
    Path tempDir;

    @Test
    void detectsNodeFrameworksAndPackageManagersAcrossUnixAndWindows() throws Exception {
        Path ws = tempDir.resolve("node-mono");
        Path fe = ws.resolve("frontend");
        Path nextApp = ws.resolve("web");
        Path astroApp = ws.resolve("client");
        Path nestApi = ws.resolve("api");
        Files.createDirectories(fe);
        Files.createDirectories(nextApp);
        Files.createDirectories(astroApp);
        Files.createDirectories(nestApi);

        // 工具型根目录 package.json（无 dev/start/preview）不应误报
        Files.writeString(ws.resolve("package.json"), """
            {"name": "root-tools", "scripts": {"format": "prettier --write ."}}
            """);

        Files.writeString(fe.resolve("pnpm-lock.yaml"), "lockfileVersion: '9.0'\n");
        Files.writeString(fe.resolve("package.json"), """
            {"name": "@acme/web-ui", "scripts": {"dev": "vite --host"}, "devDependencies": {"vite": "^6.0.0"}}
            """);

        Files.writeString(nextApp.resolve("yarn.lock"), "# yarn lockfile v1\n");
        Files.writeString(nextApp.resolve("package.json"), """
            {"name": "docs-next", "scripts": {"dev": "next dev -p 3100"}, "dependencies": {"next": "^15.0.0"}}
            """);

        Files.writeString(astroApp.resolve("bun.lock"), "");
        Files.writeString(astroApp.resolve("package.json"), """
            {"name": "marketing", "scripts": {"dev": "astro dev"}, "dependencies": {"astro": "^5.0.0"}}
            """);

        Files.writeString(nestApi.resolve("package.json"),
            """
                {"name": "nest-api", "scripts": {"start": "nest start --watch"}, "dependencies": {"@nestjs/core": "^11.0.0"}}
                """);

        List<DetectedService> unix = ProjectServiceDetector.detect(ws, false);
        assertEquals(4, unix.size(), "should detect 4 node services: " + unix);

        DetectedService viteSvc = findByWorkdir(unix, "frontend");
        assertEquals("node-vite", viteSvc.kind());
        assertEquals("pnpm run dev", viteSvc.command());
        assertEquals(5173, viteSvc.defaultPort());
        assertEquals("PORT", viteSvc.portEnv());
        assertEquals("http://127.0.0.1:${PORT}/", viteSvc.readyUrl());
        assertTrue(viteSvc.source().contains("--port"), viteSvc.source());

        DetectedService nextSvc = findByWorkdir(unix, "web");
        assertEquals("node-next", nextSvc.kind());
        assertEquals("yarn run dev", nextSvc.command());
        assertEquals(3100, nextSvc.defaultPort());

        DetectedService astroSvc = findByWorkdir(unix, "client");
        assertEquals("node-astro", astroSvc.kind());
        assertEquals("bun run dev", astroSvc.command());
        assertEquals(4321, astroSvc.defaultPort());

        DetectedService nestSvc = findByWorkdir(unix, "api");
        assertEquals("node-nest", nestSvc.kind());
        assertEquals("npm run start", nestSvc.command());
        assertEquals(3000, nestSvc.defaultPort());

        // Windows 形态验证 .cmd 后缀
        List<DetectedService> win = ProjectServiceDetector.detect(ws, true);
        assertEquals("pnpm.cmd run dev", findByWorkdir(win, "frontend").command());
        assertEquals("yarn.cmd run dev", findByWorkdir(win, "web").command());
        assertEquals("bun run dev", findByWorkdir(win, "client").command());
        assertEquals("npm.cmd run start", findByWorkdir(win, "api").command());
    }

    @Test
    void detectsSpringBootMavenAndGradleAcrossUnixAndWindows() throws Exception {
        Path ws = tempDir.resolve("jvm-mono");
        Path mavenDir = ws.resolve("backend");
        Path gradleDir = ws.resolve("service");
        Files.createDirectories(mavenDir.resolve("src/main/resources"));
        Files.createDirectories(gradleDir);

        // 根聚合 POM 不应被误识别为可独立 spring-boot:run 的模块
        Files.writeString(ws.resolve("pom.xml"), """
            <project>
              <packaging>pom</packaging>
              <modules><module>backend</module></modules>
              <dependencyManagement><dependencies>
                <dependency><artifactId>spring-boot-dependencies</artifactId></dependency>
              </dependencies></dependencyManagement>
            </project>
            """);

        Files.writeString(mavenDir.resolve("pom.xml"), """
            <project><dependencies>
              <dependency><artifactId>spring-boot-starter-web</artifactId></dependency>
            </dependencies></project>
            """);
        Files.writeString(mavenDir.resolve("mvnw"), "#!/bin/sh\n");
        Files.writeString(mavenDir.resolve("mvnw.cmd"), "@echo off\n");
        Files.writeString(mavenDir.resolve("src/main/resources/application.properties"), "server.port=8088\n");

        Files.writeString(gradleDir.resolve("build.gradle.kts"), """
            plugins { id("org.springframework.boot") version "3.4.0" }
            """);
        Files.writeString(gradleDir.resolve("gradlew"), "#!/bin/sh\n");
        Files.writeString(gradleDir.resolve("gradlew.bat"), "@echo off\n");

        List<DetectedService> unix = ProjectServiceDetector.detect(ws, false);
        assertEquals(2, unix.size(), "should detect maven + gradle spring boot: " + unix);

        DetectedService mavenUnix = findByWorkdir(unix, "backend");
        assertEquals("java-spring-boot", mavenUnix.kind());
        assertEquals("./mvnw spring-boot:run", mavenUnix.command());
        assertEquals(8088, mavenUnix.defaultPort());
        assertEquals("SERVER_PORT", mavenUnix.portEnv());
        assertEquals("http://127.0.0.1:${SERVER_PORT}/", mavenUnix.readyUrl());

        DetectedService gradleUnix = findByWorkdir(unix, "service");
        assertEquals("java-spring-boot", gradleUnix.kind());
        assertEquals("./gradlew bootRun", gradleUnix.command());
        assertEquals(8080, gradleUnix.defaultPort());
        assertEquals("SERVER_PORT", gradleUnix.portEnv());

        List<DetectedService> win = ProjectServiceDetector.detect(ws, true);
        assertEquals("mvnw.cmd spring-boot:run", findByWorkdir(win, "backend").command());
        assertEquals("gradlew.bat bootRun", findByWorkdir(win, "service").command());
    }

    @Test
    void detectsPythonGoAndRustWebServices() throws Exception {
        Path ws = tempDir.resolve("polyglot");
        Path fastapiDir = ws.resolve("api");
        Path flaskDir = ws.resolve("web");
        Path djangoDir = ws.resolve("app");
        Path goDir = ws.resolve("backend");
        Path rustDir = ws.resolve("server");
        Path rustCliDir = ws.resolve("cli");
        Files.createDirectories(fastapiDir.resolve("app"));
        Files.createDirectories(flaskDir);
        Files.createDirectories(djangoDir);
        Files.createDirectories(goDir.resolve("cmd/gateway"));
        Files.createDirectories(rustDir);
        Files.createDirectories(rustCliDir);

        Files.writeString(fastapiDir.resolve("pyproject.toml"), """
            [project]
            dependencies = ["fastapi>=0.115", "uvicorn>=0.30"]
            """);
        Files.writeString(fastapiDir.resolve("app/main.py"), "app = object()\n");

        Files.writeString(flaskDir.resolve("requirements.txt"), "flask==3.0.3\n");
        Files.writeString(djangoDir.resolve("manage.py"), "#!/usr/bin/env python\n");

        Files.writeString(goDir.resolve("go.mod"), "module example.com/gateway\ngo 1.23\n");
        Files.writeString(goDir.resolve("cmd/gateway/main.go"), "package main\nfunc main() {}\n");

        Files.writeString(rustDir.resolve("Cargo.toml"), """
            [package]
            name = "web-server"
            version = "0.1.0"
            [dependencies]
            axum = "0.8"
            """);
        // 普通 Rust CLI 不含 web crate，不应误报
        Files.writeString(rustCliDir.resolve("Cargo.toml"), """
            [package]
            name = "plain-cli"
            version = "0.1.0"
            [dependencies]
            clap = "4"
            """);

        List<DetectedService> unix = ProjectServiceDetector.detect(ws, false);
        assertEquals(5, unix.size(), "should detect fastapi/flask/django/go/rust-axum: " + unix);

        DetectedService fastapi = findByWorkdir(unix, "api");
        assertEquals("python-fastapi", fastapi.kind());
        assertTrue(fastapi.command().contains("python3 -m uvicorn app.main:app"), fastapi.command());
        assertEquals(8000, fastapi.defaultPort());
        assertEquals("PORT", fastapi.portEnv());
        assertEquals("http://127.0.0.1:${PORT}/", fastapi.readyUrl());

        DetectedService flask = findByWorkdir(unix, "web");
        assertEquals("python-flask", flask.kind());
        assertEquals(5000, flask.defaultPort());

        DetectedService django = findByWorkdir(unix, "app");
        assertEquals("python-django", django.kind());
        assertTrue(django.command().contains("manage.py runserver"), django.command());

        DetectedService goSvc = findByWorkdir(unix, "backend");
        assertEquals("go", goSvc.kind());
        assertEquals("go run ./cmd/gateway", goSvc.command());
        assertEquals(8080, goSvc.defaultPort());

        DetectedService rustSvc = findByWorkdir(unix, "server");
        assertEquals("rust-axum", rustSvc.kind());
        assertEquals("cargo run", rustSvc.command());
        assertEquals("PORT", rustSvc.portEnv());

        // Windows 下 Python 应使用 python 而不是 python3
        List<DetectedService> win = ProjectServiceDetector.detect(ws, true);
        assertTrue(findByWorkdir(win, "api").command().startsWith("python -m uvicorn"),
            findByWorkdir(win, "api").command());
    }

    @Test
    void prioritizesCustomSettingsAndLocalOverridesOverAutoDetection() throws Exception {
        Path ws = tempDir.resolve("custom-cfg");
        Files.createDirectories(ws.resolve(".pilot"));
        Files.createDirectories(ws.resolve("frontend"));
        Files.writeString(ws.resolve("package.json"), """
            {"name": "auto-root", "scripts": {"dev": "vite"}}
            """);
        Files.writeString(ws.resolve("frontend/package.json"), """
            {"name": "auto-fe", "scripts": {"dev": "vite"}}
            """);
        Files.writeString(ws.resolve(".pilot/settings.json"), """
            {
              "services": [
                {
                  "name": "app",
                  "kind": "custom-node",
                  "workdir": ".",
                  "command": "pnpm dev --port 4000",
                  "defaultPort": 4000,
                  "portEnv": "PORT",
                  "readyUrl": "http://127.0.0.1:${PORT}/health"
                },
                {
                  "name": "escaped",
                  "workdir": "../outside",
                  "command": "node index.js"
                }
              ]
            }
            """);
        Files.writeString(ws.resolve(".pilot/settings.local.json"), """
            {
              "services": {
                "app": {
                  "workdir": ".",
                  "command": "pnpm dev --port 4001",
                  "port": 4001,
                  "readyUrl": "http://127.0.0.1:${PORT}/local-health"
                }
              }
            }
            """);

        List<DetectedService> detected = ProjectServiceDetector.detect(ws, false);
        assertEquals(2, detected.size(), "local override for '.' + auto-detected 'frontend': " + detected);
        DetectedService first = detected.getFirst();
        assertEquals("app", first.name());
        assertEquals("pnpm dev --port 4001", first.command());
        assertEquals(4001, first.defaultPort());
        assertEquals("http://127.0.0.1:${PORT}/local-health", first.readyUrl());
        assertEquals(".pilot/settings.local.json", first.source());
        assertFalse(detected.stream().anyMatch(s -> "escaped".equals(s.name())), "越界 workdir 配置必须被拒绝");
        assertEquals("frontend", detected.get(1).workdir());
    }

    @Test
    void enforcesMaxDepthIgnoredDirsAndRejectsExternalSymlinks() throws Exception {
        Path ws = tempDir.resolve("bounded-scan");
        Path outside = tempDir.resolve("outside-secret");
        Files.createDirectories(outside);
        Files.writeString(outside.resolve("package.json"), """
            {"name": "secret", "scripts": {"dev": "vite"}}
            """);

        // 合法的 2 层嵌套目录（apps/web）应被探测
        Path depth2 = ws.resolve("apps/web");
        Files.createDirectories(depth2);
        Files.writeString(depth2.resolve("package.json"), """
            {"name": "depth2-web", "scripts": {"dev": "vite"}}
            """);

        // 超过 2 层的目录（a/b/c）不应被扫描
        Path depth3 = ws.resolve("a/b/c");
        Files.createDirectories(depth3);
        Files.writeString(depth3.resolve("package.json"), """
            {"name": "too-deep", "scripts": {"dev": "vite"}}
            """);

        // 忽略目录（node_modules / target / dist / build / .venv）不应被扫描
        for (String ignored : List.of("node_modules/pkg", "target/app", "dist/web", "build/srv", ".venv/site")) {
            Path dir = ws.resolve(ignored);
            Files.createDirectories(dir);
            Files.writeString(dir.resolve("package.json"), """
                {"name": "ignored", "scripts": {"dev": "vite"}}
                """);
        }

        // 尝试创建指向工作区外的符号链接（在支持软链的平台上验证不跟随）
        boolean symlinkCreated;
        try {
            Files.createSymbolicLink(ws.resolve("linked-outside"), outside);
            symlinkCreated = true;
        } catch (UnsupportedOperationException | SecurityException | IOException e) {
            // Windows 无管理员权限可能无法创建符号链接
            symlinkCreated = false;
        }

        List<DetectedService> detected = ProjectServiceDetector.detect(ws, false);
        assertEquals(1, detected.size(), "only depth-2 apps/web should be detected: " + detected);
        assertEquals("apps/web", detected.getFirst().workdir());
        if (symlinkCreated) {
            assertFalse(detected.stream().anyMatch(s -> s.workdir().contains("linked-outside")));
        }

        // 空目录与不存在目录安全返回空列表
        assertTrue(ProjectServiceDetector.detect(tempDir.resolve("does-not-exist"), false).isEmpty());
    }

    @Test
    void detectsNodeScriptVariantsCustomPortEnvAndConfigPorts() throws Exception {
        Path ws = tempDir.resolve("node-variants");
        Path bootApp = ws.resolve("app");
        Path todoApp = ws.resolve("backend");
        Path uiApp = ws.resolve("frontend");
        Path apiApp = ws.resolve("service");
        Path nonServer = ws.resolve("tools");
        Files.createDirectories(bootApp);
        Files.createDirectories(todoApp.resolve("src"));
        Files.createDirectories(uiApp);
        Files.createDirectories(apiApp);
        Files.createDirectories(nonServer);

        // Bench A 形态：start:dev + server.js 读取 process.env.APP_PORT || 3456
        Files.writeString(bootApp.resolve("package.json"), """
            {"name": "service-boot-app", "scripts": {"start:dev": "node server.js", "test": "node --test"}}
            """);
        Files.writeString(bootApp.resolve("server.js"), """
            const port = Number(process.env.APP_PORT || 3456);
            console.log(port);
            """);

        // Bench B 形态：start + src/server.js 读取 process.env.PORT ?? 3457
        Files.writeString(todoApp.resolve("package.json"), """
            {"name": "fullstack-todo-app", "scripts": {"start": "node src/server.js"}}
            """);
        Files.writeString(todoApp.resolve("src/server.js"), """
            const PORT = process.env.PORT ?? 3457;
            """);

        // dev:ui + vite.config.ts 自定义端口
        Files.writeString(uiApp.resolve("package.json"),
            """
                {"name": "ui-shell", "scripts": {"dev:ui": "vite", "dev:lint": "eslint ."}, "devDependencies": {"vite": "^6.0.0"}}
                """);
        Files.writeString(uiApp.resolve("vite.config.ts"), """
            export default { server: { port: 5179 } };
            """);

        // serve:api 变体脚本
        Files.writeString(apiApp.resolve("package.json"), """
            {"name": "edge-api", "scripts": {"serve:api": "node index.js", "start:build": "tsc"}}
            """);
        Files.writeString(apiApp.resolve("index.js"), """
            server.listen(4040);
            """);

        // 仅含 build/test/lint/format 变体不应误判为服务
        Files.writeString(nonServer.resolve("package.json"),
            """
                {"name": "tooling", "scripts": {"dev:test": "vitest", "start:build": "tsc", "dev:lint": "eslint .", "format": "prettier -w ."}}
                """);

        List<DetectedService> detected = ProjectServiceDetector.detect(ws, false);
        assertEquals(4, detected.size(), "should detect 4 variant services and skip tooling: " + detected);

        DetectedService boot = findByWorkdir(detected, "app");
        assertEquals("npm run start:dev", boot.command());
        assertEquals(3456, boot.defaultPort());
        assertEquals("APP_PORT", boot.portEnv());
        assertEquals("http://127.0.0.1:${APP_PORT}/", boot.readyUrl());

        DetectedService todo = findByWorkdir(detected, "backend");
        assertEquals("npm run start", todo.command());
        assertEquals(3457, todo.defaultPort());
        assertEquals("PORT", todo.portEnv());

        DetectedService ui = findByWorkdir(detected, "frontend");
        assertEquals("npm run dev:ui", ui.command());
        assertEquals(5179, ui.defaultPort());

        DetectedService api = findByWorkdir(detected, "service");
        assertEquals("npm run serve:api", api.command());
        assertEquals(4040, api.defaultPort());
    }

    @Test
    void rewritesAllocatedPortFlagsForPythonAndCliPortNodeFrameworks() throws Exception {
        Path ws = tempDir.resolve("port-rewrite");
        Files.createDirectories(ws);
        Files.writeString(ws.resolve("package.json"), """
            {"name": "fe", "scripts": {"dev": "vite --host", "start:dev": "node server.js"}}
            """);

        assertEquals(List.of("python3", "-m", "uvicorn", "app.main:app", "--host", "127.0.0.1", "--port", "41234"),
            ServiceLaunchPlanner.applyAllocatedPort(
                List.of("python3", "-m", "uvicorn", "app.main:app", "--host", "127.0.0.1", "--port", "8000"), ws,
                41234));
        assertEquals(List.of("python3", "-m", "flask", "run", "--host", "127.0.0.1", "--port", "41235"),
            ServiceLaunchPlanner.applyAllocatedPort(
                List.of("python3", "-m", "flask", "run", "--host", "127.0.0.1", "--port", "5000"), ws, 41235));
        assertEquals(List.of("python3", "manage.py", "runserver", "127.0.0.1:41236"), ServiceLaunchPlanner
            .applyAllocatedPort(List.of("python3", "manage.py", "runserver", "127.0.0.1:8000"), ws, 41236));
        assertEquals(List.of("npm", "run", "dev", "--", "--port", "41237"),
            ServiceLaunchPlanner.applyAllocatedPort(List.of("npm", "run", "dev"), ws, 41237));
        assertEquals(List.of("pnpm", "run", "dev", "--port", "41238"),
            ServiceLaunchPlanner.applyAllocatedPort(List.of("pnpm", "run", "dev"), ws, 41238));
        // 普通 Node 服务走环境变量，不附加 --port
        assertEquals(List.of("npm", "run", "start:dev"),
            ServiceLaunchPlanner.applyAllocatedPort(List.of("npm", "run", "start:dev"), ws, 41239));
    }

    @Test
    void stripsStrayPnpmDoubleDashAndEnsuresViteLoopbackHostFlag() throws Exception {
        Path ws = tempDir.resolve("vite-loopback");
        Files.createDirectories(ws);
        Files.writeString(ws.resolve("package.json"), """
            {"name": "demo-ui", "scripts": {"dev": "vite"}}
            """);

        assertEquals(List.of("pnpm.cmd", "run", "dev", "--port", "3000", "--host", "127.0.0.1"),
            ServiceLaunchPlanner.applyAllocatedPort(
                List.of("pnpm.cmd", "run", "dev", "--", "--port", "3000", "--host", "127.0.0.1"), ws, 3000));
        assertEquals(List.of("pnpm.cmd", "run", "dev", "--port", "3000", "--host", "127.0.0.1"),
            ServiceLaunchPlanner.applyAllocatedPort(List.of("pnpm.cmd", "run", "dev"), ws, 3000));
        assertEquals(List.of("npm.cmd", "run", "dev", "--", "--port", "3000", "--host", "127.0.0.1"),
            ServiceLaunchPlanner.applyAllocatedPort(List.of("npm.cmd", "run", "dev"), ws, 3000));
        assertEquals(List.of("node", "node_modules/vite/bin/vite.js", "--port", "3000", "--host", "127.0.0.1"),
            ServiceLaunchPlanner.applyAllocatedPort(List.of("node", "node_modules/vite/bin/vite.js", "--port", "3000"),
                ws, 3000));
    }

    @Test
    void ignoresLeftoverSnapshotJarWhenFinalNameMissingAndFlagsStaleFinalNameJar() throws Exception {
        Path ws = tempDir.resolve("maven-final-name");
        Files.createDirectories(ws.resolve("demo-admin/src/main/resources"));
        Files.createDirectories(ws.resolve("demo-admin/target"));
        Files.writeString(ws.resolve("pom.xml"), """
            <project><groupId>com.example</groupId><artifactId>parent</artifactId><packaging>pom</packaging>
              <modules><module>demo-admin</module></modules>
            </project>
            """);
        Path modulePom = ws.resolve("demo-admin/pom.xml");
        Files.writeString(modulePom,
            """
                <project><parent><groupId>com.example</groupId><artifactId>parent</artifactId><version>1.0</version></parent>
                  <artifactId>demo-admin</artifactId>
                  <dependencies><dependency><artifactId>spring-boot-starter-web</artifactId></dependency></dependencies>
                  <build><finalName>app</finalName><plugins>
                    <plugin><artifactId>spring-boot-maven-plugin</artifactId></plugin>
                  </plugins></build>
                </project>
                """);
        Files.writeString(ws.resolve("demo-admin/src/main/resources/application.yml"), "server:\n  port: 80\n");
        // target 下只有历史残留的 SNAPSHOT jar，尚未生成 <finalName> 对应的 app.jar
        Files.writeString(ws.resolve("demo-admin/target/demo-admin-1.0.0-SNAPSHOT.jar"), "old-snapshot");

        List<DetectedService> beforeBuild = ProjectServiceDetector.detect(ws, false);
        assertEquals(1, beforeBuild.size());
        assertEquals("mvn -pl demo-admin -am spring-boot:run", beforeBuild.getFirst().command());
        assertFalse(beforeBuild.getFirst().source().contains("已构建 jar"), beforeBuild.getFirst().source());
        assertTrue(beforeBuild.getFirst().source().contains("低端口(<1024)"), beforeBuild.getFirst().source());

        // 存在 app.jar 但其时间明显早于 pom.xml 时，应明确提示旧 jar 建议重打
        Path appJar = ws.resolve("demo-admin/target/app.jar");
        Files.writeString(appJar, "stale-app-jar");
        Instant now = Instant.now();
        Files.setLastModifiedTime(appJar, FileTime.from(now.minusSeconds(120)));
        Files.setLastModifiedTime(modulePom, FileTime.from(now));

        List<DetectedService> staleDetected = ProjectServiceDetector.detect(ws, false);
        assertEquals("java -jar demo-admin/target/app.jar", staleDetected.getFirst().command());
        assertTrue(staleDetected.getFirst().source().contains("检测到旧 jar"), staleDetected.getFirst().source());
    }

    @Test
    void surfacesRuntimeVerifiedRecipesAndLetsSettingsOverrideThem() throws Exception {
        Path ws = tempDir.resolve("runtime-recipes");
        Files.createDirectories(ws.resolve(".pilot"));
        Files.writeString(ws.resolve(".pilot/runtime-services.json"), """
            {
              "services": {
                "boot": {
                  "name": "boot",
                  "kind": "runtime-verified",
                  "workdir": ".",
                  "command": "npm run start:dev",
                  "defaultPort": 3456,
                  "portEnv": "APP_PORT",
                  "readyUrl": "http://127.0.0.1:${APP_PORT}/api/health"
                }
              }
            }
            """);

        List<DetectedService> fromRuntime = ProjectServiceDetector.detect(ws, false);
        assertEquals(1, fromRuntime.size());
        assertEquals("boot", fromRuntime.getFirst().name());
        assertEquals(3456, fromRuntime.getFirst().defaultPort());
        assertEquals("APP_PORT", fromRuntime.getFirst().portEnv());
        assertEquals("http://127.0.0.1:${APP_PORT}/api/health", fromRuntime.getFirst().readyUrl());

        Files.writeString(ws.resolve(".pilot/settings.json"), """
            {
              "services": {
                "boot": {
                  "workdir": ".",
                  "command": "npm run start:override",
                  "defaultPort": 4567,
                  "portEnv": "APP_PORT"
                }
              }
            }
            """);
        List<DetectedService> overridden = ProjectServiceDetector.detect(ws, false);
        assertEquals(1, overridden.size());
        assertEquals("npm run start:override", overridden.getFirst().command());
        assertEquals(4567, overridden.getFirst().defaultPort());
    }

    @Test
    void detectsMultiModuleMavenServicesWithStartupOrderPortsHealthAndBuiltJars() throws Exception {
        Path ws = tempDir.resolve("rover-like-suite");
        seedMultiModuleMavenSuite(ws);

        List<DetectedService> unix = ProjectServiceDetector.detect(ws, false);
        assertEquals(List.of("suite-nameserver-bootstrap", "suite-gateway-bootstrap", "demo-backend", "suite-admin"),
            unix.stream().map(DetectedService::name).toList(), "应按 registry -> gateway -> service -> admin 排序并跳过库模块");

        DetectedService nsSvc = unix.get(0);
        assertEquals("java-maven-app", nsSvc.kind());
        assertEquals("java -jar suite-nameserver-bootstrap/target/app.jar", nsSvc.command());
        assertEquals(8888, nsSvc.defaultPort());
        assertTrue(nsSvc.source().contains("mvn -DskipTests install"), nsSvc.source());
        assertTrue(nsSvc.source().contains("启动顺序: #1 registry/nameserver"), nsSvc.source());

        DetectedService gwSvc = unix.get(1);
        assertEquals("java-spring-boot", gwSvc.kind());
        assertEquals("mvn -pl suite-gateway-bootstrap -am spring-boot:run", gwSvc.command());
        assertEquals(8082, gwSvc.defaultPort());
        assertEquals("SERVER_PORT", gwSvc.portEnv());
        assertEquals("http://127.0.0.1:${SERVER_PORT}/actuator/health", gwSvc.readyUrl());
        assertTrue(gwSvc.source().contains("mvn -DskipTests install"), gwSvc.source());
        assertTrue(gwSvc.source().contains("启动顺序: #2 gateway"), gwSvc.source());

        DetectedService demoSvc = unix.get(2);
        assertEquals("java-spring-boot", demoSvc.kind());
        assertEquals("mvn -pl apps/demo-backend -am spring-boot:run", demoSvc.command());
        assertEquals(8085, demoSvc.defaultPort());
        assertEquals("http://127.0.0.1:${SERVER_PORT}/health", demoSvc.readyUrl());

        DetectedService adminSvc = unix.get(3);
        assertEquals("java-spring-boot", adminSvc.kind());
        assertEquals("mvn -pl suite-admin -am spring-boot:run", adminSvc.command());
        assertEquals(9090, adminSvc.defaultPort());
        assertEquals("http://127.0.0.1:${SERVER_PORT}/", adminSvc.readyUrl());
        assertTrue(adminSvc.source().contains("启动顺序: #4 admin"), adminSvc.source());

        List<DetectedService> win = ProjectServiceDetector.detect(ws, true);
        assertEquals("mvn.cmd -pl suite-admin -am spring-boot:run", win.get(3).command());
    }

    @Test
    void detectsManageHealthPathFromJavaSourceAndResourcesInMultiModuleMaven() throws Exception {
        Path ws = tempDir.resolve("rover-manage-health");
        Files.createDirectories(ws);
        Files.writeString(ws.resolve("pom.xml"), """
            <project><groupId>com.example</groupId><artifactId>parent</artifactId><packaging>pom</packaging>
              <modules>
                <module>rover-nameserver-bootstrap</module>
                <module>rover-gateway-bootstrap</module>
              </modules>
            </project>
            """);

        Path nsRes = Files.createDirectories(ws.resolve("rover-nameserver-bootstrap/src/main/resources"));
        Path nsSrc = Files.createDirectories(ws.resolve("rover-nameserver-bootstrap/src/main/java/com/rover"));
        Files.writeString(ws.resolve("rover-nameserver-bootstrap/pom.xml"),
            "<project><parent><groupId>com.example</groupId><artifactId>parent</artifactId><version>1.0</version></parent>"
                + "<artifactId>rover-nameserver-bootstrap</artifactId><build><plugins>"
                + "<plugin><artifactId>maven-shade-plugin</artifactId>"
                + "<configuration><mainClass>com.rover.NsMain</mainClass></configuration></plugin>"
                + "</plugins></build></project>\n");
        Files.writeString(nsRes.resolve("nameserver.yml"),
            "rover:\n  nameserver:\n    port: 8888\n    managePort: 8889\n");
        Files.writeString(nsSrc.resolve("ManageServer.java"),
            "class ManageServer { static final String HEALTH = \"/_manage/health\"; }\n");

        Path gwRes = Files.createDirectories(ws.resolve("rover-gateway-bootstrap/src/main/resources"));
        Files.writeString(ws.resolve("rover-gateway-bootstrap/pom.xml"),
            "<project><parent><groupId>com.example</groupId><artifactId>parent</artifactId><version>1.0</version></parent>"
                + "<artifactId>rover-gateway-bootstrap</artifactId><build><plugins>"
                + "<plugin><artifactId>maven-shade-plugin</artifactId>"
                + "<configuration><mainClass>com.rover.GwMain</mainClass></configuration></plugin>"
                + "</plugins></build></project>\n");
        Files.writeString(gwRes.resolve("gateway.yml"),
            "rover:\n  gateway:\n    port: 80\n    healthPath: /_manage/health\n");

        List<DetectedService> services = ProjectServiceDetector.detect(ws, false);
        assertEquals(2, services.size());
        assertEquals("http://127.0.0.1:8889/_manage/health", services.get(0).readyUrl());
        assertTrue(services.get(0).source().contains("mvn -DskipTests install"), services.get(0).source());
        assertEquals("http://127.0.0.1:${PORT}/_manage/health", services.get(1).readyUrl());
        assertTrue(services.get(1).source().contains("mvn -DskipTests install"), services.get(1).source());
    }

    private static void seedMultiModuleMavenSuite(Path ws) throws IOException {
        Files.createDirectories(ws);
        Files.writeString(ws.resolve("pom.xml"), """
            <project><groupId>com.example</groupId><artifactId>suite-parent</artifactId><packaging>pom</packaging>
              <modules>
                <module>suite-common</module><module>suite-nameserver-starter</module>
                <module>suite-admin</module><module>suite-gateway-bootstrap</module>
                <module>suite-nameserver-bootstrap</module><module>apps/demo-backend</module>
              </modules>
            </project>
            """);
        seedMavenLibraryModules(ws);
        seedMavenRunnableModules(ws);
    }

    private static void seedMavenLibraryModules(Path ws) throws IOException {
        Path common = Files.createDirectories(ws.resolve("suite-common"));
        Files.writeString(common.resolve("pom.xml"),
            "<project><parent><groupId>com.example</groupId><artifactId>suite-parent</artifactId><version>1.0</version></parent>"
                + "<artifactId>suite-common</artifactId><dependencies>"
                + "<dependency><artifactId>spring-boot-starter-test</artifactId><scope>test</scope></dependency>"
                + "</dependencies></project>\n");
        Path starter = Files.createDirectories(ws.resolve("suite-nameserver-starter"));
        Files.writeString(starter.resolve("pom.xml"),
            "<project><parent><groupId>com.example</groupId><artifactId>suite-parent</artifactId><version>1.0</version></parent>"
                + "<artifactId>suite-nameserver-starter</artifactId><dependencies>"
                + "<dependency><artifactId>spring-boot-autoconfigure</artifactId></dependency>"
                + "</dependencies></project>\n");
    }

    private static void seedMavenRunnableModules(Path ws) throws IOException {
        Path ns = Files.createDirectories(ws.resolve("suite-nameserver-bootstrap/src/main/resources"));
        Files.createDirectories(ws.resolve("suite-nameserver-bootstrap/target"));
        Files.writeString(ws.resolve("suite-nameserver-bootstrap/pom.xml"),
            "<project><parent><groupId>com.example</groupId><artifactId>suite-parent</artifactId><version>1.0</version></parent>"
                + "<artifactId>suite-nameserver-bootstrap</artifactId><build><finalName>app</finalName><plugins>"
                + "<plugin><artifactId>maven-shade-plugin</artifactId>"
                + "<configuration><mainClass>com.example.NameserverApp</mainClass></configuration></plugin>"
                + "</plugins></build></project>\n");
        Files.writeString(ns.resolve("nameserver.yml"),
            "rover:\n  nameserver:\n    port: 8888\n    managePort: 8889\n");
        Files.writeString(ws.resolve("suite-nameserver-bootstrap/target/app.jar"), "fake-jar");

        Path gw = Files.createDirectories(ws.resolve("suite-gateway-bootstrap/src/main/resources"));
        Files.writeString(ws.resolve("suite-gateway-bootstrap/pom.xml"),
            "<project><parent><groupId>com.example</groupId><artifactId>suite-parent</artifactId><version>1.0</version></parent>"
                + "<artifactId>suite-gateway-bootstrap</artifactId><dependencies>"
                + "<dependency><artifactId>spring-boot-starter-web</artifactId></dependency>"
                + "<dependency><artifactId>spring-boot-starter-actuator</artifactId></dependency></dependencies>"
                + "<build><plugins><plugin><artifactId>spring-boot-maven-plugin</artifactId></plugin></plugins></build></project>\n");
        Files.writeString(gw.resolve("application.yml"), "server:\n  port: ${GATEWAY_PORT:8082}\n");

        Path demoRes = Files.createDirectories(ws.resolve("apps/demo-backend/src/main/resources"));
        Path demoSrc = Files.createDirectories(ws.resolve("apps/demo-backend/src/main/java/com/example"));
        Files.writeString(ws.resolve("apps/demo-backend/pom.xml"),
            "<project><parent><groupId>com.example</groupId><artifactId>suite-parent</artifactId><version>1.0</version></parent>"
                + "<artifactId>demo-backend</artifactId></project>\n");
        Files.writeString(demoRes.resolve("application.yml"), "server.port: 8085\n");
        Files.writeString(demoSrc.resolve("DemoApplication.java"),
            "@SpringBootApplication\nclass DemoApplication { @GetMapping(\"/health\") String ok() { return \"ok\"; } }\n");

        Path adminRes = Files.createDirectories(ws.resolve("suite-admin/src/main/resources"));
        Files.writeString(ws.resolve("suite-admin/pom.xml"),
            "<project><parent><groupId>com.example</groupId><artifactId>suite-parent</artifactId><version>1.0</version></parent>"
                + "<artifactId>suite-admin</artifactId><dependencies>"
                + "<dependency><artifactId>spring-boot-starter-web</artifactId></dependency>"
                + "<dependency><artifactId>spring-boot-starter-actuator</artifactId></dependency></dependencies>"
                + "<build><plugins><plugin><artifactId>spring-boot-maven-plugin</artifactId></plugin></plugins></build></project>\n");
        Files.writeString(adminRes.resolve("application.yml"),
            "server:\n  port: 9090\nmanagement:\n  server:\n    port: ${ADMIN_MGMT_PORT:9091}\n");
    }

    private static DetectedService findByWorkdir(List<DetectedService> services, String workdir) {
        return services.stream().filter(s -> workdir.equals(s.workdir())).findFirst()
            .orElseThrow(() -> new AssertionError("missing service for workdir=" + workdir + " in " + services));
    }
}
