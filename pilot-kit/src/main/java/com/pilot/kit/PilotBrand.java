package com.pilot.kit;

/**
 * 产品级基础常量定义（与安装器、桌面端目录等外部约定对齐，不承载用户可配项）
 */
public final class PilotBrand {

    // 产品展示名（窗口标题、通知与诊断）
    public static final String NAME = "Pilot";

    // Windows 本机数据目录名（%LOCALAPPDATA%\Pilot）与桌面端点目录
    public static final String DATA_DIR_NAME = "Pilot";

    private PilotBrand() {
    }
}
