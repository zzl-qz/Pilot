package com.pilot.server.session.library;

import java.util.List;

import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import lombok.RequiredArgsConstructor;

@RestController
@RequestMapping("/api/library")
@RequiredArgsConstructor
public class MessageLibraryController {
    private final MessageLibrary library;

    @GetMapping("/search")
    public Object search(@RequestParam(defaultValue = "") String q, @RequestParam(required = false) String sessionId,
        @RequestParam(defaultValue = "false") boolean saved, @RequestParam(defaultValue = "0") int offset,
        @RequestParam(required = false) String role, @RequestParam(required = false) String projectId) {
        return library.search(q, sessionId, saved, offset, role, projectId);
    }

    @GetMapping("/{session}/bookmarks")
    public Object list(@PathVariable String session) {
        return library.bookmarks(session);
    }

    @PutMapping("/{session}/bookmarks/{sequence}")
    public Object put(@PathVariable String session, @PathVariable long sequence) {
        return library.save(session, sequence);
    }

    @DeleteMapping("/{session}/bookmarks/{sequence}")
    public void delete(@PathVariable String session, @PathVariable long sequence) {
        library.delete(session, sequence);
    }

    @PutMapping("/{session}/bookmarks/blocks/{blockId}")
    public Object putBlock(@PathVariable String session, @PathVariable String blockId) {
        return library.saveByBlockId(session, blockId);
    }

    @DeleteMapping("/{session}/bookmarks/blocks/{blockId}")
    public void deleteBlock(@PathVariable String session, @PathVariable String blockId) {
        library.deleteByBlockId(session, blockId);
    }

    public record Migration(List<Long> sequences) {
    }

    @PostMapping("/{session}/bookmarks/import")
    public Object migrate(@PathVariable String session, @RequestBody Migration input) {
        return library.migrate(session, input.sequences());
    }
}
