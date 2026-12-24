package com.pilot.server.skill;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import com.pilot.core.http.PublicHttpUrls;
import com.pilot.kit.util.Checks;

/**
 * 本机 Git 浅克隆与稀疏检出执行器：隔离钩子、协议与宿主机凭据助手，并对执行时长和暂存磁盘预算设限。
 */
class SkillGitCloner implements SkillInstallService.Cloner {

    private static final long CLONE_TIMEOUT_SECONDS = 60L; // Git 克隆总超时时长（秒）
    private static final long POLL_INTERVAL_MILLIS = 250L; // 进程轮询等待间隔（毫秒）
    private static final long READER_JOIN_MILLIS = 1000L; // 等待输出读取线程结束的超时（毫秒）
    private static final int MAX_OUTPUT_BYTES = 4096; // 用于诊断错误的最大输出字节数
    private static final int MAX_DISK_FILES = 10000; // Git 暂存目录允许的最大文件数
    private static final long MAX_DISK_BYTES = 128L * 1024 * 1024; // Git 暂存目录允许的最大体积
    private static final Pattern COMMIT_SHA = Pattern.compile("[a-fA-F0-9]{40,64}"); // 完整提交哈希匹配

    @Override
    public void clone(String url, Path target) throws Exception {
        clone(url, target, null, "");
    }

    /** 按指定的分支或提交取技能，克隆、补取提交和检出共用同一个截止时间。 */
    @Override
    public void clone(String url, Path target, String ref, String path) throws Exception {
        boolean remoteHttp = url != null
            && (url.regionMatches(true, 0, "http://", 0, 7) || url.regionMatches(true, 0, "https://", 0, 8));
        validateRemoteHttp(url, remoteHttp);

        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(CLONE_TIMEOUT_SECONDS);
        Path hooks = Files.createDirectories(target.getParent().resolve(".empty-hooks"));
        boolean commit = ref != null && COMMIT_SHA.matcher(ref).matches();

        // 先执行无检出、无 blob 的浅克隆，再按需抓取提交与稀疏检出目标路径
        List<String> cloneArgs = new ArrayList<>(List.of("clone", "--depth", "1", "--single-branch", "--no-tags",
            "--filter=blob:none", "--no-checkout"));
        if (ref != null && !commit) {
            cloneArgs.addAll(List.of("--branch", ref));
        }
        cloneArgs.addAll(List.of("--", url, target.toString()));
        run(cloneArgs, hooks, target, deadline, remoteHttp);

        if (commit) {
            run(List.of("-C", target.toString(), "fetch", "--depth", "1", "origin", ref), hooks, target, deadline,
                remoteHttp);
        }
        if (path != null && !path.isEmpty()) {
            run(List.of("-C", target.toString(), "sparse-checkout", "set", "--cone", "--", path), hooks, target,
                deadline, remoteHttp);
        }
        run(List.of("-C", target.toString(), "checkout", "--detach", commit ? "FETCH_HEAD" : "HEAD"), hooks, target,
            deadline, remoteHttp);
    }

