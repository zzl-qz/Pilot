package com.pilot.server.config;

import java.nio.file.Path;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

/**
 * 技能体系配置：控制技能总开关、用户级技能目录、内置技能包加载以及外部生态兼容目录扫描。
 */
@ConfigurationProperties(prefix = "pilot.skills")
public record SkillProperties(Boolean enabled, String userDir, Boolean builtin, Boolean discoverUserCompat) {

    @ConstructorBinding
    public SkillProperties {
        enabled = enabled == null || enabled;
        userDir = userDir == null || userDir.isBlank() ? null
            : Path.of(userDir.strip()).toAbsolutePath().normalize().toString();
        builtin = builtin == null || builtin;
        discoverUserCompat = discoverUserCompat == null || discoverUserCompat;
    }

    public SkillProperties(Boolean enabled, String userDir, Boolean builtin) {
        this(enabled, userDir, builtin, false);
    }

    public SkillProperties(Boolean enabled, String userDir) {
        this(enabled, userDir, true, false);
    }
}
