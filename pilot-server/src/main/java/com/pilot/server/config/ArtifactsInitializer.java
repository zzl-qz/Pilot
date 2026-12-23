package com.pilot.server.config;

import jakarta.annotation.PostConstruct;

import org.springframework.stereotype.Component;

import com.pilot.core.tool.runtime.ToolArtifacts;
import com.pilot.kit.util.Checks;
import com.pilot.server.store.PilotDataDir;

/**
 * 将工具产物（浏览器截图、PDF 渲染页、MCP 图片等）的落盘目录指向数据目录下的 artifacts/，避免污染用户工作区。
 */
@Component
public class ArtifactsInitializer {

    private final PilotDataDir dataDir; // 服务端持久化数据目录

    public ArtifactsInitializer(PilotDataDir dataDir) {
        this.dataDir = Checks.isNotNull(dataDir, "dataDir 不能为空");
    }

    @PostConstruct
    void publish() {
        System.setProperty(ToolArtifacts.PROPERTY, dataDir.file("artifacts").toString());
    }
}
