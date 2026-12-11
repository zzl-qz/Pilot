package com.pilot.server.browser;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import com.pilot.core.browser.BrowserHandoffBroker;
import com.pilot.core.session.SessionService;
import com.pilot.core.session.model.Session;

import tools.jackson.databind.ObjectMapper;

/** {@link BrowserProfileService} 与 {@link BrowserHumanAndProfileController} 多账号隔离档案、安全校验与 Handoff 一步续跑测试。 */
class BrowserProfileAndHumanTest {
    @TempDir
    Path tempDir;

    private ObjectMapper mapper;
    private BrowserProfileService service;
    private SessionService sessions;
    private BrowserControlService browser;
    private BrowserHandoffBroker handoffs;
    private BrowserHumanAndProfileController controller;

    @BeforeEach
    void setUp() {
        mapper = new ObjectMapper();
        service = new BrowserProfileService(tempDir, mapper);
        sessions = mock(SessionService.class);
        browser = mock(BrowserControlService.class);
        handoffs = new BrowserHandoffBroker();
        when(sessions.find("s1")).thenReturn(Optional.of(mock(Session.class)));
        controller = new BrowserHumanAndProfileController(sessions, browser, service, handoffs);
    }

    @Test
    void profileCrudPersistsAcrossRestartsAndDetectsStorageState() throws Exception {
        BrowserProfileService.ProfileCatalog initial = service.catalog();
        assertEquals("default", initial.activeProfileId());
        assertEquals(1, initial.profiles().size());
        assertEquals("default", initial.profiles().getFirst().id());

        BrowserProfileService.BrowserProfile work =
            service.createProfile("work", "公司账号", List.of("https://github.com/org", "linear.app"));
        assertEquals("work", work.id());
        assertEquals("公司账号", work.label());
        assertFalse(work.hasStorageState());
        assertTrue(Files.isDirectory(tempDir.resolve("profiles").resolve("work")));

        Files.writeString(service.storageStatePath("work"), "{\"cookies\":[],\"origins\":[]}");
        service.setActiveProfile("work");

        // 重启后从 profiles.json 完整恢复，并探测 storage-state.json 状态
        BrowserProfileService reloaded = new BrowserProfileService(tempDir, mapper);
        BrowserProfileService.ProfileCatalog restored = reloaded.catalog();
        assertEquals("work", restored.activeProfileId());
        assertEquals(2, restored.profiles().size());
        assertEquals("work", restored.siteBindings().get("github.com"));
        assertEquals("work", restored.siteBindings().get("linear.app"));
        assertTrue(restored.profiles().stream().filter(p -> "work".equals(p.id())).findFirst().orElseThrow()
            .hasStorageState());
    }

    @Test
    void rejectsPathTraversalInvalidProfileIdsAndDeletingDefault() {
        for (String bad : List.of("../escape", "a/b", "a\\b", "WorkUpper", "has space", "", "-leading",
            "a".repeat(33))) {
            assertThrows(IllegalArgumentException.class, () -> service.createProfile(bad, "bad", List.of()));
            assertThrows(IllegalArgumentException.class, () -> service.profileDirectory(bad));
            ResponseStatusException ex = assertThrows(ResponseStatusException.class,
                () -> controller.createProfile(Map.of("id", bad, "label", "bad")));
            assertEquals(HttpStatus.BAD_REQUEST, ex.getStatusCode());
        }
        assertThrows(IllegalArgumentException.class, () -> service.deleteProfile("default"));
        ResponseStatusException delDefault =
            assertThrows(ResponseStatusException.class, () -> controller.deleteProfile("default"));
        assertEquals(HttpStatus.BAD_REQUEST, delDefault.getStatusCode());

        service.createProfile("personal", "个人", List.of());
        assertThrows(IllegalArgumentException.class, () -> service.createProfile("personal", "重复", List.of()));

        ResponseStatusException missing =
            assertThrows(ResponseStatusException.class, () -> controller.deleteProfile("nonexistent"));
        assertEquals(HttpStatus.NOT_FOUND, missing.getStatusCode());
    }

    @Test
    void bindsSitesResolvesSubdomainAndDeletesOnlyContainedProfileDir() throws Exception {
        service.createProfile("work", "工作", List.of());
        service.bindSite("work", "https://corp.example.com/login");
        assertEquals("work", service.resolveProfileForHost("https://corp.example.com/app"));
        assertEquals("work", service.resolveProfileForHost("https://api.corp.example.com/v1"));
        assertEquals("default", service.resolveProfileForHost("https://other.example.org/"));

        Path workState = service.storageStatePath("work");
        Files.writeString(workState, "{\"cookies\":[]}");
        Path siblingOutsideProfiles = tempDir.resolve("keep-me.txt");
        Files.writeString(siblingOutsideProfiles, "safe");

        service.setActiveProfile("work");
        assertTrue(service.deleteProfile("work"));
        assertFalse(Files.exists(tempDir.resolve("profiles").resolve("work")));
        assertTrue(Files.exists(siblingOutsideProfiles));
        assertEquals("default", service.catalog().activeProfileId());
        assertFalse(service.catalog().siteBindings().containsKey("corp.example.com"));
        assertFalse(service.deleteProfile("work"));
    }

