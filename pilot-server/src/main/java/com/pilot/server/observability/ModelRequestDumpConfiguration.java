package com.pilot.server.observability;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import com.pilot.core.model.diagnostics.ModelRequestDumper;
import com.pilot.kit.util.Checks;
import com.pilot.server.store.PilotDataDir;

/**
 * 同步模型请求转储开关（pilot.debug.dump-model-requests，默认关闭）到 ModelRequestDumper。
 */
@Component
public class ModelRequestDumpConfiguration {

    private final boolean enabled; // 是否启用模型请求调试转储

    public ModelRequestDumpConfiguration(@Value("${pilot.debug.dump-model-requests:false}") boolean enabled,
        PilotDataDir dataDir) {
        Checks.isNotNull(dataDir, "dataDir 不能为空");
        this.enabled = enabled;
        ModelRequestDumper.configure(enabled, dataDir.root());
    }

    public boolean isEnabled() {
        return enabled;
    }
}
