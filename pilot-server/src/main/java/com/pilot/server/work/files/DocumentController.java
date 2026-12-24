package com.pilot.server.work.files;

import java.nio.file.Files;
import java.util.function.Supplier;

import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.pilot.kit.util.Checks;
import com.pilot.server.api.ApiErrors;

import tools.jackson.databind.JsonNode;

/**
 * 产物工作台接口：支持人直接读写可编辑源、管理历史版本并导出派生产物，不经过模型。
 */
@RestController
@RequestMapping("/api/sessions/{sessionId}/studio")
public class DocumentController {

    private final DocumentService documents; // 可编辑文档与导出服务

    public DocumentController(DocumentService documents) {
        this.documents = Checks.isNotNull(documents, "DocumentService 不能为空");
    }

    @GetMapping("/documents")
    public ResponseEntity<?> list(@PathVariable String sessionId) {
        return respond(() -> documents.list(sessionId));
    }

    @PostMapping("/documents")
    public ResponseEntity<?> create(@PathVariable String sessionId, @RequestBody(required = false) JsonNode body) {
        return respond(() -> documents.create(sessionId, text(body, "title"), text(body, "kind"), text(body, "spec"),
            text(body, "created_by")));
    }

    @PostMapping("/documents/import")
    public ResponseEntity<?> importProduct(@PathVariable String sessionId,
        @RequestBody(required = false) JsonNode body) {
        return respond(() -> documents.importProduct(sessionId, text(body, "product_id"), text(body, "title")));
    }

    @GetMapping("/documents/{id}")
    public ResponseEntity<?> get(@PathVariable String sessionId, @PathVariable String id) {
        return respond(() -> documents.get(sessionId, id));
    }

    /** 提交编辑时带上打开文档时的版本号，别人先保存了就提示刷新。 */
    @PutMapping("/documents/{id}")
    public ResponseEntity<?> update(@PathVariable String sessionId, @PathVariable String id,
        @RequestBody(required = false) JsonNode body) {
        return respond(() -> documents.update(sessionId, id, number(body, "version"), text(body, "title"),
            text(body, "spec"), text(body, "created_by")));
    }

    @GetMapping("/documents/{id}/versions")
    public ResponseEntity<?> versions(@PathVariable String sessionId, @PathVariable String id) {
        return respond(() -> documents.versions(sessionId, id));
    }

    /** version 用来检查期间有没有人改过文档，target_version 指定要恢复哪一版。 */
    @PostMapping("/documents/{id}/rollback")
    public ResponseEntity<?> rollback(@PathVariable String sessionId, @PathVariable String id,
        @RequestBody(required = false) JsonNode body) {
        return respond(() -> documents.rollback(sessionId, id, number(body, "version"), number(body, "target_version"),
            text(body, "created_by")));
    }

    @PostMapping("/documents/{id}/render")
    public ResponseEntity<?> render(@PathVariable String sessionId, @PathVariable String id,
        @RequestBody(required = false) JsonNode body) {
        return respond(() -> documents.render(sessionId, id, body));
    }

    @GetMapping("/documents/{id}/artifacts")
    public ResponseEntity<?> artifacts(@PathVariable String sessionId, @PathVariable String id) {
        return respond(() -> documents.artifacts(sessionId, id));
    }

    /** 按导出时的文件名和格式提供下载，即使源文档后来又改过。 */
    @GetMapping("/documents/{id}/artifacts/{artifactId}/download")
    public ResponseEntity<?> download(@PathVariable String sessionId, @PathVariable String id,
        @PathVariable String artifactId) {
        try {
            DocumentService.Download download = documents.download(sessionId, id, artifactId);
            byte[] bytes = Files.readAllBytes(download.file());
            return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + download.filename() + "\"")
                .contentType(MediaType.parseMediaType(download.mediaType())).body(bytes);
        } catch (IllegalArgumentException e) {
            return ApiErrors.message(HttpStatus.BAD_REQUEST, e.getMessage());
        } catch (Exception e) {
            return ApiErrors.message(HttpStatus.INTERNAL_SERVER_ERROR,
                e.getMessage() == null ? "下载失败" : e.getMessage());
        }
    }

    private static String text(JsonNode body, String field) {
        JsonNode value = body == null ? null : body.path(field);
        return value != null && value.isTextual() ? value.asText() : null;
    }

    /** 版本号从 1 开始。缺少版本号或类型不对时传 -1，让版本检查明确报错。 */
    private static long number(JsonNode body, String field) {
        JsonNode value = body == null ? null : body.path(field);
        return value != null && value.isNumber() ? value.asLong() : -1;
    }

    private static <T> ResponseEntity<?> respond(Supplier<T> action) {
        try {
            return ResponseEntity.ok(action.get());
        } catch (IllegalArgumentException e) {
            return ApiErrors.message(HttpStatus.BAD_REQUEST, e.getMessage());
        } catch (Exception e) {
            return ApiErrors.message(HttpStatus.INTERNAL_SERVER_ERROR,
                e.getMessage() == null ? "操作失败" : e.getMessage());
        }
    }
}
