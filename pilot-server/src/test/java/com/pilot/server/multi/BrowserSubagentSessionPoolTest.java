package com.pilot.server.multi;

import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class BrowserSubagentSessionPoolTest {

    @Test
    void sessionPoolCacheEvictsOldestEntriesAndStaysBounded() {
        for (int i = 0; i < 120; i++) {
            BrowserSubagentTool.sessionPoolFor("bounded-session-" + i);
        }
        assertTrue(BrowserSubagentTool.cachedSessionCount() <= 64, "会话上下文缓存不应超过 64 上限");
        for (int i = 0; i < 120; i++) {
            BrowserSubagentTool.clearSession("bounded-session-" + i);
        }
    }
}
