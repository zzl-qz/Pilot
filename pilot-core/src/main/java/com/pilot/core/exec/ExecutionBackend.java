package com.pilot.core.exec;

import java.util.List;

/**
 * 命令执行后端接口：将进程启动与隔离方式从上层工具解耦，便于切换本地子进程、容器或平台原生沙箱。
 */
public interface ExecutionBackend {

    String id();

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

    ExecutionResult run(ExecutionRequest request);

    /**
     * 返回诊断描述（不包含凭据值）
     */
    List<String> describe(ExecutionRequest request);
}
