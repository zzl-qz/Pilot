package com.pilot.core.browser;

import java.util.Set;

/**
 * 浏览器防空转检测与熔断器：追踪连续后端失败与同一页面状态长期停滞，及时提示换路或熔断引导 handoff
 */
class BrowserToolAntiSpin {

    private static final int CONSECUTIVE_ERROR_HINT_AT = 3; // 连续后端失败给出换路提示阈值
    private static final int CONSECUTIVE_ERROR_ABORT_AT = 5; // 连续后端失败触发熔断阈值
    private static final int STAGNANT_STATE_HINT_AT = 4; // 同一页面状态停滞给出提示阈值
    private static final int STAGNANT_STATE_ABORT_AT = 6; // 同一页面状态停滞触发熔断阈值
    private static final Set<String> NON_STALL_ACTIONS = Set.of("close", "record", "task_space");

    private int consecutiveBackendErrors; // 连续后端异常次数
    private String lastPageStateDigest = ""; // 最近一次页面状态摘要
    private int stagnantPageStreak; // 同一摘要连续命中次数

    // 记录一次后端失败：满 3 次提示换定位/用 batch，满 5 次直接熔断要求 handoff 或汇报卡点
    synchronized String formatBackendError(String message) {
        consecutiveBackendErrors++;
        stagnantPageStreak = 0;
        lastPageStateDigest = "";
        if (consecutiveBackendErrors >= CONSECUTIVE_ERROR_ABORT_AT) {
            return "ERROR: [浏览器防空转熔断] 连续 " + consecutiveBackendErrors + " 次浏览器操作失败（最近错误：" + message
                    + "），已停止盲目重试。请立即调用 browser(action=\"handoff\", ...) 交由用户接管，或直接汇报当前受阻原因。";
        }
        if (consecutiveBackendErrors >= CONSECUTIVE_ERROR_HINT_AT) {
            return "ERROR: " + message + "\n\n[浏览器防空转提示] 已连续 " + consecutiveBackendErrors
                    + " 次操作失败。请改用语义定位（targetText/role）或 batch；若控件无响应、遇登录或人机验证，请立即调用 handoff 交由用户处理。";
        }
        return "ERROR: " + message;
    }

    // 观察一次成功操作后的页面是否真往前推进了：用“URL + 标题 + 正文前240字”做摘要，连续停滞就提示或熔断
    synchronized String observePageProgress(String action, String url, String title, String replyText) {
        // 只要成功跑通一步就清零连续报错计数；close/record/task_space 不计入页面停滞
        consecutiveBackendErrors = 0;
        if (NON_STALL_ACTIONS.contains(action) || url == null || url.isBlank()) {
            if ("close".equals(action)) {
                reset();
            }
            return null;
        }

        // 用精简摘要对比页面前后状态，相同则累加停滞计数，变化则重开计数
        String body = replyText == null ? "" : replyText.strip();
        String head = body.length() > 240 ? body.substring(0, 240) : body;
        String digest = url.strip() + "|" + (title == null ? "" : title.strip()) + "|" + head;
        if (digest.equals(lastPageStateDigest)) {
            stagnantPageStreak++;
        } else {
            lastPageStateDigest = digest;
            stagnantPageStreak = 1;
        }

        // 第一次达到提醒次数时还可以换个办法试，继续停在原地就直接叫停
        if (stagnantPageStreak >= STAGNANT_STATE_ABORT_AT) {
            return "ERROR: [浏览器防空转熔断] 页面（" + url.strip() + "）连续 " + stagnantPageStreak
                    + " 次操作后状态无实质变化，已停止重复重试。请立即调用 browser(action=\"handoff\", ...) 交由用户接管，或直接汇报具体卡点。";
        }
        if (stagnantPageStreak >= STAGNANT_STATE_HINT_AT) {
            return "\n\n[浏览器防空转提示] 当前页面状态已连续 " + stagnantPageStreak
                    + " 次未见实质变化。请勿继续重复同类尝试，切换语义定位/批量操作，或直接调用 handoff 请用户协助。";
        }
        return null;
    }

    // 重置连续错误与页面停滞计数（关闭浏览器或用户接管恢复后调用）
    synchronized void reset() {
        consecutiveBackendErrors = 0;
        lastPageStateDigest = "";
        stagnantPageStreak = 0;
    }
}
