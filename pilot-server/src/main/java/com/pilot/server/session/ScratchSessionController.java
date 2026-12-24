package com.pilot.server.session;

import java.util.List;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import com.pilot.kit.util.Checks;

/**
 * 项目外随手会话（Scratch Session）HTTP 端点：创建、查看文件、导出/转正式项目与安全删除。
 */
@RestController
@RequestMapping("/api/sessions")
public class ScratchSessionController {

    private final ScratchSessionService scratchSessions; // 随手会话生命周期与导出服务

    public ScratchSessionController(ScratchSessionService scratchSessions) {
        this.scratchSessions = Checks.isNotNull(scratchSessions, "scratchSessions 不能为空");
    }

    @PostMapping("/scratch")
    public ScratchSessionService.CreatedScratchSession
        create(@RequestBody(required = false) CreateScratchRequest request) {
        String title = request == null ? null : request.title();
        String permissionMode = request == null ? null : request.permissionMode();
        return scratchSessions.create(title, permissionMode);
    }

    @GetMapping("/{id}/scratch/files")
    public List<ScratchSessionService.ScratchFileEntry> listFiles(@PathVariable String id) {
        return scratchSessions.listFiles(id);
    }

    @PostMapping("/{id}/scratch/export")
    public ScratchSessionService.ExportResult export(@PathVariable String id,
        @RequestBody(required = false) ExportScratchRequest request) {
        Checks.isNotNull(request, () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "请求体不能为空"));
        return scratchSessions.export(id, request.targetDir(), Boolean.TRUE.equals(request.convertToProject()),
            request.projectName(), Boolean.TRUE.equals(request.deleteScratchAfter()));
    }

    @DeleteMapping("/{id}/scratch")
    public ResponseEntity<Void> delete(@PathVariable String id) {
        scratchSessions.delete(id);
        return ResponseEntity.noContent().build();
    }

    public record CreateScratchRequest(String title, String permissionMode) {
    }

    public record ExportScratchRequest(String targetDir, Boolean convertToProject, String projectName,
        Boolean deleteScratchAfter) {
    }
}
