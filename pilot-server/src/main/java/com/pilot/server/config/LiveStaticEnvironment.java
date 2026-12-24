package com.pilot.server.config;

import java.nio.file.Path;
import java.util.Map;

import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;

import com.pilot.kit.util.Checks;
import com.pilot.server.runtime.SourceLayout;

/**
 * 源码开发态优先读取 pilot-web 源码目录下的静态资源，改后刷新即生效；打包 jar 态始终使用内置静态文件。
 */
public class LiveStaticEnvironment implements EnvironmentPostProcessor, Ordered {

    static final String LOCATIONS_KEY = "spring.web.resources.static-locations"; // Spring 静态资源目录配置键
    private static final String PROPERTY_SOURCE_NAME = "pilotLiveStatic"; // 开发态静态资源属性源名
    private static final String CLASSPATH_STATIC_LOCATIONS =
        "classpath:/META-INF/resources/,classpath:/resources/,classpath:/static/,classpath:/public/"; // classpath 兜底静态路径

    /** 本地从编译目录运行时直接读前端源码，用户配过静态目录就照原配置走。 */
    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        Checks.isNotNull(environment, "environment 不能为空");
        if (!SourceLayout.runningFromClasses(LiveStaticEnvironment.class) || environment.containsProperty(LOCATIONS_KEY)
            || environment.containsProperty(LOCATIONS_KEY + "[0]")) {
            return;
        }
        Path source = findStaticSource();
        if (source == null) {
            return;
        }
        String location = source.toUri().toString();
        if (!location.endsWith("/")) {
            location = location + "/";
        }

        // 源码目录放最前，classpath 留作兜底，不影响接口路径映射
        String locations = location + "," + CLASSPATH_STATIC_LOCATIONS;
        environment.getPropertySources()
            .addFirst(new MapPropertySource(PROPERTY_SOURCE_NAME, Map.of(LOCATIONS_KEY, locations)));
    }

    /** 从工作目录向上回溯定位前端静态源码目录，兼容仓库根或 pilot-server 子目录启动 */
    static Path findStaticSource() {
        return SourceLayout.staticSource(SourceLayout.workingDirectory());
    }

    @Override
    public int getOrder() {
        return Ordered.LOWEST_PRECEDENCE;
    }
}
