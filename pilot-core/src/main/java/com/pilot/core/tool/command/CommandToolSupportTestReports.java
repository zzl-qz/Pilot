package com.pilot.core.tool.command;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * 构建测试 XML 报告嵌套沙箱核对工具：
 * 当 Maven/Gradle 测试 runner 将子进程 stderr 收进 XML 报告时，仅当全部新失败报告均命中嵌套沙箱特征才判定为环境限制
 */
final class CommandToolSupportTestReports {

    private static final int MAX_REPORT_FILES = 24; // 单次最多扫描的失败测试 XML 报告数
    private static final int MAX_REPORT_READ_BYTES = 256 * 1024; // 单份 XML 报告读取上限
    private static final long REPORT_MTIME_SKEW_MILLIS = 2_000L; // 兼容文件系统 mtime 颗粒度偏差
    private static final Pattern TEST_REPORT_FAIL_ATTR = Pattern.compile("(?:failures|errors)=\"[1-9][0-9]*\"");

    private CommandToolSupportTestReports() {
    }

    /**
     * 仅当本次运行新生成的全部失败测试 XML 报告均命中嵌套沙箱特征时才返回环境提示，绝不掩盖真实业务失败
     */
    static String nestedSandboxHintFromTestReports(Path workdir, Instant startedAt) {
        return Boolean.TRUE.equals(inspectFailingTestReports(workdir, startedAt))
            ? CommandToolSupport.NESTED_SANDBOX_HINT : "";
    }

    /**
     * 返回 Boolean.TRUE 表示全部新失败报告均因嵌套沙箱失败；Boolean.FALSE 表示存在真实业务失败；null 表示无新失败报告
     */
    static Boolean inspectFailingTestReports(Path workdir, Instant startedAt) {
        if (workdir == null || !Files.isDirectory(workdir)) {
            return null;
        }
        long minMtime = startedAt == null ? 0L : Math.max(0L, startedAt.toEpochMilli() - REPORT_MTIME_SKEW_MILLIS);
        int failingReports = 0;
        for (Path dir : findTestReportDirs(workdir)) {
            int blockedCount = countSandboxBlockedFailures(dir, minMtime);
            if (blockedCount < 0) return Boolean.FALSE;
            failingReports += blockedCount;
        }
        return failingReports > 0 ? Boolean.TRUE : null;
    }

    // 统计单个报告目录里因嵌套沙箱失败的报告数；只要发现哪怕 1 份不含沙箱特征的真实业务失败就返回 -1
    private static int countSandboxBlockedFailures(Path dir, long minMtime) {
        int failingReports = 0;
        for (Path xml : recentXmlReports(dir, minMtime)) {
            String text = readBounded(xml);
            if (!TEST_REPORT_FAIL_ATTR.matcher(text).find()) continue;
            failingReports++;
            if (CommandToolSupportSandbox.nestedSandboxHint(text, null).isEmpty()) return -1;
        }
        return failingReports;
    }

    // 收集工作区根目录及一级子模块下的 Maven/Gradle 测试报告目录
    private static List<Path> findTestReportDirs(Path workdir) {
        List<Path> found = new ArrayList<>();
        collectTestReportDirs(workdir, found);
        try (Stream<Path> children = Files.list(workdir)) {
            children.filter(Files::isDirectory).filter(p -> !isIgnoredSubdir(p.getFileName()))
                .forEach(child -> collectTestReportDirs(child, found));
        } catch (IOException | RuntimeException ignored) {
            return found;
        }
        return found;
    }

    // 检查单个模块根下常见的三类测试 XML 报告目录是否存在
    private static void collectTestReportDirs(Path moduleRoot, List<Path> found) {
        for (String rel : List.of("target/surefire-reports", "target/failsafe-reports", "build/test-results")) {
            Path candidate = moduleRoot.resolve(rel);
            if (Files.isDirectory(candidate)) {
                found.add(candidate);
            }
        }
    }

    private static boolean isIgnoredSubdir(Path name) {
        String n = name == null ? "." : name.toString();
        return n.startsWith(".") || "node_modules".equals(n) || "target".equals(n) || "build".equals(n);
    }

    // 找出本轮命令启动后新修改的 TEST-*.xml 报告（最多扫 24 份，防大仓报告堆积拖慢收尾）
    private static List<Path> recentXmlReports(Path dir, long minMtime) {
        List<Path> files = new ArrayList<>();
        try (Stream<Path> walk = Files.walk(dir, 2)) {
            walk.filter(Files::isRegularFile)
                .filter(p -> p.getFileName() != null && p.getFileName().toString().startsWith("TEST-")
                    && p.getFileName().toString().endsWith(".xml"))
                .filter(p -> modifiedAtLeast(p, minMtime)).limit(MAX_REPORT_FILES).forEach(files::add);
        } catch (IOException | RuntimeException ignored) {
            return List.of();
        }
        return files;
    }

    // 按修改时间过滤，避免把之前历史遗留的旧失败 XML 误算到本次运行头上
    private static boolean modifiedAtLeast(Path file, long minMtime) {
        try {
            return minMtime <= 0L || Files.getLastModifiedTime(file).toMillis() >= minMtime;
        } catch (IOException ignored) {
            return false;
        }
    }

    // 限量读取单份 XML（上限 256 KiB）防止超大日志 XML 撑爆堆内存
    private static String readBounded(Path file) {
        try (InputStream in = Files.newInputStream(file)) {
            return new String(in.readNBytes(MAX_REPORT_READ_BYTES), StandardCharsets.UTF_8);
        } catch (IOException ignored) {
            return "";
        }
    }
}
