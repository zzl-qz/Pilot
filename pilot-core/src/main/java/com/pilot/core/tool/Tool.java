package com.pilot.core.tool;

import com.pilot.core.prompt.PromptLibrary;

import java.util.List;
import java.util.Map;

/**
 * 模型可调用的单一操作契约：实现只负责执行，不负责权限判断与事件上报
 */
public interface Tool {

    String name();

    default String description() {
        return promptDescription();
    }

    /**
     * 从 {@code prompts/tools/<name>.md} 读取工具描述；需要变量插值的实现自行调用 {@link PromptLibrary#render}
     */
    default String promptDescription() {
        return PromptLibrary.standard().get("tools/" + name()).strip();
    }

    /**
     * JSON Schema，用于生成模型请求中的 tools 定义
     */
    Map<String, Object> parameters();

    /**
     * 是否只读（READ_ONLY 策略据此放行）
     */
    boolean readOnly();

    /**
     * 按本次调用参数判断是否只读，默认等于 {@link #readOnly()}；兼具查询与改动动作的工具应覆盖此方法
     */
    default boolean readOnly(Map<String, Object> args) {
        return readOnly();
    }

    /**
     * 是否为需要确认的高风险操作；查看、构建、测试与普通写入保持默认放行
     */
    default boolean confirm(Map<String, Object> args) {
        return false;
    }

    /**
     * 即使在 AUTO 模式下也必须保留审批的动作（如外部系统副作用、显式审批协议、沙箱升级）
     */
    default boolean approvalRequiredEvenInAuto(Map<String, Object> args) {
        return false;
    }

    /**
     * 执行层会硬拒绝的参数（策略红线、非法命令），不应先弹出审批
     */
    default boolean hardBlocked(Map<String, Object> args) {
        return false;
    }

    /**
     * 高风险动作的完整审批展示内容；返回 null 时由调用方回退默认摘要
     */
    default String approvalDescription(Map<String, Object> args) {
        return null;
    }

    /**
     * 审批时随之外发的短标量绑定信息（如 MCP 配置/工具哈希），用于校验用户批准的版本与执行一致
     */
    default Map<String, Object> approvalBinding(Map<String, Object> args) {
        return Map.of();
    }

    /**
     * 运行时可用状态；依赖外部进程的工具覆盖此方法，不可用时不向模型声明
     */
    default Availability availability() {
        return Availability.ready();
    }

    /**
     * 同一模型回复中的多个此类调用能否并行执行（只读并不自动意味着并行安全）
     */
    default boolean parallelSafe() {
        return false;
    }

    /**
     * 按本次调用参数判定是否允许同批并行（如独立 worktree 子代理可并行，共享目录写入必须串行）
     */
    default boolean parallelSafe(Map<String, Object> args) {
        return parallelSafe();
    }

    /**
     * 标记全部操作只读且允许同批并行的工具接口
     */
    interface ParallelReadOnly extends Tool {

        @Override
        default boolean readOnly() {
            return true;
        }

        @Override
        default boolean parallelSafe() {
            return true;
        }
    }

    /**
     * 执行工具并返回给模型的文本结果；失败时以 {@code ERROR: } 开头说明原因
     */
    String execute(Map<String, Object> args);

    /**
     * 返回带改动路径、检查项或图片的结构化结果；普通工具只需实现 {@link #execute(Map)}
     */
    default ToolResult executeResult(Map<String, Object> args) {
        return ToolResult.text(execute(args));
    }

    /**
     * 本次调用读取的相对路径，供上下文压缩与占位描述使用（不参与权限判断）
     */
    default List<String> readPaths(Map<String, Object> args) {
        return List.of();
    }

    /**
     * 本次调用写入、删除或移动的相对路径，供上下文压缩与占位描述使用
     */
    default List<String> writtenPaths(Map<String, Object> args) {
        return List.of();
    }
}
