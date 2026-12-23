package com.pilot.server.compat;

import java.nio.file.Path;
import java.util.Set;

/**
 * 诊断类功能依赖的最小工作区工具查询接口：解析工作区路径并列出已注册工具名，避免 {@code compat} 反向依赖 {@code tool} 包。
 */
public interface WorkspaceToolLookup {

    /** 按工具工厂相同口径解析工作区绝对路径；空值回退到配置的默认工作区。 */
    Path resolve(String workspace);

    /** 返回当前工作区已注册的工具名；取不到时返回空集合，调用方按无法判断处理。 */
    Set<String> toolNames(String workspace);
}
