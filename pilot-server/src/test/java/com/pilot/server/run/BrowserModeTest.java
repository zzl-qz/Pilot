package com.pilot.server.run;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class BrowserModeTest {

    @Test
    void parsesSlashBrowserWithWordBoundaryAndCaseInsensitivity() {
        assertFalse(BrowserMode.parse(null).active());
        assertFalse(BrowserMode.parse("").active());
        assertFalse(BrowserMode.parse("请用浏览器打开首页").active());
        assertFalse(BrowserMode.parse("/browserx test").active());

        BrowserMode bare = BrowserMode.parse(" /browser ");
        assertTrue(bare.active());
        assertFalse(bare.preferEgo());
        assertEquals("", bare.prompt());

        BrowserMode withGoal = BrowserMode.parse("/BROWSER  验收 http://localhost:5173 登录流");
        assertTrue(withGoal.active());
        assertFalse(withGoal.preferEgo());
        assertEquals("验收 http://localhost:5173 登录流", withGoal.prompt());
    }

    @Test
    void parsesSlashEgoBrowserAndSkillActivationWithEgoRouting() {
        assertFalse(BrowserMode.parse("/ego-browserx test").active());

        BrowserMode egoSlash = BrowserMode.parse("  /EGO-BROWSER 打开 https://github.com 核对 PR  ");
        assertTrue(egoSlash.active());
        assertTrue(egoSlash.preferEgo());
        assertEquals("打开 https://github.com 核对 PR", egoSlash.prompt());

        BrowserMode egoBare = BrowserMode.parse("/ego-browser");
        assertTrue(egoBare.active());
        assertTrue(egoBare.preferEgo());
        assertEquals("", egoBare.prompt());

        BrowserMode viaSkill = BrowserMode.parse("检查已登录控制台状态", "ego-browser");
        assertTrue(viaSkill.active());
        assertTrue(viaSkill.preferEgo());
        assertEquals("检查已登录控制台状态", viaSkill.prompt());
    }
}
