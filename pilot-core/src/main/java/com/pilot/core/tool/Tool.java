package com.pilot.core.tool;

import java.util.List;
import java.util.Map;

import com.pilot.core.prompt.PromptLibrary;

/**
 * 模型可调用的单一操作。实现只负责执行，不负责权限判断与事件上报。
 */
public interface Tool {
    String name();

    default String description() {
        return promptDescription();
    }

    /**
     * 从 {@code prompts/tools/<name>.md} 读取工具描述。
     *
     * <p>工具描述是模型行为最主要的杠杆之一，放在资源文件里才能不改代码就调。
     * 需要插值的实现（例如命令白名单）自己调 {@link PromptLibrary#render}。
     */
    default String promptDescription() {
        return PromptLibrary.standard().get("tools/" + name()).strip();
    }

    /** JSON Schema，用于生成请求中的 tools 定义。 */
    Map<String, Object> parameters();

    /** 是否只读。Sprint 2 的 READ_ONLY 策略据此放行。 */
    boolean readOnly();

    /**
     * 按本次调用的参数判断是否只读。默认等于 {@link #readOnly()}；
     * 一个工具里既有查询又有改动的动作时（命令、浏览器、外部工具）覆盖它，
     * 让权限层对「看」放行、对「改」审批，而不是整个工具一刀切。
     */
    default boolean readOnly(Map<String, Object> args) {
        return readOnly();
    }

    /**
     * 危险操作。即使权限档位是完全放行，也先弹出审批，批准后才执行。
     * 查看、构建、测试和普通写入保持默认放行。
     */
    default boolean confirm(Map<String, Object> args) {
        return false;
    }

    /**
     * 即使 AUTO（完全权限）也必须保留审批的动作：外部系统副作用、显式审批协议、
     * 沙箱升级。普通命令/文件的 confirm 由各模式自行决定。
     */
    default boolean approvalRequiredEvenInAuto(Map<String, Object> args) {
        return false;
    }

    /** 执行层会硬拒绝的参数（策略红线、非法命令），不应先弹审批。 */
    default boolean hardBlocked(Map<String, Object> args) {
        return false;
    }

    /** 高风险动作可提供完整审批内容；普通日志摘要不应用作最终内容确认。 */
    default String approvalDescription(Map<String, Object> args) {
        return null;
    }

    /**
     * 审批时一并外发的绑定信息（如 MCP 配置/工具哈希），只允许短标量。
     *
     * <p>界面会把它原样带回信任接口，服务端据此确认「用户批准的就是当前这一版」；
     * 默认无绑定，普通工具不需要实现。
     */
    default Map<String, Object> approvalBinding(Map<String, Object> args) {
        return Map.of();
    }

    /** 运行时能力。依赖外部进程的工具覆盖；不可用时不向模型声明。 */
    default Availability availability() {
        return Availability.ready();
    }

    /** 同一模型回复中的多个此类调用能否并行执行；只读并不自动意味着并行安全。 */
    default boolean parallelSafe() {
        return false;
    }

    /** 按本次调用参数判定是否允许同批并行（例如带独立 worktree 或后台异步的子代理可以并行，共享目录写入则必须串行）。 */
    default boolean parallelSafe(Map<String, Object> args) {
        return parallelSafe();
    }

    /** 工具主动声明其全部操作只读，并允许同一批调用并行执行。 */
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
     * 执行工具。
     *
     * @param args 已解析的参数
     * @return 返回给模型的文本结果；失败时以 {@code ERROR: } 开头说明原因
     */
    String execute(Map<String, Object> args);

    /**
     * 需要把多个改动路径或验证项传给父执行循环的工具可覆盖此方法。
     * 普通工具仍只需实现 {@link #execute(Map)}，行为保持不变。
     */
    default ToolResult executeResult(Map<String, Object> args) {
        return ToolResult.text(execute(args));
    }

    /**
     * 本次调用读取的相对路径，供上下文压缩与占位描述使用；不参与权限判断。
     * 默认空表示该工具没有可追踪的读路径，调用方回退到通用解析。
     */
    default List<String> readPaths(Map<String, Object> args) {
        return List.of();
    }

    /** 本次调用写入、删除或移动的相对路径，供上下文压缩与占位描述使用。 */
    default List<String> writtenPaths(Map<String, Object> args) {
        return List.of();
    }
}
