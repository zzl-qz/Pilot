package com.pilot.server.store;

import java.nio.file.Path;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 运行期数据根目录：统一管理会话库、快照、trace 与附件所在路径。
 * 默认落在当前项目目录下的 .pilot/，可通过 pilot.data.dir 或 PILOT_DATA_DIR 显式覆写
 */
@Component
public class PilotDataDir {

    private final Path root; // 规范化后的数据根目录绝对路径
    private final boolean explicitlyConfigured; // 是否由用户显式配置，而非默认项目目录
    private final DataMaintenance maintenance = new DataMaintenance(); // 数据目录级维护排空锁

    public PilotDataDir(@Value("${pilot.data.dir:}") String configured) {
        explicitlyConfigured = configured != null && !configured.isBlank();
        Path base = explicitlyConfigured ? Path.of(configured) : Path.of(System.getProperty("user.dir", "."), ".pilot");
        this.root = base.toAbsolutePath().normalize();
    }

    public Path root() {
        return root;
    }

    /** 是否由用户显式指定（pilot.data.dir / PILOT_DATA_DIR），而非默认项目目录 */
    public boolean explicitlyConfigured() {
        return explicitlyConfigured;
    }

    public DataMaintenance maintenance() {
        return maintenance;
    }

    /** 拼接数据目录下的子路径，例如 file("traces", sessionId + ".jsonl") */
    public Path file(String... parts) {
        Path path = root;
        for (String part : parts) {
            path = path.resolve(part);
        }
        return path;
    }
}
