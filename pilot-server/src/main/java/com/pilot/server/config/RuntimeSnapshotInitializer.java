package com.pilot.server.config;

import jakarta.annotation.PostConstruct;

import org.springframework.stereotype.Component;

import com.pilot.core.runtime.ClasspathSelfHeal;

import lombok.extern.slf4j.Slf4j;

/**
 * 源码态启动时给当前 classpath 里的 class 拍一份快照。
 *
 * <p>运行中的服务从 {@code target/classes} 加载类，agent 的构建失败会先删掉模块 class；没有快照时下一个
 * 懒加载就是 {@code NoClassDefFoundError}。jar 启动时 classpath 没有目录项，这里会自动是空操作。
 */
@Slf4j
@Component
public class RuntimeSnapshotInitializer {
    @PostConstruct
    void prepare() {
        int files = ClasspathSelfHeal.ensureSnapshot();
        if (files > 0) {
            log.info("已为 {} 个 class 建立启动快照：构建清空 target/classes 后会自动补回", files);
        }
    }
}
