// 已遵守 Clean Code 规范版本：v1.0
package com.pilot.core.verify;

import java.nio.file.Path;

/**
 * 面向不同构建与测试体系的结构化验证适配器接口。
 */
public interface VerifyAdapter {
    /**
     * 返回适配器唯一标识名（如 {@code maven-surefire}、{@code node-test}）。
     *
     * <p>示例：{@code String name = adapter.getAdapterName();}
     */
    String getAdapterName();

    /**
     * 判断给定工作区是否适配当前验证器。
     *
     * <p>示例：{@code boolean canVerify = adapter.canVerifyWorkspace(workspace);}
     */
    boolean canVerifyWorkspace(Path workspace);

    /**
     * 从工作区报告文件或命令输出解析结构化验证结果。
     *
     * <p>示例：{@code VerifyReport report = adapter.parseOutput(workspace, stdout, 0);}
     */
    VerifyReport parseOutput(Path workspace, String rawOutput, int exitCode);
}
