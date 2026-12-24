package com.pilot.core.tool.command;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import com.pilot.core.exec.ProcessSupport;
import com.pilot.core.message.ToolNames;
import com.pilot.core.runtime.ExecutablePath;
import com.pilot.core.tool.BoundTool;
import com.pilot.core.util.FileTrees;
import com.pilot.core.util.HostOs;
import com.pilot.core.workspace.PathValidator;
import com.pilot.kit.schema.Param;
import com.pilot.kit.tool.ToolMeta;
import com.pilot.kit.util.Checks;
import com.pilot.kit.wire.Jsons;

import tools.jackson.databind.ObjectMapper;

/**
 * 在明确批准后准备工作区私有 Python 环境；固定来源与配方，不接受任意安装命令
 */
@ToolMeta(name = ToolNames.PREPARE_RUNTIME)
public class PrepareRuntimeTool extends BoundTool<PrepareRuntimeTool.Args> {

    public record Args(@Param(desc = "plan 查看计划、prepare 创建环境、cleanup 清理环境", enumValues = {
        "plan", "prepare", "cleanup"}) String action,
        @Param(desc = "依赖配方", required = false, enumValues = {"excel", "slides", "documents"}) String recipe,
        @Param(desc = "cleanup 要清理的环境 ID", required = false) String env_id) {
    }

    @FunctionalInterface
    public interface Runner {
        int run(List<String> command, Path workdir, Path log) throws Exception;
    }

    private static final ObjectMapper MAPPER = Jsons.mapper();
    private static final Pattern ENV_ID_PATTERN = Pattern.compile("env_[a-f0-9-]{36}"); // 合法环境目录 ID 格式
    private static final String STATUS_FILE = "status.txt"; // 排查用状态标记文件，不供程序回读
    private static final String STATUS_PREPARING = "PREPARING";
    private static final String STATUS_READY = "READY";
    private static final String STATUS_CLEANED = "CLEANED";
    private static final String STATUS_FAILED_PREFIX = "FAILED: ";
    private static final Map<String, String> PACKAGES =
        Map.of("excel", "openpyxl==3.1.5", "slides", "python-pptx==1.0.2", "documents", "python-docx==1.2.0");
    private static final Map<String, String> VERIFY_MODULES =
        Map.of("excel", "openpyxl", "slides", "pptx", "documents", "docx");

    private final PathValidator paths; // 工作区路径校验器
    private final Runner runner; // 外部进程执行回调
    private final List<String> python; // 已探测到的宿主机 Python 命令
    private final boolean windows; // 是否 Windows 平台布局

    public PrepareRuntimeTool(PathValidator paths) {
        this(paths, HostOs.isWindows());
    }

    private PrepareRuntimeTool(PathValidator paths, boolean windows) {
        this(paths, PrepareRuntimeTool::runProcess, findPython(System.getenv("PATH"), windows), windows);
    }

    public PrepareRuntimeTool(PathValidator paths, Runner runner, List<String> python, boolean windows) {
        super(Args.class);
        this.paths = Checks.isNotNull(paths, "路径校验器不能为空");
        this.runner = Checks.isNotNull(runner, "命令执行器不能为空");
        this.python = List.copyOf(Checks.isNotNull(python, "Python 命令列表不能为空"));
        this.windows = windows;
    }

    @Override
    public String description() {
        return "先 action=plan 查看配方、来源、固定版本、目录和影响；prepare 在用户确认后创建工作区私有 venv 并安装固定依赖，失败清理环境、保留日志。无需 Python 时优先使用内置 office 工具。cleanup 仅删除本工具生成的 env_id，仍需确认。虚拟环境不是 OS 沙箱。";
    }

    @Override
    public boolean readOnly(Map<String, Object> args) {
        return "plan".equals(args.get("action"));
    }

    @Override
    public boolean confirm(Map<String, Object> args) {
        return args != null && List.of("prepare", "cleanup").contains(String.valueOf(args.get("action")));
    }

