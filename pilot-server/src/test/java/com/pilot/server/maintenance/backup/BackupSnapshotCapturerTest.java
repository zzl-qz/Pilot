package com.pilot.server.maintenance.backup;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.ObjectProvider;

import com.pilot.server.attachment.AttachmentService;
import com.pilot.server.store.PilotDataDir;
import com.pilot.server.store.SqliteStore;
import com.pilot.server.store.StorageHealthService;

import tools.jackson.databind.json.JsonMapper;

class BackupSnapshotCapturerTest {

    @TempDir
    Path temp;

    @Test
    void attachmentEntryRejectsOverlappingDirectoriesAndResolvesExternalOrRelative() throws IOException {
        PilotDataDir dataDir = new PilotDataDir(temp.resolve("data").toString());
        Path inside = dataDir.file("attachments");
        Path external = temp.resolve("external-attachments");

        assertEquals("attachments", BackupSnapshotCapturer.attachmentEntry(dataDir, inside));
        assertEquals(BackupSnapshotCapturer.EXTERNAL_ATTACHMENTS,
            BackupSnapshotCapturer.attachmentEntry(dataDir, external));
        assertThrows(IOException.class, () -> BackupSnapshotCapturer.attachmentEntry(dataDir, temp));
        assertThrows(IOException.class,
            () -> BackupSnapshotCapturer.attachmentEntry(dataDir, dataDir.file("backups/sub")));
        assertThrows(IOException.class,
            () -> BackupSnapshotCapturer.attachmentEntry(dataDir, dataDir.file("_external/sub")));
        assertThrows(IOException.class,
            () -> BackupSnapshotCapturer.attachmentEntry(dataDir, dataDir.file("worktrees/wt_1")));
    }

    @Test
    @SuppressWarnings("unchecked")
    void constructorAndStaticGuardsRejectNullArgumentsWithChineseMessages() {
        ObjectProvider<SqliteStore> store = mock(ObjectProvider.class);
        PilotDataDir dataDir = new PilotDataDir(temp.resolve("guard-data").toString());
        JsonMapper mapper = JsonMapper.builder().build();
        AttachmentService attachments = mock(AttachmentService.class);
        StorageHealthService health = new StorageHealthService();

        IllegalArgumentException backupNull = assertThrows(IllegalArgumentException.class,
            () -> new BackupService(null, dataDir, mapper, attachments, health));
        assertTrue(backupNull.getMessage().contains("不能为空"));
        assertThrows(IllegalArgumentException.class, () -> new RestoreService(null));
        assertThrows(IllegalArgumentException.class, () -> new RestorePaths(null, mapper));
        assertThrows(IllegalArgumentException.class, () -> new RestorePaths(Map.of(), null));
        assertThrows(IllegalArgumentException.class, () -> new RestoreSwap(null, mapper));
        assertThrows(IllegalArgumentException.class, () -> new RestoreSwap(temp, null));
        assertThrows(IllegalArgumentException.class, () -> new WorkspaceRestore(null, Map.of(), mapper));
        assertThrows(IllegalArgumentException.class, () -> DataDirectoryLock.acquire(null, null, null));
    }
}