    @Test
    void handlesCertFallbackClearSiteDownloadsAndSaveImage() {
        when(browser.status("s1")).thenReturn(Map.of("available", false, "url", "https://docs.example.com/guide"));
        Map<String, Object> fallback = controller.certInfo("s1");
        assertEquals(true, fallback.get("ok"));
        assertEquals(false, fallback.get("available"));
        assertEquals(false, fallback.get("isSecure"));
        assertEquals("unavailable", fallback.get("state"));

        when(browser.status("s1")).thenReturn(Map.of("available", true, "url", "https://docs.example.com/guide"));
        when(browser.userAction(eq("s1"), eq(""), eq("cert_info"), anyMap())).thenReturn(Map.of("ok", true, "text",
            "{\"ok\":true,\"isSecure\":true,\"state\":\"secure\",\"subjectName\":\"docs.example.com\",\"issuer\":\"R11\",\"protocol\":\"TLS 1.3\"}"));
        Map<String, Object> cert = controller.certInfo("s1");
        assertEquals(true, cert.get("isSecure"));
        assertEquals("docs.example.com", cert.get("subjectName"));
        assertEquals("TLS 1.3", cert.get("protocol"));

        // 按站点清数据：拒绝 file://，放行合法 origin
        assertEquals(false, controller.clearSiteData("s1", Map.of("origin", "file:///etc/passwd")).get("ok"));
        when(browser.userAction(eq("s1"), eq(""), eq("clear_site_data"),
            eq(Map.of("origin", "https://docs.example.com"))))
            .thenReturn(Map.of("ok", true, "text",
                "{\"ok\":true,\"origin\":\"https://docs.example.com\",\"cleared\":[\"cookies\"]}"));
        Map<String, Object> cleared = controller.clearSiteData("s1", Map.of("origin", "https://docs.example.com/page"));
        assertEquals(true, cleared.get("ok"));
        assertEquals("https://docs.example.com", cleared.get("origin"));

        // 图片保存：拒绝 file://，成功时同步记入下载抽屉
        assertEquals(false, controller.saveImage("s1", Map.of("imageUrl", "file:///tmp/a.png")).get("ok"));
        when(browser.userAction(eq("s1"), eq(""), eq("save_image"), anyMap())).thenReturn(Map.of("ok", true, "text",
            "{\"ok\":true,\"path\":\"/tmp/hero.png\",\"filename\":\"hero.png\",\"bytes\":1024,\"mime\":\"image/png\"}"));
        Map<String, Object> saved = controller.saveImage("s1", Map.of("imageUrl", "https://docs.example.com/hero.png"));
        assertEquals(true, saved.get("ok"));
        assertEquals("hero.png", saved.get("filename"));

        when(browser.userAction(eq("s1"), eq(""), eq("list_downloads"), anyMap())).thenReturn(Map.of("ok", true, "text",
            "{\"ok\":true,\"downloads\":[{\"id\":\"dl-1\",\"filename\":\"spec.pdf\",\"bytes\":2048,\"securityStatus\":\"allowed\"}]}"));
        Map<String, Object> dlRes = controller.listDownloads("s1");
        assertEquals(2, dlRes.get("count"));
    }

    @Test
    void resumeWithProfileExportsStateBindsSiteAndResolvesHandoffInOneStep() throws Exception {
        service.createProfile("work", "工作号", List.of());
        CompletableFuture<BrowserHandoffBroker.Resolution> wait =
            handoffs.request(new BrowserHandoffBroker.PendingHandoff("h-login-1", "s1", "s1", "", "login",
                "请手动完成 SSO 登录", "https://github.com/login", Instant.now(), null), Duration.ofMinutes(5));

        when(browser.status("s1")).thenReturn(Map.of("available", true, "url", "https://github.com/login"));
        when(browser.userAction(eq("s1"), eq("s1"), eq("export_profile_state"), anyMap()))
            .thenReturn(Map.of("ok", true, "text", "{\"ok\":true,\"profileId\":\"work\",\"cookieCount\":3}"));

        Map<String, Object> res = controller.resumeWithProfile("s1", "h-login-1",
            Map.of("profileId", "work", "bindSite", true, "note", "已完成双因素验证"));

        assertEquals(true, res.get("ok"));
        assertEquals(true, res.get("resolved"));
        assertEquals("work", res.get("profileId"));
        assertEquals(true, res.get("stateSaved"));
        assertEquals(true, res.get("siteBound"));
        assertEquals("github.com", res.get("boundHost"));
        assertTrue(wait.isDone());
        BrowserHandoffBroker.Resolution resolution = wait.get();
        assertTrue(resolution.completed());
        assertTrue(resolution.note().contains("work"));
        assertTrue(handoffs.pending("s1").isEmpty());
        assertEquals("work", service.resolveProfileForHost("https://github.com/pulls"));
        verify(browser).userAction(eq("s1"), eq("s1"), eq("export_profile_state"),
            eq(Map.of("profileId", "work", "browserHome", tempDir.toAbsolutePath().normalize().toString())));
    }
}
