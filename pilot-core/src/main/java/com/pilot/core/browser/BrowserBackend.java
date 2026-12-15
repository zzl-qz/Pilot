package com.pilot.core.browser;

import java.time.Duration;
import java.util.Map;

import com.pilot.core.tool.Availability;
import com.pilot.kit.util.Copies;

/**
 * 浏览器运行时的抽象：{@code browser} 工具只依赖它，真实实现是 Playwright sidecar，
 * 测试里用假实现，不必真的拉起浏览器。
 *
 * <p>会话隔离由实现保证：不同 {@code sessionId} 的 cookie、storage、页面互不可见。
 */
public interface BrowserBackend {

    /**
     * 当前能否使用。{@code browser} 工具据此决定是否向模型声明——
     * 进程没起来、握手没完成、本机没有浏览器时必须返回不可用并给出原因。
     */
    Availability availability();

    /**
     * 在某个会话的浏览器里执行一条命令。
     *
     * @param command 至少含 {@code op}，其余是该操作的参数
     * @throws BrowserException 操作失败；消息面向模型，说明原因与下一步
     */
    Reply execute(String sessionId, Map<String, Object> command, Duration timeout);

    /** 关掉某个会话的浏览器上下文，释放页面与存储。 */
    void closeSession(String sessionId);

    /**
     * 会话当前所在页面的 URL；未知时返回 {@code null}。
     *
     * <p>审批要求「这个站点是否已被记住」，而 {@code evaluate} 这类动作的参数里通常没有 URL，
     * 只能向运行时问当前页。实现只需返回最近一次从 sidecar 观测到的地址，不必再发起一次导航查询。
     */
    default String currentUrl(String sessionId) {
        return null;
    }

    /**
     * 注册 sidecar 主动事件的监听者。运行时未就绪时先保存，backend 建立后自动转移；
     * 传 {@code null} 注销。实现未支持事件通道时静默忽略（默认无操作）。
     */
    default void setEventListener(BrowserEventListener listener) {
    }

    /**
     * 开/关某个会话的页面镜像推帧（CDP screencast）。
     * 运行时未就绪或没有活动页面时静默忽略——sidecar 会登记请求，浏览器启动后自然生效。
     *
     * @param maxWidth  帧宽上限（像素）
     * @param quality JPEG 质量（20-90）
     */
    default void mirrorControl(String sessionId, boolean start, int maxWidth, int quality) {
    }

    /** 把某个会话的浏览器窗口置前；无活动页面时静默忽略。 */
    default void focusPage(String sessionId) {
    }

    /** 智能体的交互动作是否被用户暂停（接管中）；不支持接管的实现恒为 {@code false}。 */
    default boolean interactionsPaused(String sessionId) {
        return false;
    }

    /** 清理页面上智能体留下的光标与状态胶囊。 */
    default void clearOverlay(String sessionId) {
    }

    /** 当前会话是否处于智能体自动控制锁定态。 */
    default boolean agentControlled(String sessionId) {
        return false;
    }

    /** 设置或更新智能体控制锁定态与状态文本；{@code resume=true} 时同时解除用户停止锁。 */
    default void setAgentControl(String sessionId, boolean active, String status, boolean resume) {
    }

    default void setAgentControl(String sessionId, boolean active, String status) {
        setAgentControl(sessionId, active, status, false);
    }

    /** 用户在 UI/网页或页内点击 Stop 时主动终止智能体控制并移除控制指示。 */
    default void stopControl(String sessionId) {
        clearOverlay(sessionId);
    }

    /** 单轮浏览器任务结束时释放占用态（例如 Ego Lite 调用 {@code finish({ keep: "all" })} 退出控制并保留结果页）。 */
    default void releaseTurnControl(String sessionId) {
        setAgentControl(sessionId, false, "", false);
    }

    /** 后端是否支持子代理运行期间自动录制可回放过程录像。 */
    default boolean supportsProcessRecording() {
        return false;
    }

    /** 使页面上旧的 snapshot ref 失效，避免接管恢复后重放旧引用。 */
    default void invalidateRefs(String sessionId) {
    }

    /** 清理会话及旗下派生出来的全部子浏览器通道。 */
    default void closeSessionTree(String parentSessionId) {
        closeSession(parentSessionId);
    }

    /**
     * @param text       给模型看的文字结果
     * @param screenshot 截图文件的绝对路径；没有截图时为 {@code null}
     * @param metadata   sidecar 提供的结构化宿主机事实（不可信页面数据已在边端脱敏）
     */
    record Reply(String text, String screenshot, Map<String, Object> metadata) {
        public Reply {
            metadata = Copies.map(metadata);
        }

        public Reply(String text, String screenshot) {
            this(text, screenshot, Map.of());
        }
    }

    /** 浏览器操作失败。 */
    class BrowserException extends RuntimeException {
        public BrowserException(String message) {
            super(message);
        }
    }
}
