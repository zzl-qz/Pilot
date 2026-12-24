package com.pilot.server.maintenance.backup;

import java.io.IOException;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.context.ConfigurableApplicationContext;

import com.pilot.kit.util.Checks;
import com.pilot.server.attachment.AttachmentLimits;
import com.pilot.server.attachment.AttachmentService;
import com.pilot.server.store.PilotDataDir;
import com.pilot.server.store.SqliteStore;
import com.pilot.server.store.StorageHealthService;

import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * 离线维护命令行入口，在 Spring 容器和后台任务启动之前执行。
 */
public final class MaintenanceCli {

    private static final Set<String> OPTIONS =
        Set.of("data-dir", "backup", "database", "attachments", "workspace-map", "apply"); // 支持的命令行选项名
    private static final Pattern BACKUP_ID_PATTERN =
        Pattern.compile("[0-9]{8}-[0-9]{6}(?:-[0-9A-Za-z-]+)?"); // 备份目录标识格式

    private MaintenanceCli() {
    }

    public static int run(String[] args, PrintStream out, PrintStream err) {
        try {
            if (args.length == 0 || List.of("help", "--help").contains(args[0])) {
                out.println("maintenance backup|verify|restore|rollback --data-dir=目录 [--backup=备份目录或ID]");
                out.println("restore 默认预检，使用 --apply 执行。外置路径用 --database=文件、--attachments=目录。");
                out.println("备份可重复指定 --workspace=目录，恢复时使用 --workspace-map=JSON文件。");
                return 0;
            }
            List<Path> workspaces = new ArrayList<>();
            Map<String, String> flags = parse(Arrays.copyOfRange(args, 1, args.length), workspaces);
            Checks.isTrue(workspaces.isEmpty() || "backup".equals(args[0]),
                () -> new IllegalArgumentException("--workspace 只用于备份"));
            Path data = new PilotDataDir(flags.getOrDefault("data-dir", System.getenv("PILOT_DATA_DIR"))).root();
            Path database = path(flags.get("database"));
            Path attachments = path(flags.getOrDefault("attachments", System.getenv("PILOT_ATTACHMENTS_DIR")));
            ObjectMapper mapper = JsonMapper.builder().build();
            switch (args[0]) {
                case "backup" -> backup(data, database, attachments, workspaces, mapper, out);
                case "verify", "restore" -> verifyOrRestore(args[0], data, database, attachments, flags, mapper, out);
                case "rollback" -> rollback(data, database, attachments, mapper, out);
                default -> throw new IllegalArgumentException("未知维护命令：" + args[0]);
            }
            return 0;
        } catch (IOException | RuntimeException e) {
            err.println("维护操作失败：" + e.getMessage());
            return 1;
        }
    }

    /** 仅在服务正常启动时获取目录锁，并注册在容器 Bean 全部销毁后释放。 */
    public static void lockServer(ConfigurableApplicationContext context) {
        Checks.isNotNull(context, "context 不能为空");
        var environment = context.getEnvironment();
        Path root = new PilotDataDir(environment.getProperty("pilot.data.dir", "")).root();
        Path database = path(environment.getProperty("pilot.store.path"));
        Path attachments = path(environment.getProperty("pilot.attachments.dir"));
        try {
            DataDirectoryLock lock = DataDirectoryLock.acquire(root, database, attachments);
            try {
                new RestoreSwap(root, JsonMapper.builder().build()).requireReady();
            } catch (IOException | RuntimeException e) {
                lock.close();
                throw e;
            }
            DefaultListableBeanFactory factory = (DefaultListableBeanFactory)context.getBeanFactory();
            factory.registerSingleton("pilotDataDirectoryLock", lock);
            factory.registerDisposableBean("pilotDataDirectoryLock", lock::close);
        } catch (IOException e) {
            throw new UncheckedIOException(e.getMessage(), e);
        }
    }

