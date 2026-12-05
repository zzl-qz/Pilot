package com.pilot.kit;

/** 产品级常量：只在需要和外部约定对齐时使用，不承载用户配置。 */
public final class PilotBrand {
    /** 产品名，用于窗口标题、通知与诊断。 */
    public static final String NAME = "Pilot";
    /** Windows 本机数据目录名（%LOCALAPPDATA%\\Pilot）与桌面端点目录，必须和安装器一致。 */
    public static final String DATA_DIR_NAME = "Pilot";

    private PilotBrand() {
    }
}
