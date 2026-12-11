package com.pilot.server.session;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import com.pilot.core.permission.PermissionMode;
import com.pilot.core.project.Project;
import com.pilot.core.session.SessionService;
import com.pilot.core.session.model.Session;
import com.pilot.server.config.AgentProperties;
import com.pilot.server.permission.EffectivePermissionResolver;
import com.pilot.server.permission.PermissionSettings;
import com.pilot.server.permission.SessionPermissionMemory;
import com.pilot.server.store.EventCodec;
import com.pilot.server.store.InMemorySettingsStore;
import com.pilot.server.store.JdbcProjectRepository;
import com.pilot.server.store.JdbcSessionRepository;
import com.pilot.server.store.PilotDataDir;
import com.pilot.server.store.SqliteStore;

import tools.jackson.databind.ObjectMapper;

class ScratchSessionServiceTest {
    @TempDir
    Path tempDir;

    private SqliteStore sqliteStore;
    private SessionService sessions;
    private JdbcProjectRepository projects;
    private PilotDataDir dataDir;
    private EffectivePermissionResolver permissions;
    private ScratchSessionService service;
    private ScratchSessionController controller;

    @BeforeEach
    void setUp() {
        Path dataRoot = tempDir.resolve("pilot-data");
        dataDir = new PilotDataDir(dataRoot.toString());
        sqliteStore = new SqliteStore(dataDir.file("pilot.db"));
        JdbcSessionRepository sessionRepo = new JdbcSessionRepository(sqliteStore, new EventCodec(new ObjectMapper()));
        Clock fixedClock = Clock.fixed(Instant.parse("2026-12-11T08:00:00Z"), ZoneOffset.UTC);
        sessions = new SessionService(fixedClock, sessionRepo);
        projects = new JdbcProjectRepository(sqliteStore);
        AgentProperties props =
            new AgentProperties(tempDir.toString(), PermissionMode.AUTO, 120, 3, 5, 300, 4, 120_000, true);
        PermissionSettings globalPerm = new PermissionSettings(props, new InMemorySettingsStore());
        permissions = new EffectivePermissionResolver(globalPerm, projects, sessions, new SessionPermissionMemory());
        service = new ScratchSessionService(sessions, projects, dataDir, permissions, fixedClock);
        service.setSqliteStore(sqliteStore);
        controller = new ScratchSessionController(service);
    }

    @AfterEach
    void tearDown() {
        if (sessions != null) {
            sessions.close();
        }
        if (sqliteStore != null) {
            sqliteStore.close();
        }
    }

    @Test
    void createAllocatesScratchDirectoryMarksScratchAndTightensPermissions() {
        // 全局默认是 AUTO，随手会话必须收紧为 ASK
        ScratchSessionService.CreatedScratchSession created = controller.create(null);
        assertTrue(created.scratch());
        assertEquals("ASK", created.permissionMode());
        assertEquals("随手会话", created.title());

        Path workspace = Path.of(created.workspace());
        assertTrue(Files.isDirectory(workspace));
        assertTrue(workspace.startsWith(service.scratchRoot()));

        Session stored = sessions.find(created.sessionId()).orElseThrow();
        assertTrue(stored.scratch());
        assertNull(stored.projectId());
        assertEquals(workspace.toString(), stored.workspace());
        assertEquals(PermissionMode.ASK, permissions.resolveMode(created.sessionId()));

        // 允许显式要求更严格的 READ_ONLY
        ScratchSessionService.CreatedScratchSession readOnly =
            controller.create(new ScratchSessionController.CreateScratchRequest("只读草稿", "READ_ONLY"));
        assertEquals("只读草稿", readOnly.title());
        assertEquals("READ_ONLY", readOnly.permissionMode());
        assertEquals(PermissionMode.READ_ONLY, permissions.resolveMode(readOnly.sessionId()));

        // 拒绝以 AUTO 或 AUTO_EDIT 创建
        ResponseStatusException autoError = assertThrows(ResponseStatusException.class,
            () -> controller.create(new ScratchSessionController.CreateScratchRequest("越权", "AUTO")));
        assertEquals(HttpStatus.BAD_REQUEST, autoError.getStatusCode());

        ResponseStatusException autoEditError =
            assertThrows(ResponseStatusException.class, () -> service.create("越权2", "AUTO_EDIT"));
        assertEquals(HttpStatus.BAD_REQUEST, autoEditError.getStatusCode());
    }

