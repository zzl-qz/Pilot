package com.pilot.core.tool.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.memory.MemoryStore;
import com.pilot.core.message.ToolCall;

/** 记忆候选区工具：统一写入外置 MemoryStore，支持 save / list / update / delete，不改动工作区代码。 */
class RememberToolTest {
    @TempDir
    Path workspace;

    @TempDir
    Path dataRoot;

    private RememberTool tool() {
        return new RememberTool(new MemoryStore(dataRoot.resolve("memory")), workspace);
    }

    @Test
    void rejectsBlankAndOversizedNotes() {
        RememberTool tool = tool();
        assertEquals("ERROR: 缺少参数 note", tool.execute(Map.of()));
        assertTrue(tool.execute(Map.of("note", "   ")).startsWith("ERROR"));
        String oversized = "长".repeat(501);
        assertTrue(tool.execute(Map.of("note", oversized)).startsWith("ERROR:"), "超长条目应被拒绝");
    }

    @Test
    void marksItselfAsAWriteForPermissionGating() {
        RememberTool tool = tool();
        assertFalse(tool.readOnly(), "按写操作走权限档位审批");
        assertEquals("remember", tool.name());
    }

    @Test
    void externalMemoryModeWritesToStoreWithoutTouchingWorkspaceOrChangedPaths() {
        MemoryStore store = new MemoryStore(dataRoot.resolve("memory-ext"));
        RememberTool external = new RememberTool(store, workspace);

        String message = external.execute(
            Map.of("note", "构建 core 后再编 server", "type", "project", "title", "构建顺序", "why", "避免 server 读到旧本地快照包"));
        assertTrue(message.contains("外置候选区"), message);
        assertTrue(message.contains("project"), message);
        assertFalse(Files.exists(workspace.resolve(".pilot/memory-draft.md")), "外置模式下绝不新建工作区草稿文件");
        assertNull(external.changedPath(new ToolCall("c1", "remember", Map.of("note", "x"))), "外置候选写入不应标脏工作区变更");
        assertEquals(1, store.listDrafts(workspace).size());
        assertEquals("避免 server 读到旧本地快照包", store.listDrafts(workspace).getFirst().why());

        String badType = external.execute(Map.of("note", "测试", "type", "unknown"));
        assertTrue(badType.startsWith("ERROR:"), badType);
    }

    @Test
    void supportsScopeNearDedupAndUpdateDeleteListLifecycle() {
        MemoryStore store = new MemoryStore(dataRoot.resolve("memory-life"));
        RememberTool external = new RememberTool(store, workspace);

        String savedUser =
            external.execute(Map.of("note", "Prefer concise Chinese replies.", "type", "user", "title", "语言偏好"));
        assertTrue(savedUser.contains("作用域 user"), savedUser);
        // 近似重复草稿不应重复新增
        external.execute(Map.of("note", "prefer concise chinese replies", "type", "user"));
        assertEquals(1, store.listDrafts(workspace).size());
        assertEquals(MemoryStore.SCOPE_USER, store.listDrafts(workspace).getFirst().scope());

        MemoryStore.Entry approved =
            store.approveDraft(workspace, store.listDrafts(workspace).getFirst().id(), null, null, null, null, null);
        assertEquals(MemoryStore.SCOPE_USER, approved.scope());

        String listed = external.execute(Map.of("action", "list"));
        assertTrue(listed.contains(approved.slug()), listed);

        String updated = external.execute(Map.of("action", "update", "slug", approved.slug(), "note",
            "Always reply concisely in Chinese with code links."));
        assertTrue(updated.contains("已更新记忆条目"), updated);
        assertTrue(store.readEntry(workspace, MemoryStore.SCOPE_USER, approved.slug()).orElseThrow().body()
            .contains("code links"));

        String deleted = external.execute(Map.of("action", "delete", "slug", approved.slug()));
        assertTrue(deleted.contains("已删除过期记忆条目"), deleted);
        assertTrue(store.readEntry(workspace, MemoryStore.SCOPE_USER, approved.slug()).isEmpty());
    }
}
