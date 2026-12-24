package com.pilot.server.session;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import com.pilot.core.session.SessionService;
import com.pilot.core.tool.office.DocumentRenderer;
import com.pilot.core.util.ImageFiles;
import com.pilot.kit.util.Checks;
import com.pilot.server.attachment.AttachmentReferences;
import com.pilot.server.session.lookup.SessionLookup;

/**
 * 会话上传附件的读取与纯文本预览接口。
 */
@RestController
@RequestMapping("/api/sessions")
public class SessionAttachmentController {

    private static final int MAX_PREVIEW_TEXT_CHARS = 250_000; // 纯文本预览最大返回字符数
    private static final Pattern UUID_PREFIX = Pattern.compile("^[a-fA-F0-9-]{36}-"); // 附件落盘名前缀 UUID
    private static final Pattern UNSAFE_FILENAME_CHARS = Pattern.compile("[\\\\/\\r\\n\\p{Cntrl}]"); // 非法下载文件名字符

    private final SessionService sessions; // 会话存在性查询服务
    private final AttachmentReferences attachmentReferences; // 会话附件路径解析与归属校验器

    public SessionAttachmentController(SessionService sessions, AttachmentReferences attachmentReferences) {
        this.sessions = Checks.isNotNull(sessions, "sessions 不能为空");
        this.attachmentReferences = Checks.isNotNull(attachmentReferences, "attachmentReferences 不能为空");
    }

    /** 取回当前会话上传的附件；图片内嵌展示，其余二进制文件以 attachment disposition 下载。 */
    @GetMapping("/{id}/attachments/{file}")
    public ResponseEntity<Resource> attachment(@PathVariable String id, @PathVariable String file,
        @RequestParam(name = "name", required = false) String originalName) {
        SessionLookup.require(sessions, id);
        Path path;
        try {
            // 先核对这个会话实际引用了哪个文件，不能直接按请求里的文件名去读。
            path = attachmentReferences.resolve(id, file);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "附件不存在");
        }
        MediaType type = resolveImageMediaType(path, file);
        ResponseEntity.BodyBuilder response = ResponseEntity.ok().header("X-Content-Type-Options", "nosniff")
            .header("Cache-Control", "private, max-age=86400");
        // 图片允许浏览器直接显示，其他内容一律按附件下载。
        if (type != null) {
            return response.contentType(type).body(new FileSystemResource(path));
        }
        String downloadName = safeDownloadName(originalName, path.getFileName().toString());
        return response.contentType(MediaType.APPLICATION_OCTET_STREAM)
            .header(HttpHeaders.CONTENT_DISPOSITION,
                ContentDisposition.attachment().filename(downloadName, StandardCharsets.UTF_8).build().toString())
            .body(new FileSystemResource(path));
    }

    /** Office 附件的纯文本读回；不还原版式，也不执行附件中的 HTML/脚本。 */
    @GetMapping("/{id}/attachments/{file}/preview-text")
    public ResponseEntity<?> attachmentPreviewText(@PathVariable String id, @PathVariable String file) {
        SessionLookup.require(sessions, id);
        try {
            // 预览和下载走相同的会话引用检查，之后再判断格式能否提取文字。
            Path path = attachmentReferences.resolve(id, file);
            Checks.isTrue(DocumentRenderer.isRenderable(path.getFileName().toString()),
                () -> new IllegalArgumentException("不支持此附件的内容预览"));
            String text = DocumentRenderer.inspect(path);
            // 截断时让用户知道后面还有内容，避免把预览当成全文。
            if (text.length() > MAX_PREVIEW_TEXT_CHARS) {
                text = text.substring(0, MAX_PREVIEW_TEXT_CHARS) + "\n…内容过长，已截断";
            }
            return ResponseEntity.ok(Map.of("text", text));
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, e.getMessage());
        } catch (IOException e) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "附件内容无法读取", e);
        }
    }

    /** 图片格式优先看文件内容，识别不出时再按常见后缀判断。 */
    private static MediaType resolveImageMediaType(Path path, String file) {
        String sniffed = sniffImageMime(path);
        if (sniffed != null) {
            return MediaType.parseMediaType(sniffed);
        }
        // 只给列出的图片格式指定预览类型，其他后缀交回下载流程。
        String lower = file.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".png")) {
            return MediaType.IMAGE_PNG;
        }
        if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) {
            return MediaType.IMAGE_JPEG;
        }
        if (lower.endsWith(".gif")) {
            return MediaType.IMAGE_GIF;
        }
        if (lower.endsWith(".webp")) {
            return MediaType.parseMediaType("image/webp");
        }
        return null;
    }

    /** 按文件开头的内容判断能否作为图片显示，不能只凭上传时的扩展名。 */
    private static String sniffImageMime(Path path) {
        try (InputStream in = Files.newInputStream(path)) {
            return ImageFiles.sniffSupportedImageMime(in.readNBytes(16));
        } catch (IOException ignored) {
            return null;
        }
    }

    /** 下载时优先还原原文件名，旧附件只有存储名时去掉开头的随机编号。 */
    private static String safeDownloadName(String originalName, String storedName) {
        String name = originalName == null || originalName.isBlank()
            ? UUID_PREFIX.matcher(storedName).replaceFirst("") : originalName;
        String safe = UNSAFE_FILENAME_CHARS.matcher(name).replaceAll("_").strip();
        return safe.isBlank() ? "attachment" : safe;
    }
}
