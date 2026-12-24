package com.pilot.core.loop;

import java.util.List;
import java.util.Set;

import com.pilot.core.event.RunFailureCode;
import com.pilot.core.message.Message;
import com.pilot.core.message.ToolCall;

/**
 * 任务级执行评估与证据复核策略，独立于会话持久化
 */
public interface ExecutionPolicy {

    /** 每次发起主模型请求前触发，用于预算检查、阶段推进或抛出 Stop 终止运行 */
    void beforeRequest(List<Message> history);

    /**
     * 在不增加独立分类请求的前提下，向下一轮主模型调用注入阶段性纠偏；
     * 返回值仅消费一次，无纠偏时返回 null
     */
    default String requestGuidance() {
        return null;
    }

    /** 单个工具即将执行前的观测钩子 */
    default void beforeTool(ToolCall call) {
    }

    /** 判断当前阶段是否放行该工具调用 */
    default boolean permits(ToolCall call) {
        return true;
    }

    /**
     * 提供给模型的拒绝说明，用于准确区分预算或阶段限制与权限不足
     */
    default String denialReason(ToolCall call) {
        return "当前执行阶段不允许这个工具调用。";
    }

    /** 工具执行完毕后回传结果，供策略更新进度、验证记录或异常窗口 */
    default void observed(ToolCall call, ToolExecutor.Outcome outcome) {
    }

    /**
     * 用户中途纠正任务方向时通知策略重置当前阶段的调查窗口
     */
    default void onSteering() {
    }

    /**
     * Stop 后允许策略预留一次不带工具的收尾模型调用
     */
    default void beginFinalization() {
    }

    /**
     * 仅用于观测与提示；普通请求不因此增加核验调用
     */
    default boolean goalActive() {
        return false;
    }

    /**
     * 当前任务是否在终态边界拥有独立的完成度复核
     */
    default boolean independentCompletionReview(Set<String> changedFiles) {
        return goalActive();
    }

    /**
     * 续跑时恢复上一执行段已持久化的改动文件，供通用收尾门使用
     */
    default Set<String> priorChangedPaths() {
        return Set.of();
    }

    /**
     * 续跑时恢复上一执行段的类型化验证记录，不包含任意成功命令
     */
    default List<String> priorChecks() {
        return List.of();
    }

    /**
     * 上次成功的安全定向检查因源码变化失效时，可请求本轮至多一次受权限控制的复验
     */
    default ToolCall reverificationCall() {
        return null;
    }

    /**
     * 返回 null 表示接受完成，否则返回仍需补齐的具体工作描述
     */
    String review(List<Message> history, Set<String> changedFiles, List<String> checks);

    /** 策略主动叫停执行循环时抛出的受控异常，携带标准化失败/停止码 */
    class Stop extends RuntimeException {

        private final String code; // 失败或停止状态码

        public Stop(RunFailureCode code, String message) {
            this(code.name(), message);
        }

        public Stop(String code, String message) {
            super(message);
            this.code = code;
        }

        public String code() {
            return code;
        }
    }
}
