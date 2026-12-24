package com.pilot.core.exec;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.runtime.bootstrap.BootstrapPlatform;
import com.pilot.core.util.HostOs;

class ProcessSupportTest {
    @TempDir
    Path directory;

    @Test
    void drainsLargeOutputAndRetainsOnlyTheRequestedPrefix() throws Exception {
        var output = ProcessSupport.captureUtf8(child("output"), Duration.ofSeconds(10), 16);
        assertEquals(7, output.exitCode());
        assertEquals("x".repeat(16), output.output());
        assertEquals(7, ProcessSupport.runDiscarded(child("output"), Duration.ofSeconds(10)));
    }

    @Test
    void localBackendDrainsAfterOutputLimitWithoutFailingTheChild() {
        var request = new ExecutionRequest(child("output").command().stream().toList(), "", directory, directory,
            Map.of(), false, new ExecutionLimits(10, 1_024, 64, 1, 8));
        var result = new LocalExecutionBackend(null).run(request);
        assertEquals(7, result.exitCode());
        assertEquals(1_024, result.output().length());
        Assertions.assertTrue(result.truncated());
    }

    @Test
    void timesOutWithoutWaitingForOutputToClose() {
        assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
            assertThrows(TimeoutException.class,
                () -> ProcessSupport.captureUtf8(child("sleep"), Duration.ofMillis(400), 64));
            assertThrows(TimeoutException.class,
                () -> ProcessSupport.runDiscarded(child("sleep"), Duration.ofMillis(400)));
        });
    }

    @Test
    void propagatesLaunchFailure() {
        assertThrows(IOException.class,
            () -> ProcessSupport.captureUtf8(new ProcessBuilder(directory.resolve("missing-command").toString()),
                Duration.ofSeconds(1), 64));
    }

    @Test
    void decodesUtf8OutputAsIs() {
        assertEquals("不是内部或外部命令", ProcessSupport.decode("不是内部或外部命令".getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void fallsBackToGbkWhenOutputIsNotUtf8() {
        byte[] gbk = "不是内部或外部命令".getBytes(Charset.forName("GBK"));
        assertEquals("不是内部或外部命令", ProcessSupport.decode(gbk));
    }

    @Test
    void keepsUtf8TextWhoseLastCharacterWasCutOffByTheByteLimit() {
        byte[] full = "构建通过".getBytes(StandardCharsets.UTF_8);
        assertEquals("构建通", ProcessSupport.decode(Arrays.copyOf(full, full.length - 1)));
        assertEquals("构建通", ProcessSupport.decode(Arrays.copyOf(full, full.length - 2)));
        assertEquals("构建通", ProcessSupport.decode(Arrays.copyOf(full, full.length - 3)));
    }

    @Test
    void decodesEmptyAndMissingOutputToEmptyText() {
        assertEquals("", ProcessSupport.decode(null));
        assertEquals("", ProcessSupport.decode(new byte[0]));
    }

    @Test
    void malformedUtf8NeverFailsDecoding() {
        Assertions.assertDoesNotThrow(() -> ProcessSupport.decode(new byte[] {(byte)0xC3, 0x28}));
    }

    @Test
    void capturesStdoutDiscardingStderrFeedsStdinAndTerminatesGracefully() throws Exception {
        var stdoutOnly = ProcessSupport.captureStdoutUtf8(child("stderr-and-stdout"), Duration.ofSeconds(10), 1024);
        assertEquals(0, stdoutOnly.exitCode());
        assertEquals("out-only", stdoutOnly.output());

        var echoed = ProcessSupport.captureUtf8WithStdin(child("echo-stdin"),
            "hello-stdin".getBytes(StandardCharsets.UTF_8), Duration.ofSeconds(10), 1024);
        assertEquals(0, echoed.exitCode());
        assertEquals("hello-stdin", echoed.output());

        Process sleeper = child("sleep").start();
        ProcessSupport.terminateGracefully(sleeper, Duration.ofMillis(200));
        Assertions.assertFalse(sleeper.isAlive());
    }

    @Test
    void captureStdoutWithStdinDiscardsStderrAndHandlesLargeConcurrentPipesWithoutDeadlock() {
        assertTimeoutPreemptively(Duration.ofSeconds(10), () -> {
            byte[] nulInput = "a.log\0b.tmp\0".getBytes(StandardCharsets.UTF_8);
            var clean = ProcessSupport.captureStdoutUtf8WithStdin(child("echo-stdin-with-stderr"), nulInput,
                Duration.ofSeconds(10), 1024);
            assertEquals(0, clean.exitCode());
            assertEquals("a.log\0b.tmp\0", clean.output());

            byte[] large = "0123456789abcdef".repeat(16_384).getBytes(StandardCharsets.UTF_8);
            var echoed =
                ProcessSupport.captureUtf8WithStdin(child("echo-stdin-streaming"), large, Duration.ofSeconds(10), 4096);
            assertEquals(0, echoed.exitCode());
            assertEquals(4096, echoed.output().length());
            assertEquals("0123456789abcdef".repeat(256), echoed.output());
        });
    }

    @Test
    void terminateGracefullyReapsStubbornGrandchildEvenWhenParentExitsOnTerm() throws Exception {
        Assumptions.assumeFalse(HostOs.isWindows(), "POSIX 孙进程防孤儿测试");
        Path pidFile = directory.resolve("grandchild.pid");
        // 子进程忽略 SIGTERM 后挂起，父 shell 收到 SIGTERM 立刻退出——验证 terminateGracefully 不会因父退出而放生孙进程
        Process parent = new ProcessBuilder("/bin/sh", "-c",
            "python3 -c \"import signal, time; signal.signal(signal.SIGTERM, signal.SIG_IGN); time.sleep(30)\" & "
                + "echo $! > \"" + pidFile + "\"; wait")
            .start();
        long deadline = System.currentTimeMillis() + 5_000L;
        while ((!Files.exists(pidFile) || Files.readString(pidFile).isBlank())
            && System.currentTimeMillis() < deadline) {
            Thread.sleep(30);
        }
        long grandPid = Long.parseLong(Files.readString(pidFile).strip());
        Optional<ProcessHandle> grandHandle = ProcessHandle.of(grandPid);
        Assumptions.assumeTrue(grandHandle.isPresent() && grandHandle.get().isAlive());
        try {
            ProcessSupport.terminateGracefully(parent, Duration.ofMillis(250));
            long waitDead = System.currentTimeMillis() + 3_000L;
            while (grandHandle.get().isAlive() && System.currentTimeMillis() < waitDead) {
                Thread.sleep(30);
            }
            Assertions.assertFalse(parent.isAlive(), "父进程必须已终止");
            Assertions.assertFalse(grandHandle.get().isAlive(), "忽略 SIGTERM 的孙进程必须被强制回收，不得泄漏为孤儿");
        } finally {
            grandHandle.ifPresent(ProcessHandle::destroyForcibly);
            parent.destroyForcibly();
        }
    }

    @Test
    void localBackendAwaitPreservesInterruptFlagAndClosesOutputStream() {
        AtomicBoolean closed = new AtomicBoolean(false);
        CompletableFuture<LocalExecutionBackend.Captured> pending = new CompletableFuture<>();
        Process stub = new Process() {
            @Override
            public OutputStream getOutputStream() {
                return new ByteArrayOutputStream();
            }

            @Override
            public InputStream getInputStream() {
                return new ByteArrayInputStream(new byte[0]) {
                    @Override
                    public void close() throws IOException {
                        closed.set(true);
                        super.close();
                    }
                };
            }

            @Override
            public InputStream getErrorStream() {
                return InputStream.nullInputStream();
            }

            @Override
            public int waitFor() {
                return 0;
            }

            @Override
            public int exitValue() {
                return 0;
            }

            @Override
            public void destroy() {
            }
        };

        Thread.currentThread().interrupt();
        try {
            LocalExecutionBackend.Captured captured = LocalExecutionBackend.await(pending, stub);
            Assertions.assertTrue(Thread.currentThread().isInterrupted(), "await 捕获 InterruptedException 后必须恢复线程中断位");
            Assertions.assertTrue(closed.get(), "中断收尾必须关闭残留输出流");
            Assertions.assertTrue(pending.isCancelled(), "中断收尾必须取消未完成的读输出任务");
            assertEquals("", captured.getText());
            Assertions.assertFalse(captured.isTruncated());
        } finally {
            Thread.interrupted();
        }
    }

    private ProcessBuilder child(String mode) {
        Path java = Path.of(System.getProperty("java.home"), "bin", BootstrapPlatform.current().executable("java"));
        return new ProcessBuilder(java.toString(), "-cp", System.getProperty("java.class.path"), Child.class.getName(),
            mode);
    }

    public static class Child {
        public static void main(String[] args) throws Exception {
            if ("sleep".equals(args[0])) {
                Thread.sleep(Duration.ofSeconds(30));
            }
            if ("stderr-and-stdout".equals(args[0])) {
                System.err.print("noise-stderr");
                System.out.print("out-only");
                return;
            }
            if ("echo-stdin".equals(args[0])) {
                System.out.write(System.in.readAllBytes());
                System.out.flush();
                return;
            }
            if ("echo-stdin-with-stderr".equals(args[0])) {
                System.err.print("warning: noisy stderr\n");
                System.out.write(System.in.readAllBytes());
                System.out.flush();
                return;
            }
            if ("echo-stdin-streaming".equals(args[0])) {
                System.in.transferTo(System.out);
                System.out.flush();
                return;
            }
            System.out.print("x".repeat(1_000_000));
            System.exit(7);
        }
    }
}
