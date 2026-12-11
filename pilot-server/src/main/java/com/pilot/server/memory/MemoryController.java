package com.pilot.server.memory;

import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NoSuchElementException;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.pilot.core.memory.MemoryStore;
import com.pilot.kit.util.Checks;
import com.pilot.server.config.AgentProperties;
import com.pilot.server.workspace.WorkspaceService;

/** 外置记忆候选区、项目/个人记忆与自动提炼持久记忆管理接口。 */
@RestController
@RequestMapping("/api/memory")
public class MemoryController {
    private final MemoryService memories;
    private final MemoryIndexStore indexStore;
    private final WorkspaceService workspaces;
    private final AgentProperties properties;

    @Autowired
    public MemoryController(MemoryService memories, ObjectProvider<MemoryIndexStore> indexStoreProvider,
        ObjectProvider<WorkspaceService> workspacesProvider, ObjectProvider<AgentProperties> propertiesProvider) {
        this(memories, indexStoreProvider.getIfAvailable(), workspacesProvider.getIfAvailable(),
            propertiesProvider.getIfAvailable());
    }

    public MemoryController(MemoryService memories) {
        this(memories, (MemoryIndexStore)null, (WorkspaceService)null, (AgentProperties)null);
    }

    public MemoryController(MemoryService memories, MemoryIndexStore indexStore) {
        this(memories, indexStore, (WorkspaceService)null, (AgentProperties)null);
    }

    public MemoryController(MemoryService memories, MemoryIndexStore indexStore, WorkspaceService workspaces,
        AgentProperties properties) {
        this.memories = Checks.isNotNull(memories, () -> new IllegalArgumentException("MemoryService 不能为空"));
        this.indexStore = indexStore;
        this.workspaces = workspaces;
        this.properties = properties;
    }

    public record ApproveRequest(String workspace, String scope, String type, String title, String note, String why) {
    }

    public record EntryRequest(String workspace, String scope, String type, String title, String note, String why) {
    }

    @GetMapping
    public MemoryService.Overview overview(@RequestParam(name = "workspace", required = false) String workspace) {
        return memories.overview(workspace);
    }

    @GetMapping("/search")
    public List<MemoryIndexStore.MemoryHit> search(@RequestParam(name = "q", required = false) String query,
        @RequestParam(name = "workspace", required = false) String workspace,
        @RequestParam(name = "limit", defaultValue = "8") int limit) {
        return memories.search(workspace, query, limit);
    }

    @GetMapping("/episodic")
    public List<MemoryIndexStore.EpisodicMemory> listEpisodic(
        @RequestParam(name = "workspace", required = false) String workspace,
        @RequestParam(name = "kind", required = false) String kind,
        @RequestParam(name = "limit", required = false) Integer limit) {
        Path resolved = resolveWorkspace(workspace);
        if (indexStore == null) {
            return List.of();
        }
        List<MemoryIndexStore.EpisodicMemory> items = indexStore.listMemories(resolved);
        if (kind != null && !kind.isBlank()) {
            String normalizedKind = kind.strip().toLowerCase(Locale.ROOT);
            items = items.stream().filter(item -> normalizedKind.equals(item.kind())).toList();
        }
        if (limit != null && limit > 0 && items.size() > limit) {
            return List.copyOf(items.subList(0, limit));
        }
        return items;
    }

    @DeleteMapping("/episodic/{id}")
    public ResponseEntity<Void> deleteEpisodic(@PathVariable String id,
        @RequestParam(name = "workspace", required = false) String workspace) {
        Checks.isNotBlank(id, () -> new IllegalArgumentException("记忆 id 不能为空"));
        Path resolved = resolveWorkspace(workspace);
        boolean deleted = indexStore != null && indexStore.deleteMemory(resolved, id);
        if (!deleted) {
            throw new NoSuchElementException("自动提炼记忆不存在：" + id);
        }
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/drafts/count")
    public Map<String, Integer> draftCount(@RequestParam(name = "workspace", required = false) String workspace) {
        return Map.of("count", memories.draftCount(workspace));
    }

    @PostMapping("/drafts/{id}/approve")
    public MemoryStore.Entry approve(@PathVariable String id, @RequestBody(required = false) ApproveRequest request) {
        ApproveRequest body = request == null ? new ApproveRequest(null, null, null, null, null, null) : request;
        return memories.approveDraft(body.workspace(), id, body.scope(), body.type(), body.title(), body.note(),
            body.why());
    }

    @DeleteMapping("/drafts/{id}")
    public ResponseEntity<Void> discard(@PathVariable String id,
        @RequestParam(name = "workspace", required = false) String workspace) {
        memories.discardDraft(workspace, id);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/entries")
    public MemoryStore.Entry create(@RequestBody(required = false) EntryRequest request) {
        Checks.isNotNull(request, () -> new IllegalArgumentException("请求体不能为空"));
        return memories.createEntry(request.workspace(), request.scope(), request.type(), request.title(),
            request.note(), request.why());
    }

    @PutMapping("/entries/{slug}")
    public MemoryStore.Entry update(@PathVariable String slug, @RequestBody(required = false) EntryRequest request) {
        Checks.isNotNull(request, () -> new IllegalArgumentException("请求体不能为空"));
        return memories.updateEntry(request.workspace(), request.scope(), slug, request.type(), request.title(),
            request.note(), request.why());
    }

    @DeleteMapping("/entries/{slug}")
    public ResponseEntity<Void> delete(@PathVariable String slug,
        @RequestParam(name = "workspace", required = false) String workspace,
        @RequestParam(name = "scope", defaultValue = "project") String scope) {
        memories.deleteEntry(workspace, scope, slug);
        return ResponseEntity.noContent().build();
    }

    private Path resolveWorkspace(String rawWorkspace) {
        if (workspaces != null) {
            String candidate = rawWorkspace;
            if (candidate == null || candidate.isBlank()) {
                candidate = properties == null ? null : properties.workspace();
            }
            if (candidate != null && !candidate.isBlank()) {
                return workspaces.requireDirectory(candidate);
            }
        }
        return Path.of(memories.overview(rawWorkspace).workspace());
    }
}
