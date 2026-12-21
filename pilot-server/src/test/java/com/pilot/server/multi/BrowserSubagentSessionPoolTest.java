package com.pilot.server.multi;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import org.junit.jupiter.api.Test;

import com.pilot.core.message.Message;

class BrowserSubagentSessionPoolTest {

    @Test
    void sessionPoolCacheEvictsOldestEntriesAndClosesRetainedBrowserSessions() {
        List<String> closed = new CopyOnWriteArrayList<>();
        try {
            for (int i = 0; i < 120; i++) {
                String sid = "bounded-session-" + i;
                String bsid = sid + "::browser::a1";
                BrowserSubagentTool.sessionPoolFor(sid).remember(new BrowserSubagentSessionPool.SubagentContext("a1",
                    bsid, "lane", List.of(Message.user("hi")), () -> closed.add(bsid)));
            }
            assertTrue(BrowserSubagentTool.cachedSessionCount() <= 64, "会话上下文缓存不应超过 64 上限");
            assertTrue(closed.size() >= 120 - 64, "全局 LRU 淘汰旧会话时必须关闭其保留的浏览器子代理会话: " + closed.size());
        } finally {
            for (int i = 0; i < 120; i++) {
                BrowserSubagentTool.clearSession("bounded-session-" + i);
            }
        }
        assertEquals(120, closed.size(), "淘汰与显式清理合计必须覆盖全部 120 个子代理会话且无泄漏");
    }
}