    @Override
    public String approvalDescription(Map<String, Object> args) {
        if ("cleanup".equals(args.get("action"))) {
            return "删除 Pilot 生成的任务依赖环境 " + args.get("env_id") + "；保留 manifest 和日志，不删除用户产物。";
        }
        String recipe = String.valueOf(args.get("recipe"));
        return PACKAGES.containsKey(recipe) ? plan(recipe) : "未知环境配方，执行时将拒绝：" + recipe;
    }

    // 分派 plan / prepare / cleanup 动作；prepare 失败时自动删掉半成品 venv 并保留日志便于排查
    @Override
    public String execute(Args args) {
        Path bucket = null;
        String action = args == null ? null : args.action();
        String recipe = args == null ? null : args.recipe();
        try {
            // plan 只展示计划不改盘，cleanup 只删指定 env_id 的 venv
            if ("plan".equals(action)) {
                return plan(recipe);
            }
            if ("cleanup".equals(action)) {
                return executeCleanup(args.env_id());
            }

            // prepare 每次分配独立的 env_<uuid> 目录，避免覆盖或污染已有环境
            Checks.isTrue("prepare".equals(action), "未知 action");
            String details = plan(recipe);
            if (python.isEmpty()) {
                return "ERROR: 未发现 Python，可使用内置 office 工具或请用户安装 Python 后重试";
            }
            String id = "env_" + UUID.randomUUID();
            bucket = managedBucket(id);
            return executePrepare(bucket, id, recipe, details);
        } catch (Exception e) {
            String cleanupError = cleanupFailedPrepare(bucket, action, e);
            if (cleanupError != null) return cleanupError;
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            return "ERROR: 环境准备未完成：" + e.getMessage() + (bucket == null ? "" : "；日志=" + paths.display(bucket));
        }
    }

    // prepare 失败时清理未就绪的 venv 目录并写 FAILED 状态，保留 manifest 与日志不留脏环境
    private static String cleanupFailedPrepare(Path bucket, String action, Exception failure) {
        if (bucket == null || "cleanup".equals(action)) return null;
        try {
            FileTrees.deleteIfExists(bucket.resolve("venv"));
            mark(bucket, STATUS_FAILED_PREFIX + failure.getMessage());
            return null;
        } catch (Exception cleanup) {
            return "ERROR: " + failure.getMessage() + "；清理未成功：" + cleanup.getMessage() + "；检查 " + bucket;
        }
    }

    // 在 PATH 中探测宿主机 Python（Windows 优先 python.exe 再退回 py.exe -3，Unix 优先 python3）
    static List<String> findPython(String path, boolean windows) {
        Stream<Path> directories = ExecutablePath.directories(path);
        String primary = windows ? "python.exe" : "python3";
        String fallback = windows ? "py.exe" : "python";
        return ExecutablePath.candidates(directories, primary, fallback).filter(Files::isRegularFile)
            .filter(Files::isExecutable).findFirst()
            .map(candidate -> windows && candidate.getFileName().toString().equals(fallback)
                ? List.of(candidate.toString(), "-3") : List.of(candidate.toString()))
            .orElseGet(List::of);
    }

    // 生成给定配方的透明执行计划，同时用作审批弹窗说明
    private String plan(String recipe) {
        String dependency = Checks.isNotNull(PACKAGES.get(recipe), "未知配方");
        return "配方=" + recipe + "，依赖=" + dependency + "\n来源=https://pypi.org/simple（仅 wheel，拒绝源码构建）；传递依赖由安装报告记录版本和下载哈希。"
            + "\n执行=" + python + " -m venv --copies；仅写 " + paths.root().resolve(".pilot-task-envs")
            + " 下的新环境，不修改全局 PATH 或系统 Python。需要联网，安装后运行包导入检查。失败删除 venv，保留日志和状态；cleanup 可移除。"
            + (python.isEmpty() ? "\n当前未发现 Python；prepare 不会执行。可使用内置 office 或由用户安装 Python。" : "");
    }

