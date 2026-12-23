package com.pilot.server.settings;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import com.pilot.kit.util.Checks;
import com.pilot.server.settings.AutonomySettingsStore.AutonomySettings;
import com.pilot.server.settings.AutonomySettingsStore.AutonomySettingsUpdate;

/**
 * 无人值守与看门狗运行时可视化设置接口。
 */
@RestController
@RequestMapping("/api/settings/autonomy")
public class AutonomySettingsController {

    private final AutonomySettingsStore store; // 无人值守配置持久化存储

    public AutonomySettingsController(AutonomySettingsStore store) {
        this.store = Checks.isNotNull(store, "AutonomySettingsStore 不能为空");
    }

    @GetMapping
    public AutonomySettings read() {
        return store.read();
    }

    @PutMapping
    public AutonomySettings update(@RequestBody(required = false) AutonomySettingsUpdate request) {
        AutonomySettingsUpdate valid =
            Checks.isNotNull(request, () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "请求体不能为空"));
        return store.update(valid);
    }
}
