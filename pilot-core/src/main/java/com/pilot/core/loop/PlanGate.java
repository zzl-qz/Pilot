package com.pilot.core.loop;

/**
 * 计划门：跨多文件持续推进或长程多步任务仍无 {@code update_plan} 时提醒一次。
 *
 * <p>只计数、只提醒一次，绝不因为缺少计划而判失败；普通 1–2 文件小改动（含同轮并行只读）
 * 不触发瞬态提醒，避免在验证/收尾前向尾部闪插临时消息造成前缀缓存抖动。
 */
final class PlanGate {
    /** 跨多文件改动触发提醒的不同文件数下限。 */
    static final int MULTI_FILE_THRESHOLD = 3;
    /** 跨多文件改动触发提醒的最小工具回合数（避免单次批量改 3 文件后立刻测试收尾时误闪）。 */
    static final int MULTI_FILE_TURN_THRESHOLD = 4;
    /** 长程多步任务兜底提醒的模型请求阈值（普通小改不触达）。 */
    static final int MODEL_REQUEST_THRESHOLD = 10;

    private static final String REMINDER = "已连续执行多步且尚无计划；若仍有多个未完成步骤，先调用 update_plan 列出剩余步骤，即将收尾则忽略。";

    private int toolTurns;
    private int changedFiles;
    private int modelRequests;
    private boolean planned;
    private boolean reminded;

    /** 每个 run 开始时重置状态。 */
    void reset() {
        toolTurns = 0;
        changedFiles = 0;
        modelRequests = 0;
        planned = false;
        reminded = false;
    }

    /** 本次 run 已经维护过计划。 */
    void markPlanned() {
        planned = true;
    }

    /** 记一轮包含工具调用的步进（同轮并行多调用按 1 轮计）。 */
    void observeToolTurn() {
        toolTurns++;
    }

    /** 同步本轮当前有效的去重改动文件数（含续跑继承基线与文件还原后的回落）。 */
    void observeChangedFiles(int count) {
        changedFiles = Math.max(0, count);
    }

    /** 记一次模型请求。 */
    void observeModelRequest() {
        modelRequests++;
    }

    /**
     * 达到复杂度阈值且仍无计划时返回提醒文本；每个 run 最多返回一次。
     *
     * @return 需要注入的提醒，或 {@code null}
     */
    String takeReminder() {
        if (planned || reminded) {
            return null;
        }
        boolean complexEdit = changedFiles >= MULTI_FILE_THRESHOLD && toolTurns >= MULTI_FILE_TURN_THRESHOLD;
        boolean longMultiStep = modelRequests >= MODEL_REQUEST_THRESHOLD;
        if (!complexEdit && !longMultiStep) {
            return null;
        }
        reminded = true;
        return REMINDER;
    }
}