    /** 禁用交互式输入，等待 Git 结束期间持续检查时间和磁盘占用。 */
    private static void run(List<String> arguments, Path hooks, Path target, long deadline, boolean remoteHttp)
        throws Exception {
        List<String> command = new ArrayList<>(List.of("git", "-c", "core.hooksPath=" + hooks));
        if (remoteHttp) {
            // 禁止经 HTTP 重定向或子模块跳转到 file:// / ext::，并隔离宿主机 git 凭据助手
            command.addAll(List.of("-c", "protocol.file.allow=never", "-c", "protocol.ext.allow=never", "-c",
                "credential.helper="));
        }
        command.addAll(arguments);

        ProcessBuilder builder = new ProcessBuilder(command).redirectErrorStream(true);
        // 后台安装没有人能回答密码提示，要求 Git 和凭据管理器都不要弹出询问。
        builder.environment().put("GIT_TERMINAL_PROMPT", "0");
        builder.environment().put("GCM_INTERACTIVE", "Never");
        if (remoteHttp) {
            builder.environment().put("GIT_CONFIG_NOSYSTEM", "1");
            builder.environment().put("GIT_ALLOW_PROTOCOL", "http:https");
        }

        Process process;
        try {
            process = builder.start();
        } catch (IOException failure) {
            throw new SkillInstallService.InstallException("无法启动 Git，请安装 Git 或使用可直接下载的公共 GitHub 技能链接");
        }

        // 单独读走输出，避免 Git 的输出管道写满后停在原地等待读取。
        process.getOutputStream().close();
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        Thread reader = startOutputReader(process, output);
        try {
            // 下载过程中也要检查目录大小，不能等仓库全部拉完才发现空间超限。
            while (!process.waitFor(POLL_INTERVAL_MILLIS, TimeUnit.MILLISECONDS)) {
                Checks.isTrue(System.nanoTime() < deadline,
                    () -> new SkillInstallService.InstallException("Git 下载超时（60 秒），请检查网络或使用本机目录"));
                checkDiskBudget(target);
            }
            reader.join(READER_JOIN_MILLIS);
            if (process.exitValue() != 0) {
                synchronized (output) {
                    throw new SkillInstallService.InstallException(
                        "Git 下载失败：" + output.toString(StandardCharsets.UTF_8).strip());
                }
            }
            // 最后一次轮询到进程退出之间还可能写入文件，结束时再核对一次。
            checkDiskBudget(target);
        } finally {
            destroyProcessTree(process, reader);
        }
    }

    /** 远程仓库在交给 Git 之前还要确认实际指向允许访问的地址。 */
    private static void validateRemoteHttp(String url, boolean remoteHttp) {
        if (!remoteHttp) return;
        try {
            PublicHttpUrls.validate(URI.create(url));
        } catch (IOException | IllegalArgumentException e) {
            throw new SkillInstallService.InstallException("技能仓库地址被安全策略拒绝：" + e.getMessage());
        }
    }

    /** 边等进程边读输出，输出管道满了会让 Git 卡在那里。 */
    private static Thread startOutputReader(Process process, ByteArrayOutputStream output) {
        return Thread.ofVirtual().start(() -> {
            try (var stream = process.getInputStream()) {
                byte[] buffer = new byte[MAX_OUTPUT_BYTES];
                int count;
                while ((count = stream.read(buffer)) != -1) {
                    appendBounded(output, buffer, count);
                }
            } catch (IOException ignored) {
                // 进程退出或被中止时流会正常关闭
            }
        });
    }

    private static void appendBounded(ByteArrayOutputStream output, byte[] buffer, int count) {
        synchronized (output) {
            if (output.size() >= MAX_OUTPUT_BYTES) return;
            output.write(buffer, 0, Math.min(count, MAX_OUTPUT_BYTES - output.size()));
        }
    }

    /** 先结束 Git 拉起的子进程，再关掉读输出的线程。 */
    private static void destroyProcessTree(Process process, Thread reader) throws IOException {
        process.descendants().forEach(handle -> {
            if (handle.isAlive()) {
                handle.destroyForcibly();
            }
        });
        if (process.isAlive()) {
            process.destroyForcibly();
        }
        process.getInputStream().close();
        reader.interrupt();
    }

    private static void checkDiskBudget(Path target) throws IOException {
        if (!Files.exists(target)) return;
        try (var walk = Files.walk(target)) {
            verifyWalkBudget(walk.iterator());
        }
    }

    /** 按临时目录里实际生成的文件数量和大小判断是否还能继续下载。 */
    private static void verifyWalkBudget(Iterator<Path> iterator) throws IOException {
        long bytes = 0;
        int files = 0;
        while (iterator.hasNext()) {
            BasicFileAttributes attrs = readAttributesOrNull(iterator.next());
            if (attrs == null || !attrs.isRegularFile()) continue;
            files++;
            bytes += attrs.size();
            Checks.isTrue(files <= MAX_DISK_FILES && bytes <= MAX_DISK_BYTES,
                () -> new SkillInstallService.InstallException(
                    "Git 暂存超过 10000 文件 / 128MB 上限，请使用具体技能目录链接"));
        }
    }

    /** Git 下载时临时文件随时可能消失，遍历到已删除的文件时跳过它即可。 */
    private static BasicFileAttributes readAttributesOrNull(Path file) throws IOException {
        try {
            return Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        } catch (NoSuchFileException vanished) {
            return null;
        }
    }
}
