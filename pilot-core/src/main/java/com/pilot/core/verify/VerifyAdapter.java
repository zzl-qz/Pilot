package com.pilot.core.verify;

import java.nio.file.Path;

/**
 * 面向不同构建与测试体系的结构化验证适配器接口
 */
public interface VerifyAdapter {

    /**
     * 返回适配器唯一标识名（如 maven-surefire、node-test）
     */
    String getAdapterName();

    /**
     * 判断给定工作区是否适配当前验证器
     */
    boolean canVerifyWorkspace(Path workspace);

    /**
     * 从工作区报告文件或命令输出解析结构化验证结果
     */
    VerifyReport parseOutput(Path workspace, String rawOutput, int exitCode);
}
