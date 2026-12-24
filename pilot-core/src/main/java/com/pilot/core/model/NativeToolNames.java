package com.pilot.core.model;

import com.pilot.core.message.ToolNames;

import java.util.Set;

/**
 * 将本地工具名映射到由模型服务端原生接管的能力，用于从模型函数工具清单中隐藏重复定义
 */
public final class NativeToolNames {

    private NativeToolNames() {
    }

    // 本地联网搜索/抓取已被服务端原生能力接管时返回 true，发送工具列表时隐藏它防重复声明
    public static boolean isHidden(String name, Set<NativeCapability> capabilities) {
        if (name == null || capabilities == null) {
            return false;
        }
        return (ToolNames.WEB_SEARCH.equals(name) && capabilities.contains(NativeCapability.WEB_SEARCH))
                || (ToolNames.WEB_FETCH.equals(name) && capabilities.contains(NativeCapability.WEB_FETCH));
    }
}
