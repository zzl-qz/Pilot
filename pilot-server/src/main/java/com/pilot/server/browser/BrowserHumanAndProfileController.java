package com.pilot.server.browser;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import com.pilot.core.browser.BrowserHandoffBroker;
import com.pilot.core.session.SessionService;
import com.pilot.kit.util.Checks;
import com.pilot.server.session.lookup.SessionLookup;

/**
 * 人用侧栏浏览器增强与多账号隔离 Profile API（证书详情、按站点清数据、下载抽屉、图片保存、Handoff 一步续跑）。
 */
@RestController
@RequestMapping("/api")
public class BrowserHumanAndProfileController {

    private final SessionService sessions; // 会话存在性校验服务
    private final BrowserControlService browser; // 浏览器实时控制服务
    private final BrowserProfileService profiles; // 多账号隔离档案与下载服务
    private final BrowserHandoffBroker handoffs; // 接管等待与唤醒协议中介

    public BrowserHumanAndProfileController(SessionService sessions, BrowserControlService browser,
        BrowserProfileService profiles, BrowserHandoffBroker handoffs) {
        this.sessions = Checks.isNotNull(sessions, "SessionService 不能为空");
        this.browser = Checks.isNotNull(browser, "BrowserControlService 不能为空");
        this.profiles = Checks.isNotNull(profiles, "BrowserProfileService 不能为空");
        this.handoffs = handoffs;
    }

    /** 列出全部浏览器多账号档案与站点绑定清单 */
    @GetMapping("/browser/profiles")
    public Map<String, Object> listProfiles() {
        return catalogResponse(Map.of());
    }