    @Test
    void listFilesReturnsRelativePathsExcludingHiddenSystemDirsAndSymlinks() throws IOException {
        ScratchSessionService.CreatedScratchSession created = service.create("文档草稿", null);
        Path ws = Path.of(created.workspace());
        Files.writeString(ws.resolve("README.md"), "# Draft", StandardCharsets.UTF_8);
        Files.createDirectories(ws.resolve("notes/sub"));
        Files.writeString(ws.resolve("notes/sub/plan.txt"), "hello world", StandardCharsets.UTF_8);
        Files.createDirectories(ws.resolve(".pilot"));
        Files.writeString(ws.resolve(".pilot/internal.json"), "{}", StandardCharsets.UTF_8);
        Files.createDirectories(ws.resolve(".git"));
        Files.writeString(ws.resolve(".git/HEAD"), "ref: refs/heads/main", StandardCharsets.UTF_8);

        Path externalSecret = tempDir.resolve("secret.txt");
        Files.writeString(externalSecret, "top-secret", StandardCharsets.UTF_8);
        tryCreateSymbolicLink(ws.resolve("leak.txt"), externalSecret);

        List<ScratchSessionService.ScratchFileEntry> files = controller.listFiles(created.sessionId());
        assertEquals(List.of("README.md", "notes/sub/plan.txt"),
            files.stream().map(ScratchSessionService.ScratchFileEntry::relativePath).toList());
        assertEquals(7L, files.get(0).sizeBytes());
        assertNotNull(files.get(0).updatedAt());

        // 非随手会话禁止调用随手文件列表
        Session normal = sessions.createSession("普通会话", tempDir.toString());
        ResponseStatusException nonScratchError =
            assertThrows(ResponseStatusException.class, () -> service.listFiles(normal.id()));
        assertEquals(HttpStatus.BAD_REQUEST, nonScratchError.getStatusCode());
    }

    @Test
    void exportCopiesFilesPreservingStructureAndOptionallyDeletesScratchDir() throws IOException {
        ScratchSessionService.CreatedScratchSession created = service.create("导出测试", null);
        Path ws = Path.of(created.workspace());
        Files.writeString(ws.resolve("index.md"), "root-doc", StandardCharsets.UTF_8);
        Files.createDirectories(ws.resolve("assets/docs"));
        Files.writeString(ws.resolve("assets/docs/spec.md"), "nested-doc", StandardCharsets.UTF_8);
        Files.createDirectories(ws.resolve(".pilot"));
        Files.writeString(ws.resolve(".pilot/meta.json"), "ignore", StandardCharsets.UTF_8);

        Path targetDir = tempDir.resolve("exported-docs");
        ScratchSessionService.ExportResult result = controller.export(created.sessionId(),
            new ScratchSessionController.ExportScratchRequest(targetDir.toString(), false, null, false));
        assertEquals(2, result.copiedFiles());
        assertFalse(result.convertedToProject());
        assertNull(result.projectId());
        assertFalse(result.scratchDeleted());
        assertEquals("root-doc", Files.readString(targetDir.resolve("index.md"), StandardCharsets.UTF_8));
        assertEquals("nested-doc", Files.readString(targetDir.resolve("assets/docs/spec.md"), StandardCharsets.UTF_8));
        assertFalse(Files.exists(targetDir.resolve(".pilot")));
        assertTrue(Files.exists(ws));

        // 开启 deleteScratchAfter 后清理原随手目录
        Path targetDir2 = tempDir.resolve("exported-docs-2");
        ScratchSessionService.ExportResult cleaned =
            service.export(created.sessionId(), targetDir2.toString(), false, null, true);
        assertTrue(cleaned.scratchDeleted());
        assertFalse(Files.exists(ws));
        assertTrue(Files.exists(targetDir2.resolve("index.md")));
    }

    @Test
    void exportCanConvertScratchSessionToFormalProject() throws IOException {
        ScratchSessionService.CreatedScratchSession created = service.create("研究笔记", null);
        Path ws = Path.of(created.workspace());
        Files.writeString(ws.resolve("summary.md"), "研究结论", StandardCharsets.UTF_8);

        Path targetDir = tempDir.resolve("research-project");
        ScratchSessionService.ExportResult result = controller.export(created.sessionId(),
            new ScratchSessionController.ExportScratchRequest(targetDir.toString(), true, "调研项目", true));

        assertTrue(result.convertedToProject());
        assertNotNull(result.projectId());
        assertEquals("调研项目", result.projectName());
        assertTrue(result.scratchDeleted());
        assertFalse(Files.exists(ws));
        assertEquals("研究结论", Files.readString(targetDir.resolve("summary.md"), StandardCharsets.UTF_8));

        Project project = projects.find(result.projectId()).orElseThrow();
        assertEquals("调研项目", project.name());
        assertEquals(List.of(targetDir.toRealPath().toString()), project.folders());

        Session converted = sessions.find(created.sessionId()).orElseThrow();
        assertFalse(converted.scratch());
        assertEquals(project.id(), converted.projectId());
        assertEquals(targetDir.toRealPath().toString(), converted.workspace());
        assertTrue(sessions.listByProject(project.id()).stream().anyMatch(s -> s.id().equals(created.sessionId())));
    }

