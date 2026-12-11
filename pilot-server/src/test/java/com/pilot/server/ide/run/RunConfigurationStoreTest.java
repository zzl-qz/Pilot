package com.pilot.server.ide.run;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;

import com.pilot.core.workspace.WorkspaceViolationException;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

class RunConfigurationStoreTest {
    private final RunConfigurationStore store = new RunConfigurationStore();

    @TempDir
    Path temp;

    @Test
    void persistsAtomicallyMergesOverridesAndSupportsDeleteResetAndHide() throws Exception {
        Path workspace = Files.createDirectories(temp.resolve("repo"));
        RunConfiguration autoBackend = RunConfiguration.builder().id("auto:spring_boot:app").name("Spring Boot: App")
            .kind(RunConfiguration.KIND_SPRING_BOOT).command("./mvnw spring-boot:run").autoDetected(true).build();
        RunConfiguration autoFrontend = RunConfiguration.builder().id("auto:npm:dev").name("npm: dev")
            .kind(RunConfiguration.KIND_NPM).command("npm run dev").autoDetected(true).build();
        RunConfiguration autoCompound =
            RunConfiguration.builder().id("auto:compound:fullstack").name("全栈联调").kind(RunConfiguration.KIND_COMPOUND)
                .compoundIds(List.of(autoBackend.id(), autoFrontend.id())).autoDetected(true).build();
        List<RunConfiguration> detected = List.of(autoBackend, autoFrontend, autoCompound);

        RunConfiguration customOverride = RunConfiguration.builder().id(autoBackend.id()).name("Spring Boot (Dev)")
            .kind(RunConfiguration.KIND_SPRING_BOOT).command("./mvnw spring-boot:run -Dspring-boot.run.profiles=dev")
            .env(Map.of("SPRING_PROFILES_ACTIVE", "dev")).beforeLaunchCommand("./mvnw compile").build();
        RunConfiguration extraCustom = RunConfiguration.builder().id("custom:smoke").name("Smoke Script")
            .kind(RunConfiguration.KIND_SHELL).command("echo ok").build();

        store.save(workspace, customOverride);
        store.save(workspace, extraCustom);

        Path storeFile = workspace.resolve(".pilot/run-configs.json");
        assertTrue(Files.isRegularFile(storeFile));
        try (var files = Files.list(workspace.resolve(".pilot"))) {
            assertTrue(files.noneMatch(path -> path.getFileName().toString().endsWith(".tmp")), "原子写入不应残留临时文件");
        }

        List<RunConfiguration> merged = store.merge(detected, store.loadLenient(workspace));
        assertEquals(4, merged.size());
        assertEquals("Spring Boot (Dev)", merged.get(0).name());
        assertFalse(merged.get(0).autoDetected());
        assertEquals("dev", merged.get(0).env().get("SPRING_PROFILES_ACTIVE"));
        assertEquals("./mvnw compile", merged.get(0).beforeLaunchCommand());

        // 删除自定义配置 -> DELETED
        assertEquals(RunConfigurationStore.DeleteAction.DELETED,
            store.deleteOrHide(workspace, extraCustom.id(), detected, false));
        // 删除覆盖了自动项的配置 -> RESET_TO_AUTO，恢复自动探测默认值
        assertEquals(RunConfigurationStore.DeleteAction.RESET_TO_AUTO,
            store.deleteOrHide(workspace, autoBackend.id(), detected, false));
        List<RunConfiguration> afterReset = store.merge(detected, store.loadLenient(workspace));
        assertEquals("Spring Boot: App", afterReset.get(0).name());
        assertTrue(afterReset.get(0).autoDetected());

        // 删除自动探测项 -> HIDDEN，同时依赖它的自动 Compound 也应被过滤
        assertEquals(RunConfigurationStore.DeleteAction.HIDDEN,
            store.deleteOrHide(workspace, autoFrontend.id(), detected, false));
        List<RunConfiguration> afterHide = store.merge(detected, store.loadLenient(workspace));
        assertEquals(List.of(autoBackend.id()), afterHide.stream().map(RunConfiguration::id).toList());

        // 重新保存被隐藏的 ID 会自动解除隐藏
        store.save(workspace, autoFrontend.withAutoDetected(false));
        assertEquals(3, store.merge(detected, store.loadLenient(workspace)).size());

        // 不存在的配置返回 NOT_FOUND
        assertEquals(RunConfigurationStore.DeleteAction.NOT_FOUND,
            store.deleteOrHide(workspace, "missing-id", detected, false));

        store.reset(workspace);
        assertEquals(3, store.merge(detected, store.loadLenient(workspace)).size());
        assertTrue(store.loadLenient(workspace).configs().isEmpty());
    }

