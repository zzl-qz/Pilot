package com.pilot.server.multi;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.nio.file.Path;
import java.time.Instant;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;

import com.pilot.core.coordination.CoordinationClaim;
import com.pilot.core.coordination.CoordinationClaimKind;
import com.pilot.core.coordination.CoordinationRequest;
import com.pilot.core.coordination.CoordinationRequestStatus;
import com.pilot.core.coordination.SessionCoordinationService;
import com.pilot.server.multi.CoordinateSessionTool.Args;

class CoordinateSessionToolTest {

    @Test
    void rejectsWhitespaceOnlyClaimPathAndDetectsBackslashDirectory(@TempDir Path workspace) {
        SessionCoordinationService coordination = mock(SessionCoordinationService.class);
        CoordinateSessionTool tool = new CoordinateSessionTool(
            coordination, null, null, workspace, "sess-a", null, null);

        String blankResult = tool.execute(new Args("claim", "   ", null, null, null, null, null, null));
        assertTrue(blankResult.startsWith("ERROR:"), "纯空白路径应被拒绝，实际：" + blankResult);
        verifyNoInteractions(coordination);

        Instant now = Instant.now();
        when(coordination.claimOrRenew(eq("sess-a"), anyString(), eq(CoordinationClaimKind.DIRECTORY), isNull()))
            .thenAnswer(inv -> new CoordinationClaim("c1", "p1", "sess-a", inv.getArgument(1),
                CoordinationClaimKind.DIRECTORY, now, now.plusSeconds(60)));
        String winDirResult = tool.execute(new Args("claim", "src\\auth\\", null, null, null, null, null, null));
        assertTrue(winDirResult.contains("DIRECTORY"), "反斜杠目录结尾应识别为 DIRECTORY，实际：" + winDirResult);
    }

    @Test
    void usesUnsignedHashTaskKeyForMinValueHashMessage(@TempDir Path workspace) {
        String minHashMessage = "polygenelubricants";
        assertEquals(Integer.MIN_VALUE, minHashMessage.hashCode());

        SessionCoordinationService coordination = mock(SessionCoordinationService.class);
        when(coordination.wouldCreateWaitCycle("sess-a", "sess-b")).thenReturn(false);
        Instant now = Instant.now();
        when(coordination.request(eq("sess-a"), eq("sess-b"), eq(minHashMessage), anyString()))
            .thenAnswer(inv -> new CoordinationRequest("req-1", "p1", "sess-a", "sess-b",
                minHashMessage, inv.getArgument(3), CoordinationRequestStatus.PENDING, now, now));

        CoordinateSessionTool tool = new CoordinateSessionTool(
            coordination, null, null, workspace, "sess-a", (target, msg) -> true, null);
        String out = tool.execute(new Args("notify", null, null, null, "sess-b", null, null, minHashMessage));
        assertTrue(out.contains("req-1"));

        ArgumentCaptor<String> taskKeyCaptor = ArgumentCaptor.forClass(String.class);
        verify(coordination).request(eq("sess-a"), eq("sess-b"), eq(minHashMessage), taskKeyCaptor.capture());
        String key = taskKeyCaptor.getValue();
        assertTrue(key.startsWith("collab_"));
        assertFalse(key.contains("-"), "taskKey 不应出现负数符号：" + key);
        assertEquals("collab_" + Integer.toUnsignedString(Integer.MIN_VALUE), key);
    }

    @Test
    void rejectsBlankNotifyAndRespondParameters(@TempDir Path workspace) {
        SessionCoordinationService coordination = mock(SessionCoordinationService.class);
        CoordinateSessionTool tool = new CoordinateSessionTool(
            coordination, null, null, workspace, "sess-a", null, null);

        assertTrue(tool.execute(new Args("notify", null, null, null, "  ", null, null, "hi")).startsWith("ERROR:"));
        assertTrue(tool.execute(new Args("notify", null, null, null, "sess-b", null, null, "   ")).startsWith("ERROR:"));
        assertTrue(tool.execute(new Args("respond", null, null, null, null, "  ", "accept", null)).startsWith("ERROR:"));
        verifyNoInteractions(coordination);
    }
}