    @Test
    void exportRejectsRelativePathsTraversalTargetsInsideScratchRootAndSymlinks() throws IOException {
        ScratchSessionService.CreatedScratchSession created = service.create("安全边界", null);
        Path ws = Path.of(created.workspace());
        Files.writeString(ws.resolve("a.txt"), "safe", StandardCharsets.UTF_8);

        // 1. 相对路径拒绝
        assertBadRequest(() -> service.export(created.sessionId(), "relative/out", false, null, false));

        // 2. 包含 .. 的路径穿越拒绝
        String traversal = tempDir.toAbsolutePath() + "/safe/../escaped";
        assertBadRequest(() -> service.export(created.sessionId(), traversal, false, null, false));

        // 3. 位于 scratchRoot 内部或等于 scratchRoot 的目标目录拒绝
        assertBadRequest(
            () -> service.export(created.sessionId(), service.scratchRoot().toString(), false, null, false));
        assertBadRequest(() -> service.export(created.sessionId(), ws.resolve("sub").toString(), false, null, false));

        // 4. 目标本身为指向 scratchRoot 的符号链接拒绝（平台允许建符号链接时校验）
        Path symlinkTarget = tempDir.resolve("symlink-to-scratch");
        if (tryCreateSymbolicLink(symlinkTarget, service.scratchRoot())) {
            assertBadRequest(() -> service.export(created.sessionId(), symlinkTarget.toString(), false, null, false));
            assertBadRequest(() -> service.export(created.sessionId(), symlinkTarget.resolve("child").toString(), false,
                null, false));
        }

        // 5. 随手目录内的符号链接不会把外部敏感文件复制到导出目录
        Path secret = tempDir.resolve("host-secret.txt");
        Files.writeString(secret, "do-not-export", StandardCharsets.UTF_8);
        tryCreateSymbolicLink(ws.resolve("secret-link.txt"), secret);
        Path safeTarget = tempDir.resolve("safe-export");
        ScratchSessionService.ExportResult result =
            service.export(created.sessionId(), safeTarget.toString(), false, null, false);
        assertEquals(1, result.copiedFiles());
        assertTrue(Files.exists(safeTarget.resolve("a.txt")));
        assertFalse(Files.exists(safeTarget.resolve("secret-link.txt")));
    }

    @Test
    void deleteRemovesScratchDirectorySessionAndPermissionOverride() throws IOException {
        ScratchSessionService.CreatedScratchSession created = service.create("待清理草稿", "READ_ONLY");
        Path ws = Path.of(created.workspace());
        Files.writeString(ws.resolve("draft.txt"), "temp", StandardCharsets.UTF_8);
        assertTrue(Files.isDirectory(ws));
        assertEquals(PermissionMode.READ_ONLY, permissions.resolveMode(created.sessionId()));

        var response = controller.delete(created.sessionId());
        assertEquals(HttpStatus.NO_CONTENT, response.getStatusCode());
        assertTrue(sessions.find(created.sessionId()).isEmpty());
        assertFalse(Files.exists(ws));
        assertTrue(permissions.sessionOverride(created.sessionId()).isEmpty());

        // 再次删除返回 404
        ResponseStatusException missing =
            assertThrows(ResponseStatusException.class, () -> controller.delete(created.sessionId()));
        assertEquals(HttpStatus.NOT_FOUND, missing.getStatusCode());
    }

    private static void assertBadRequest(Runnable action) {
        ResponseStatusException ex = assertThrows(ResponseStatusException.class, action::run);
        assertEquals(HttpStatus.BAD_REQUEST, ex.getStatusCode());
    }

    private static boolean tryCreateSymbolicLink(Path link, Path target) {
        try {
            Files.createSymbolicLink(link, target);
            return true;
        } catch (IOException | UnsupportedOperationException e) {
            // 部分 Windows 环境无符号链接创建权限时跳过符号链接子用例
            return false;
        }
    }
}
