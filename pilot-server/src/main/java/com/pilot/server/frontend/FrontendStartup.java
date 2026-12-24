package com.pilot.server.frontend;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.CodeSource;
import java.util.Map;
import java.util.stream.Stream;

import com.pilot.core.runtime.ExecutablePath;
import com.pilot.core.util.HostOs;
import com.pilot.kit.util.Checks;
import com.pilot.server.runtime.SourceLayout;

/**
 * 源码开发态启动入口辅助工具：在 IDE 直接运行 main 时补齐前端依赖检查与按需构建。
 */
public final class FrontendStartup {

    private static final String PREPARE_PROPERTY = "pilot.frontend.prepare"; // 前端启动构建开关系统属性键

    private FrontendStartup() {
    }

    /** 开发态按需执行前端构建脚本；打包态或显式关闭时直接跳过 */
    public static void prepare() {
        if (!runningFromClasses() || !Boolean.parseBoolean(System.getProperty(PREPARE_PROPERTY, "true"))) {
            return;
        }
        Path root = SourceLayout.frontendRoot(SourceLayout.workingDirectory());
        if (root == null) {
            return;
        }

        // 将命中的 Node 目录置顶到跨平台 PATH，确保子脚本使用同一 Node 运行时
        Path frontend = SourceLayout.frontendDirectory(root);
        Path node = findNode(root);
        ProcessBuilder builder = new ProcessBuilder(node.toString(), "scripts/build.mjs", "--if-needed")
            .directory(frontend.toFile()).inheritIO();
        Map<String, String> environment = builder.environment();
        String pathKey = ExecutablePath.key(environment);
        environment.put(pathKey, node.getParent() + File.pathSeparator + ExecutablePath.inherited(environment));

        try {
            Process process = builder.start();
            try {
                int code = process.waitFor();
                Checks.isTrue(code == 0, () -> new IllegalStateException("前端准备失败（退出码 " + code + "），请修复上方错误后重试。"));
            } catch (InterruptedException e) {
                process.destroy();
                Thread.currentThread().interrupt();
                throw new IllegalStateException("前端准备已中断。", e);
            }
        } catch (IOException e) {
            throw new IllegalStateException("无法启动前端构建，请检查 Node.js 安装。", e);
        }
    }

    /** 判断当前服务端是否从源码编译输出目录加载（开发态） */
    public static boolean runningFromClasses() {
        return SourceLayout.runningFromClasses(FrontendStartup.class);
    }

    static boolean runningFromClasses(CodeSource source) {
        return SourceLayout.runningFromClasses(source);
    }

    /** Spring Boot 4 的 jar:nested: 地址也能被解析成目录，只有 file: 目录才视为开发态 */
    static boolean isDevelopmentLocation(String location) {
        return SourceLayout.isDevelopmentLocation(location);
    }

    /** 开发机先用 PATH 里的 Node，找不到再试项目自带的版本。 */
    private static Path findNode(Path root) {
        String executable = HostOs.isWindows() ? "node.exe" : "node";
        Path bundled = SourceLayout.bundledRuntime(root).resolve("node");
        Stream<Path> directories = ExecutablePath.directories(ExecutablePath.inherited(System.getenv()));
        return ExecutablePath.candidates(Stream.concat(directories, Stream.of(bundled)), executable)
            .map(path -> path.toAbsolutePath().normalize()).filter(Files::isRegularFile).filter(Files::isExecutable)
            .findFirst().orElseThrow(() -> new IllegalStateException("找不到 Node.js，请先安装 Node.js 或运行源码启动脚本。"));
    }
}
