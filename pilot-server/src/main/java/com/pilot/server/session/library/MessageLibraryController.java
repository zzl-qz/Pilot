package com.pilot.server.session.library;

import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.pilot.kit.util.Checks;

/**
 * 消息收藏库接口：提供跨会话全文检索及按序号/消息块维度的书签增删查。
 */
@RestController
@RequestMapping("/api/library")
public class MessageLibraryController {

    private final MessageLibrary library; // 消息收藏与检索服务

    public MessageLibraryController(MessageLibrary library) {
        this.library = Checks.isNotNull(library, "library 不能为空");
    }

    /** 按关键词、会话、收藏标记、角色与项目筛选检索消息 */
    @GetMapping("/search")
    public Object search(@RequestParam(defaultValue = "") String q, @RequestParam(required = false) String sessionId,
        @RequestParam(defaultValue = "false") boolean saved, @RequestParam(defaultValue = "0") int offset,
        @RequestParam(required = false) String role, @RequestParam(required = false) String projectId) {
        return library.search(q, sessionId, saved, offset, role, projectId);
    }

    /** 列出指定会话的全部书签 */
    @GetMapping("/{session}/bookmarks")
    public Object list(@PathVariable String session) {
        return library.bookmarks(session);
    }

    /** 按事件序号收藏书签 */
    @PutMapping("/{session}/bookmarks/{sequence}")
    public Object put(@PathVariable String session, @PathVariable long sequence) {
        return library.save(session, sequence);
    }

    /** 按事件序号删除书签 */
    @DeleteMapping("/{session}/bookmarks/{sequence}")
    public void delete(@PathVariable String session, @PathVariable long sequence) {
        library.delete(session, sequence);
    }

    /** 按助手消息块 ID 收藏书签 */
    @PutMapping("/{session}/bookmarks/blocks/{blockId}")
    public Object putBlock(@PathVariable String session, @PathVariable String blockId) {
        return library.saveByBlockId(session, blockId);
    }

    /** 按助手消息块 ID 删除书签 */
    @DeleteMapping("/{session}/bookmarks/blocks/{blockId}")
    public void deleteBlock(@PathVariable String session, @PathVariable String blockId) {
        library.deleteByBlockId(session, blockId);
    }
}
