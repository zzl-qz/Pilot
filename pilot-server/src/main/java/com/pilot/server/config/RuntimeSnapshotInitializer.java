package com.pilot.server.config;

import jakarta.annotation.PostConstruct;

import org.springframework.stereotype.Component;

import com.pilot.core.runtime.ClasspathSelfHeal;

import lombok.extern.slf4j.Slf4j;

/**
 * 源码态启动时为当前 classpath 下的 class 文件建立快照，防止构建失败清空 target/classes 后懒加载触发 NoClassDefFoundError；
 * jar 启动时 classpath 无目录项，自动跳过。
 */
@Slf4j
@Component
public class RuntimeSnapshotInitializer {

    /** 启动时留存一份编译好的类文件，运行期间重新构建项目时还能补回被清掉的类。 */
    @PostConstruct
    void prepare() {
        int files = ClasspathSelfHeal.ensureSnapshot();
        if (files > 0) {
            log.info("已为 {} 个 class 建立启动快照：构建清空 target/classes 后会自动补回", files);
        }
    }
}