    @Test
    void neverLogsSensitiveEnvValuesAndHandlesCorruptFileSafely() throws Exception {
        Path workspace = Files.createDirectories(temp.resolve("secret-repo"));
        String secretValue = "sk-pilot-never-log-this-secret-987654";

        Logger logger = (Logger)LoggerFactory.getLogger(RunConfigurationStore.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            RunConfiguration saved = store.save(workspace,
                RunConfiguration.builder().id("custom:secret-run").name("With Secret").kind(RunConfiguration.KIND_SHELL)
                    .command("echo done")
                    .env(Map.of("OPENAI_API_KEY", secretValue, "DB_PASSWORD", "top-secret-db-pass")).build());
            assertFalse(saved.toString().contains(secretValue), "toString() 绝不能暴露敏感环境变量明文");
            assertFalse(saved.toString().contains("top-secret-db-pass"), "toString() 绝不能暴露密码明文");
            assertTrue(saved.toString().contains("OPENAI_API_KEY"));
            for (ILoggingEvent event : appender.list) {
                String message = event.getFormattedMessage();
                assertFalse(message.contains(secretValue), "日志绝不能包含敏感环境变量明文：" + message);
                assertFalse(message.contains("top-secret-db-pass"), "日志绝不能包含密码明文：" + message);
            }
        } finally {
            logger.detachAppender(appender);
        }

        // 文件损坏时：lenient 读取降级为空状态，但写入拒绝覆盖以免静默丢失用户配置
        Files.writeString(workspace.resolve(".pilot/run-configs.json"), "{ invalid json");
        assertTrue(store.loadLenient(workspace).configs().isEmpty());
        assertThrows(IllegalStateException.class, () -> store.save(workspace,
            RunConfiguration.builder().id("custom:new").name("New").command("echo 1").build()));
    }

    @Test
    void rejectsSymlinkEscapeForPilotDirectory() throws Exception {
        Path workspace = Files.createDirectories(temp.resolve("symlink-repo"));
        Path outside = Files.createDirectories(temp.resolve("outside"));
        try {
            Files.createSymbolicLink(workspace.resolve(".pilot"), outside);
        } catch (UnsupportedOperationException | IOException error) {
            // Windows 无开发者模式可能禁止建符号链接，跳过此用例的符号链接创建分支
            return;
        }
        assertThrows(WorkspaceViolationException.class, () -> store.loadLenient(workspace));
        assertThrows(WorkspaceViolationException.class,
            () -> store.save(workspace, RunConfiguration.builder().id("custom:a").name("A").command("echo a").build()));
    }

    @Test
    void handlesConcurrentSavesWithoutLosingEntries() throws Exception {
        Path workspace = Files.createDirectories(temp.resolve("concurrent-repo"));
        int workers = 8;
        try (ExecutorService pool = Executors.newFixedThreadPool(workers)) {
            List<Callable<Void>> tasks = new ArrayList<>();
            for (int i = 0; i < workers; i++) {
                int index = i;
                tasks.add(() -> {
                    store.save(workspace, RunConfiguration.builder().id("custom:job-" + index).name("Job " + index)
                        .kind(RunConfiguration.KIND_SHELL).command("echo " + index).build());
                    return null;
                });
            }
            for (Future<Void> future : pool.invokeAll(tasks)) {
                future.get();
            }
        }
        assertEquals(workers, store.loadLenient(workspace).configs().size());
    }
}
