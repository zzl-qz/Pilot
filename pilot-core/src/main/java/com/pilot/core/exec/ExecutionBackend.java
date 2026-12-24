package com.pilot.core.exec;

import java.util.List;

/**
 * 命令执行后端接口：将进程启动与隔离方式从上层工具解耦，便于切换本地子进程、容器或平台原生沙箱。
 */
public interface ExecutionBackend {

    /** 后端唯一标识（如 local、container:docker） */
    String id();

    /** 该后端提供的隔离级别 */
    ExecutionIsolation isolation();

    /**
     * 当前机器是否真的可用
     */
    boolean available();

    /**
     * 不可用原因，直接展示给用户与模型以避免误判隔离状态
     */
    String unavailableReason();

    /**
     * 构建缓存分区标识；容器实现返回实际镜像 ID，镜像未就绪时拒绝执行
     */
    default String cacheIdentity() {
        return id();
    }

    /** 执行单次命令请求并返回退出码、截断后输出及错误信息 */
    ExecutionResult run(ExecutionRequest request);

    /**
     * 返回诊断描述（不包含凭据值）
     */
    List<String> describe(ExecutionRequest request);
}