    private static void backup(Path data, Path database, Path attachments, List<Path> workspaces, ObjectMapper mapper,
        PrintStream out) throws IOException {
        Path db = database == null ? data.resolve(BackupManifest.DATABASE) : database;
        Path input = attachments == null ? data.resolve("attachments") : attachments;
        try (var lock = DataDirectoryLock.acquire(data, db, input)) {
            new RestoreSwap(data, mapper).requireReady();
            PilotDataDir directory = new PilotDataDir(data.toString());
            var beans = new DefaultListableBeanFactory();
            beans.registerSingleton("store", SqliteStore.existing(db));
            var storageHealth = new StorageHealthService();
            var service = new BackupService(beans.getBeanProvider(SqliteStore.class), directory, mapper,
                new AttachmentService(input.toString(), directory, AttachmentLimits.defaults(), storageHealth),
                storageHealth);
            String defaultWorkspace = System.getenv("PILOT_WORKSPACE");
            if (defaultWorkspace != null && !defaultWorkspace.isBlank()) {
                service.useDefaultWorkspace(defaultWorkspace);
            }
            var result = service.backup(workspaces);
            Checks.isTrue(result.ok(), () -> new IOException(result.message()));
            out.println(result.message());
            out.println(result.directory());
            result.workspaces()
                .forEach(workspace -> out.println((workspace.included() ? "已打包 " : "外部依赖 ") + workspace.path()));
        }
    }

    private static void verifyOrRestore(String command, Path data, Path database, Path attachments,
        Map<String, String> flags, ObjectMapper mapper, PrintStream out) throws IOException {
        Path source = backupPath(data, flags.get("backup"));
        RestoreService restore = new RestoreService(mapper);
        var options =
            new RestoreService.Options(data, database, attachments, workspaceMap(flags.get("workspace-map"), mapper));
        if (!"restore".equals(command) || !flags.containsKey("apply")) {
            describe(out, restore.preflight(source, options));
            out.println("恢复预检通过");
            return;
        }
        var result = restore.restore(source, options);
        describe(out, result.getPlan());
        out.println("恢复完成。原数据保存在 " + result.getPrevious());
    }

    private static void rollback(Path data, Path database, Path attachments, ObjectMapper mapper, PrintStream out)
        throws IOException {
        try (var lock = DataDirectoryLock.acquire(data, database, attachments)) {
            boolean recovered = new RestoreSwap(data, mapper).rollback();
            out.println(recovered ? "已回滚上次未完成的恢复" : "没有需要回滚的恢复操作");
        }
    }

    private static void describe(PrintStream out, RestoreService.Plan plan) {
        out.println("数据目录 " + plan.getData());
        out.println("SQLite " + plan.getDatabase());
        out.println("附件目录 " + plan.getAttachments());
        plan.getNotices().forEach(out::println);
    }

    private static Path backupPath(Path data, String value) {
        Checks.isTrue(value != null && !value.isBlank(), () -> new IllegalArgumentException("请选择 --backup=备份目录或ID"));
        Path path = Path.of(value);
        return BACKUP_ID_PATTERN.matcher(value).matches() ? data.resolve("backups").resolve(path) : path;
    }

    private static Map<String, Path> workspaceMap(String file, ObjectMapper mapper) throws IOException {
        if (file == null) {
            return Map.of();
        }
        var json = mapper.readTree(Path.of(file).toFile());
        Checks.isTrue(json != null && json.isObject(), () -> new IOException("工作区映射必须是原路径到新路径的 JSON 对象"));
        Map<String, Path> result = new LinkedHashMap<>();
        for (String key : json.propertyNames()) {
            String target = json.get(key).asText("");
            Checks.isTrue(!key.isBlank() && !target.isBlank() && Path.of(target).isAbsolute(),
                () -> new IOException("工作区映射需要原路径和绝对目标路径"));
            result.put(key, Path.of(target));
        }
        return result;
    }

    private static Path path(String value) {
        return value == null || value.isBlank() ? null : Path.of(value).toAbsolutePath().normalize();
    }

    private static Map<String, String> parse(String[] args, List<Path> workspaces) {
        Map<String, String> values = new LinkedHashMap<>();
        for (String argument : args) {
            if (argument.startsWith("--workspace=")) {
                workspaces.add(Checks.isNotNull(path(argument.substring("--workspace=".length())),
                    () -> new IllegalArgumentException("--workspace 需要一个目录")));
                continue;
            }
            if ("--apply".equals(argument)) {
                values.put("apply", "true");
                continue;
            }
            int equals = argument.indexOf('=');
            Checks.isTrue(argument.startsWith("--") && equals > 2 && OPTIONS.contains(argument.substring(2, equals)),
                () -> new IllegalArgumentException("无效维护选项：" + argument));
            String key = argument.substring(2, equals);
            Checks.isTrue(
                !"apply".equals(key) && !argument.substring(equals + 1).isBlank()
                    && values.putIfAbsent(key, argument.substring(equals + 1)) == null,
                () -> new IllegalArgumentException("无效或重复的维护选项：" + key));
        }
        return values;
    }
}