    // 按 env_id 校验身份并清理对应 venv，保留 manifest.json 与日志文件作为审计记录
    private String executeCleanup(String id) throws IOException {
        Checks.isTrue(id != null && ENV_ID_PATTERN.matcher(id).matches(), "无效 env_id");
        Path bucket = managedBucket(id);
        Path manifest = bucket.resolve("manifest.json");
        Checks.isTrue(Files.isRegularFile(manifest), "找不到该环境的准备记录");
        FileTrees.deleteIfExists(bucket.resolve("venv"));
        mark(bucket, STATUS_CLEANED);
        return "已清理 " + id + "，保留准备记录与日志";
    }

    // 依次落盘 manifest、创建独立 venv、仅装预编译 wheel 并验证可正常 import
    private String executePrepare(Path bucket, String id, String recipe, String details) throws Exception {
        Files.createDirectories(bucket);
        Files.writeString(bucket.resolve("manifest.json"),
            MAPPER.writeValueAsString(Map.of("env_id", id, "recipe", recipe, "plan", details)));
        mark(bucket, STATUS_PREPARING);

        // 1. 创建隔离虚拟环境
        Path environment = bucket.resolve("venv");
        List<String> create = new ArrayList<>(python);
        create.addAll(List.of("-I", "-m", "venv", "--copies", environment.toString()));
        Checks.isTrue(runner.run(create, paths.root(), bucket.resolve("prepare.log")) == 0,
            () -> new IOException("venv 创建失败"));

        // 2. 从官方 PyPI 仅安装预编译 wheel
        Path executable = environment.resolve(windows ? "Scripts/python.exe" : "bin/python");
        List<String> install = List.of(executable.toString(), "-I", "-m", "pip", "--isolated",
            "--disable-pip-version-check", "install", "--no-input", "--no-cache-dir", "--only-binary=:all:",
            "--index-url", "https://pypi.org/simple", "--report", bucket.resolve("install-report.json").toString(),
            PACKAGES.get(recipe));
        Checks.isTrue(runner.run(install, paths.root(), bucket.resolve("install.log")) == 0,
            () -> new IOException("依赖安装失败"));

        // 3. 验证目标模块可正常导入
        String module = VERIFY_MODULES.get(recipe);
        Checks.isTrue(
            runner.run(List.of(executable.toString(), "-I", "-c", "import " + module + "; print('IMPORT_OK')"),
                paths.root(), bucket.resolve("verify.log")) == 0,
            () -> new IOException("依赖导入验证失败"));
        mark(bucket, STATUS_READY);
        return "环境准备并导入验证通过：env_id=" + id + "\nPython=" + executable + "\n记录=" + paths.display(bucket)
            + "；仅验证环境可用，尚未验证任务产物。";
    }

    // 定位环境桶目录并核对无符号链接重定向，防止写到工作区外部
    private Path managedBucket(String id) {
        Path lexical = paths.root().resolve(".pilot-task-envs").resolve(id).normalize();
        Path resolved = paths.resolve(".pilot-task-envs/" + id);
        Checks.isTrue(lexical.equals(resolved), "环境目录不能经符号链接重定向");
        return resolved;
    }

    private static void mark(Path bucket, String status) throws IOException {
        Files.writeString(bucket.resolve(STATUS_FILE), status);
    }

    // 启动受控 Python 子进程：先清除 PYTHONPATH/PYTHONHOME 防宿主环境串味，超时 180 秒强制回收进程树
    private static int runProcess(List<String> command, Path root, Path log) throws Exception {
        ProcessBuilder builder =
            new ProcessBuilder(command).directory(root.toFile()).redirectErrorStream(true).redirectOutput(log.toFile());
        builder.environment().remove("PYTHONPATH");
        builder.environment().remove("PYTHONHOME");

        // 无论正常退出还是超时/中断，finally 都兜底清理残留进程
        Process process = builder.start();
        try {
            Checks.isTrue(process.waitFor(180, TimeUnit.SECONDS), () -> new IOException("环境准备命令超时（180 秒）"));
            return process.exitValue();
        } finally {
            if (process.isAlive()) {
                ProcessSupport.terminate(process);
                process.waitFor(5, TimeUnit.SECONDS);
            }
        }
    }
}
