package com.pilot.server.mobile.connection;

import java.nio.file.Path;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

import jakarta.annotation.PreDestroy;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import com.pilot.core.runtime.bootstrap.BootstrapPlatform;
import com.pilot.core.runtime.bootstrap.RuntimeEnvironment;
import com.pilot.core.runtime.bootstrap.SourceEnvironment;
import com.pilot.kit.util.Checks;
import com.pilot.server.runtime.SourceLayout;
import com.pilot.server.store.PilotDataDir;

/**
 * 手机连接运行环境管理器：仅在打开手机连接时按需检查已打包组件，不构建移动源码，原生修复在后台线程执行不阻塞 HTTP 请求。
 */
@Component
public class MobileEnvironment {

    /** 环境准备状态快照 */
    public record Status(String state, String message, boolean ready) {
    }

    @FunctionalInterface
    interface Preparation {
        SourceEnvironment.Mobile prepare(Path root, Path cache, String libraries, Consumer<String> progress)
            throws Exception;
    }

    private final Path cache; // 运行时引导缓存目录
    private final String libraries; // 显式配置的连接桥依赖目录
    private final boolean enabled; // 是否启用自动环境检查与补全
    private final Preparation preparation; // 环境准备执行回调
    private final ExecutorService worker =
        Executors.newSingleThreadExecutor(Thread.ofPlatform().daemon().name("pilot-environment-prepare").factory()); // 后台准备线程
    private volatile Status status; // 当前对外暴露的环境状态
    private volatile SourceEnvironment.Mobile prepared; // 已准备就绪的移动桥运行时结果
    private boolean preparing; // 是否已有环境准备任务在执行
    private boolean closed; // 服务是否已关闭

    @Autowired
    public MobileEnvironment(PilotDataDir data,
        @Value("${pilot.mobile.provision:${pilot.runtime.provision:true}}") boolean enabled,
        @Value("${pilot.mobile.libraries:}") String libraries) {
        this(data, enabled, libraries,
            (root, cacheDir, configured,
                progress) -> new SourceEnvironment(root, cacheDir, !RuntimeEnvironment.offline(), progress)
                    .prepareMobile(configured.isBlank() ? null : Path.of(configured)));
    }

    /** 先定好组件缓存位置，真正打开手机连接时再检查环境。 */
    MobileEnvironment(PilotDataDir data, boolean enabled, String libraries, Preparation preparation) {
        Checks.isNotNull(data, "data 不能为空");
        Checks.isNotNull(preparation, "preparation 不能为空");
        String custom = System.getenv(RuntimeEnvironment.BOOTSTRAP_DIR);
        Path current = SourceLayout.workingDirectory();
        this.cache = custom == null || custom.isBlank() ? defaultCache(current, data.root()) : Path.of(custom);
        this.libraries = libraries == null ? "" : libraries;
        this.enabled = enabled;
        this.preparation = preparation;
        this.status = enabled ? new Status("unchecked", "打开手机连接后检查已打包组件", false) : new Status("disabled", "已关闭自动环境补全", true);
    }

    /** 首次访问时触发一次异步环境检查 */
    public synchronized void ensureChecked() {
        if ("unchecked".equals(status.state())) {
            repair();
        }
    }

    /** 返回当前环境准备状态快照 */
    public Status status() {
        return status;
    }

    /** 返回已准备完成的运行环境路径信息（未完成时为 null） */
    public SourceEnvironment.Mobile prepared() {
        return prepared;
    }

    /** 在后台线程异步检查并补全手机连接运行环境；重复触发共享同一次执行 */
    public synchronized void repair() {
        if (!enabled || preparing || closed) {
            return;
        }
        preparing = true;
        status = new Status("preparing", "正在检查与补全手机连接环境", false);
        worker.submit(() -> {
            try {
                Path root = SourceLayout.mobileRoot(SourceLayout.workingDirectory());
                SourceEnvironment.Mobile result = preparation.prepare(root, cache, libraries,
                    message -> status = new Status("preparing", message, false));
                complete(result);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                failed("环境准备已中断，可稍后重新检查");
            } catch (Exception e) {
                // 路径与下载认证可能出现在原始异常中；前端只接收受控的处理说明
                failed("环境自动补全未完成，请检查网络、缓存目录权限或系统授权后重试");
            }
        });
    }

    /** 关闭环境管理器并中断后台准备线程 */
    @PreDestroy
    public synchronized void close() {
        closed = true;
        worker.shutdownNow();
    }

    static Path defaultCache(Path current, Path data) {
        Path root = current.toAbsolutePath().normalize();
        Path base = data.toAbsolutePath().normalize().equals(SourceLayout.localData(root))
            ? SourceLayout.localData(SourceLayout.mobileRoot(root)) : data;
        return base.resolve("bootstrap");
    }

    /** Windows x64 准备好 Java 后先让后续进程能找到它，再发布就绪状态。 */
    private synchronized void complete(SourceEnvironment.Mobile result) {
        prepared = result;
        if (result.ready() && result.javaHome() != null && BootstrapPlatform.current().windows()
            && "x64".equals(BootstrapPlatform.current().arch())) {
            RuntimeEnvironment.publishMobileBin(result.javaHome().resolve("bin"));
        }
        preparing = false;
        status = new Status(result.ready() ? "ready" : "failed", result.message(), result.ready());
    }

    private synchronized void failed(String message) {
        preparing = false;
        status = new Status("failed", message, false);
    }
}