    /** 创建新的浏览器隔离账号档案 */
    @PostMapping("/browser/profiles")
    public Map<String, Object> createProfile(@RequestBody(required = false) Map<String, Object> body) {
        Checks.isNotNull(body, () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "请求体不能为空"));
        List<String> sites = body.get("sites") instanceof List<?> list
            ? list.stream().map(BrowserHumanAndProfileController::str).filter(s -> !s.isEmpty()).toList() : List.of();
        return withProfileErrors(() -> catalogResponse(
            Map.of("ok", true, "profile", profiles.createProfile(str(body.get("id")), str(body.get("label")), sites))));
    }

    /** 将指定站点域名绑定到对应账号档案 */
    @PutMapping("/browser/profiles/{profileId}/bind-site")
    public Map<String, Object> bindSite(@PathVariable String profileId,
        @RequestBody(required = false) Map<String, Object> body) {
        Checks.isNotNull(body, () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "请求体不能为空"));
        String host = BrowserProfileService.normalizeHost(str(body.get("host")));
        return withProfileErrors(() -> Map.of("ok", true, "profileId", profileId.strip(), "host", host, "siteBindings",
            profiles.bindSite(profileId, host)));
    }

    /** 删除指定非默认账号档案 */
    @DeleteMapping("/browser/profiles/{profileId}")
    public Map<String, Object> deleteProfile(@PathVariable String profileId) {
        return withProfileErrors(() -> {
            Checks.isTrue(profiles.deleteProfile(profileId),
                () -> new ResponseStatusException(HttpStatus.NOT_FOUND, "找不到账号档案：" + profileId));
            return catalogResponse(Map.of("ok", true, "deleted", profileId.strip()));
        });
    }

    /** 查询当前页面的 TLS 证书详情，浏览器未激活时返回降级占位 */
    @GetMapping("/sessions/{id}/browser/cert")
    public Map<String, Object> certInfo(@PathVariable String id) {
        SessionLookup.require(sessions, id);
        Map<String, Object> status = browser.status(id);
        Map<String, Object> parsed = Boolean.TRUE.equals(status.get("available"))
            ? unwrapReply(browser.userAction(id, "", "cert_info", Map.of())) : Map.of();
        if (!Boolean.TRUE.equals(parsed.get("ok")) || !parsed.containsKey("isSecure")) {
            return unavailableCert(str(status.get("url")));
        }
        Map<String, Object> out = new LinkedHashMap<>(parsed);
        out.put("available", true);
        return out;
    }

    /** 清理指定 http(s) 站点 origin 的浏览器缓存与 Cookie 数据 */
    @PostMapping("/sessions/{id}/browser/clear-site-data")
    public Map<String, Object> clearSiteData(@PathVariable String id,
        @RequestBody(required = false) Map<String, Object> body) {
        SessionLookup.require(sessions, id);
        String origin = BrowserProfileService.normalizeHttpOrigin(body == null ? "" : str(body.get("origin")));
        return origin.isEmpty() ? Map.of("ok", false, "error", "请提供有效的 http(s) 站点 origin")
            : unwrapReply(browser.userAction(id, "", "clear_site_data", Map.of("origin", origin)));
    }

    /** 获取会话下载抽屉列表，并合并 sidecar 实时下载记录 */
    @GetMapping("/sessions/{id}/browser/downloads")
    public Map<String, Object> listDownloads(@PathVariable String id) {
        SessionLookup.require(sessions, id);
        List<BrowserProfileService.DownloadRecord> items = mergeLiveDownloads(id, profiles.listDownloads(id));
        return Map.of("ok", true, "downloads", items, "count", items.size());
    }

    /** 浏览器没启动或没拿到最新下载列表时，仍然能查到之前的记录。 */
    private List<BrowserProfileService.DownloadRecord> mergeLiveDownloads(String id,
        List<BrowserProfileService.DownloadRecord> items) {
        if (!Boolean.TRUE.equals(browser.status(id).get("available"))) return items;
        Map<String, Object> reply = browser.userAction(id, "", "list_downloads", Map.of());
        if (!Boolean.TRUE.equals(reply.get("ok"))) return items;
        return profiles.mergeSidecarDownloadsJson(id, str(reply.get("text")));
    }

    /** 安全保存页面 http(s) 图片到会话下载目录并记入下载抽屉 */
    @PostMapping("/sessions/{id}/browser/save-image")
    public Map<String, Object> saveImage(@PathVariable String id,
        @RequestBody(required = false) Map<String, Object> body) {
        SessionLookup.require(sessions, id);
        String imageUrl = body == null ? "" : str(body.get("imageUrl"));
        if (BrowserProfileService.normalizeHttpOrigin(imageUrl).isEmpty()) {
            return Map.of("ok", false, "error", "仅支持保存有效的 http(s) 图片地址");
        }
        // 让浏览器把图片存到当前会话的下载目录，避免不同会话串文件。
        Map<String,
            Object> res = unwrapReply(browser.userAction(id, "", "save_image",
                Map.of("imageUrl", imageUrl, "browserHome", profiles.browserHomeDirectory().toString(), "downloadsDir",
                    profiles.sessionDownloadsDir(id).toString())));
        // 浏览器确认保存成功后，再把这张图片列为已完成的下载。
        if (!Boolean.TRUE.equals(res.get("ok"))) return res;
        long bytes = res.get("bytes") instanceof Number n ? n.longValue() : 0L;
        profiles.recordDownload(id,
            new BrowserProfileService.DownloadRecord("img-" + Instant.now().toEpochMilli(),
                str(res.get("filename")), imageUrl, str(res.get("path")), bytes, str(res.get("mime")), "completed",
                "allowed", "图片安全校验通过", Instant.now().toString()));
        return res;
    }

    /** 一步完成人工接管：可选导出账号登录态、绑定站点并唤醒等待中的浏览器任务 */
    @PostMapping("/sessions/{id}/browser/handoffs/{handoffId}/resume-with-profile")
    public Map<String, Object> resumeWithProfile(@PathVariable String id, @PathVariable String handoffId,
        @RequestBody(required = false) Map<String, Object> body) {
        SessionLookup.require(sessions, id);
        String rawProfile = body == null ? "" : str(body.get("profileId"));
        List<BrowserHandoffBroker.PendingHandoff> pending = handoffs == null ? List.of() : handoffs.pending(id);
        // 前端可能传接管请求号，也可能传浏览器会话号，没匹配上就取第一个待处理项。
        BrowserHandoffBroker.PendingHandoff matched = pending.stream()
            .filter(item -> handoffId.equals(item.handoffId()) || handoffId.equals(item.browserSessionId())).findFirst()
            .orElse(pending.isEmpty() ? null : pending.getFirst());
        String target = matched != null ? matched.browserSessionId() : id;

        // 趁自动操作还没恢复，先把用户刚登录好的状态保存下来。
        ProfileResumeOutcome outcome = applyProfileOnResume(id, target, rawProfile, body, matched);

        String userNote = body == null ? "" : str(body.get("note"));
        String note = userNote;
        // 切换到某个账号和成功保存登录状态是两件事，提示里要分开。
        if (!outcome.profileId.isEmpty()) {
            String suffix = (outcome.stateSaved ? "已保存账号档案 " : "使用账号档案 ") + outcome.profileId + " 并继续当前标签";
            note = userNote.isEmpty() ? suffix : userNote + "（" + suffix + "）";
        }
        boolean resolved =
            handoffs == null ? Boolean.TRUE.equals(browser.resumeHandoff(id, target, note).get("resolved"))
                : handoffs.resume(target, note);
        if (!resolved && handoffs != null && target.equals(id)) browser.setPaused(id, false);
        return Map.of("ok", true, "handoffId", handoffId, "resolved", resolved, "profileId", outcome.profileId,
            "stateSaved", outcome.stateSaved, "siteBound", outcome.siteBound, "boundHost", outcome.boundHost,
            "handoffs", handoffs == null ? List.of() : handoffs.pending(id));
    }

    /** 恢复时只处理用户选中的账号，绑定站点还得另外勾选。 */
    private ProfileResumeOutcome applyProfileOnResume(String id, String target, String rawProfile,
        Map<String, Object> body, BrowserHandoffBroker.PendingHandoff matched) {
        ProfileResumeOutcome outcome = new ProfileResumeOutcome();
        if (rawProfile.isEmpty()) return outcome;
        outcome.profileId = withProfileErrors(() -> profiles.requireExistingProfileId(rawProfile));
        // 导出失败也可能已经选中了账号，所以单独记下是否保存成功。
        outcome.stateSaved = Boolean.TRUE.equals(browser
            .userAction(id, target, "export_profile_state",
                Map.of("profileId", outcome.profileId, "browserHome", profiles.browserHomeDirectory().toString()))
            .get("ok"));
        profiles.setActiveProfile(outcome.profileId);
        if (body == null || !Boolean.TRUE.equals(body.get("bindSite"))) return outcome;
        // 优先用用户给的站点，再看接管时的网址，最后才看当前页。
        String boundHost = List
            .of(str(body.get("host")), matched == null ? "" : matched.url(), str(browser.status(id).get("url")))
            .stream().map(BrowserProfileService::normalizeHost).filter(s -> !s.isEmpty()).findFirst()
            .orElse("");
        if (boundHost.isEmpty()) return outcome;
        profiles.bindSite(outcome.profileId, boundHost);
        outcome.siteBound = true;
        outcome.boundHost = boundHost;
        return outcome;
    }

    private static class ProfileResumeOutcome {
        String profileId = "";
        boolean stateSaved;
        boolean siteBound;
        String boundHost = "";
    }

    /** 账号参数有误和找不到账号分别返回 400 和 404。 */
    private static <T> T withProfileErrors(Supplier<T> action) {
        try {
            return action.get();
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage(), e);
        } catch (IllegalStateException e) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, e.getMessage(), e);
        }
    }

    /** 浏览器有时把结果放在文本里，拆不出来就保留原回复。 */
    private Map<String, Object> unwrapReply(Map<String, Object> reply) {
        Map<String, Object> parsed =
            Boolean.TRUE.equals(reply.get("ok")) ? profiles.parseJsonObject(str(reply.get("text"))) : Map.of();
        if (parsed.isEmpty()) {
            return reply;
        }
        parsed.putIfAbsent("ok", true);
        return parsed;
    }

    /** 修改账号后一起返回最新列表、当前选择和站点绑定，省得界面再查一遍。 */
    private Map<String, Object> catalogResponse(Map<String, Object> extra) {
        BrowserProfileService.ProfileCatalog c = profiles.catalog();
        Map<String, Object> out = new LinkedHashMap<>(extra);
        out.putAll(
            Map.of("profiles", c.profiles(), "activeProfileId", c.activeProfileId(), "siteBindings", c.siteBindings()));
        return out;
    }

    /** 浏览器没激活时明确标为无法查询，别让人误以为网站证书有问题。 */
    private static Map<String, Object> unavailableCert(String url) {
        Map<String,
            Object> out = new LinkedHashMap<>(Map.of("ok", true, "available", false, "origin",
                BrowserProfileService.normalizeHttpOrigin(url), "isSecure", false, "state", "unavailable",
                "subjectName", "", "issuer", "", "protocol", "", "cipher", "", "sanList", List.of()));
        out.put("validFrom", null);
        out.put("validTo", null);
        out.put("note", "浏览器当前未激活，打开网页后可查看实时 TLS 证书详情。");
        return out;
    }

    private static String str(Object raw) {
        return raw == null ? "" : String.valueOf(raw).strip();
    }
}
