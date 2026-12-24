package com.pilot.server.browser;

import java.time.Duration;
import java.util.Map;

import com.pilot.core.browser.BrowserBackend;
import com.pilot.core.tool.Availability;
import com.pilot.kit.util.Checks;

/**
 * 定向路由至 Ego Lite 桥接引擎的会话视图（供单轮 {@code /ego-browser} 显式唤起，不改写全局引擎模式）。
 */
class BrowserRuntimeEgoSession implements BrowserBackend {

    private final BrowserRuntime owner; // 所属浏览器运行时（共享控制态与会话状态）

    BrowserRuntimeEgoSession(BrowserRuntime owner) {
        this.owner = Checks.isNotNull(owner, "owner 不能为空");
    }

    BrowserRuntime owner() {
        return owner;
    }

    /** 即使能找到外部工具，也要先检查用户是否开启了浏览器功能。 */
    @Override
    public Availability availability() {
        if (!owner.isEnabled()) {
            return Availability.unavailable(BrowserRuntime.DISABLED_REASON);
        }
        return owner.egoBackend().availability();
    }

    /** 不能只在页面上隐藏入口，实际执行命令时也得看总开关。 */
    @Override
    public Reply execute(String sessionId, Map<String, Object> command, Duration timeout) {
        if (!owner.isEnabled()) {
            throw new BrowserException(BrowserRuntime.DISABLED_REASON);
        }
        return owner.egoBackend().execute(sessionId, command, timeout);
    }

    @Override
    public void closeSession(String sessionId) {
        owner.closeSession(sessionId);
    }

    @Override
    public String currentUrl(String sessionId) {
        return owner.egoBackend().currentUrl(sessionId);
    }

    @Override
    public boolean interactionsPaused(String sessionId) {
        return owner.interactionsPaused(sessionId);
    }

    @Override
    public void clearOverlay(String sessionId) {
        owner.recordControlState(sessionId, false, "");
        owner.egoBackend().clearOverlay(sessionId);
    }

    @Override
    public boolean agentControlled(String sessionId) {
        return owner.agentControlled(sessionId);
    }

    /** 先让主会话能查到控制状态，再把提示同步到浏览器。 */
    @Override
    public void setAgentControl(String sessionId, boolean active, String status, boolean resume) {
        owner.recordControlState(sessionId, active, status);
        owner.egoBackend().setAgentControl(sessionId, active, status, resume);
    }

    @Override
    public void releaseTurnControl(String sessionId) {
        owner.recordControlState(sessionId, false, "");
        owner.egoBackend().releaseTurnControl(sessionId);
    }

    /** 停止后保持暂停，等用户明确恢复再继续操作。 */
    @Override
    public void stopControl(String sessionId) {
        if (sessionId != null && !sessionId.isBlank()) {
            owner.recordControlState(sessionId, false, "");
            owner.setInteractionsPaused(sessionId, true);
        }
        owner.egoBackend().stopControl(sessionId);
    }

    @Override
    public void invalidateRefs(String sessionId) {
        owner.egoBackend().invalidateRefs(sessionId);
    }

    @Override
    public void focusPage(String sessionId) {
        owner.egoBackend().focusPage(sessionId);
    }
}
