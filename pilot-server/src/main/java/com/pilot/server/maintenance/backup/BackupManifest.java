package com.pilot.server.maintenance.backup;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;

import com.pilot.core.util.FileTrees;
import com.pilot.core.util.Sha256;
import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import lombok.Getter;

/**
 * 备份发布、核验和恢复共用的清单规则与跨平台路径校验工具。
 */
final class BackupManifest {

    static final String FILE = "manifest.json"; // 备份清单文件名
    static final String COMPLETE = "COMPLETE"; // 发布完成标记文件名
    static final String DATABASE = "pilot.db"; // SQLite 快照文件名
    static final String VERSION = "4"; // 当前清单格式版本

    private static final Pattern NONPORTABLE = Pattern.compile("[<>:\"\\\\|?*\\p{Cntrl}]"); // 跨平台非法路径字符
    private static final Pattern WINDOWS_DEVICE =
        Pattern.compile("(?i)(CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9])(?:\\..*)?"); // Windows 保留设备名

    @Getter
    static class Check {

        private final int files; // 已核验的清单文件数
        private final List<String> failures; // 校验失败原因列表

        Check(int files, List<String> failures) {
            this.files = files;
            this.failures = Copies.list(failures);
        }

        boolean valid() {
            return failures.isEmpty();
        }
    }

    private BackupManifest() {
    }

    /** 备份列表里跳过没写完或清单已损坏的目录。 */
    static boolean published(Path directory, ObjectMapper mapper) {
        try {
            readPublished(directory, mapper);
            return true;
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    /** 清单和目录名要对得上，还得有最后写入的完成标记。 */
    static JsonNode readPublished(Path directory, ObjectMapper mapper) throws IOException {
        Checks.isTrue(Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)
            && !directory.getFileName().toString().startsWith("."), () -> new IOException("备份目录尚未发布"));
        JsonNode manifest = read(directory, mapper);
        Checks.isTrue(directory.getFileName().toString().equals(manifest.path("id").asText()),
            () -> new IOException("备份目录与清单标识不匹配"));
        // 中断时可能留了个空文件，只有能读出时间才算写完。
        Path marker = directory.resolve(COMPLETE);
        Checks.isTrue(Files.isRegularFile(marker, LinkOption.NOFOLLOW_LINKS), () -> new IOException("备份缺少完成标记"));
        try {
            Instant.parse(Files.readString(marker));
        } catch (RuntimeException e) {
            throw new IOException("备份完成标记无效", e);
        }
        return manifest;
    }

    /** 确认清单版本和文件列表可用，具体文件留到校验时逐项查。 */
    static JsonNode read(Path directory, ObjectMapper mapper) throws IOException {
        Path file = directory.resolve(FILE);
        Checks.isTrue(Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS), () -> new IOException("缺少备份清单"));
        JsonNode manifest = mapper.readTree(Files.readString(file));
        Checks.isTrue(manifest != null && VERSION.equals(version(manifest)) && manifest.path("files").isArray()
            && !manifest.path("files").isEmpty(), () -> new IOException("备份清单版本或文件列表无效"));
        return manifest;
    }

    static String version(JsonNode manifest) {
        return manifest.path("schemaVersion").asText("");
    }

    /** 不光检查清单里有没有缺文件，也要反过来查目录里有没有多出文件。 */
    static Check verify(Path directory, JsonNode manifest) throws IOException {
        Set<Path> listed = new HashSet<>();
        List<String> failures = new ArrayList<>();
        // 逐条核对清单中的路径合法性、文件大小与 SHA-256
        for (JsonNode item : manifest.path("files")) {
            String name = item.path("path").asText("");
            Path relative;
            try {
                relative = relative(name);
            } catch (RuntimeException | IOException e) {
                failures.add("清单路径无效: " + name);
                continue;
            }
            if (relative.equals(Path.of(FILE)) || relative.equals(Path.of(COMPLETE)) || !listed.add(relative)) {
                failures.add("清单路径重复或保留: " + name);
                continue;
            }
            Path file = directory.resolve(relative);
            if (!regularFile(directory, relative)) {
                failures.add("文件缺失或路径包含链接: " + name);
                continue;
            }
            long expected = item.path("bytes").asLong(-1);
            if (expected < 0 || Files.size(file) != expected) {
                failures.add("文件大小不匹配: " + name);
                continue;
            }
            if (!item.path("sha256").asText("").equals(sha256(file))) {
                failures.add("SHA-256 不匹配: " + name);
            }
        }
        String storage = manifest.path("storage").asText("");
        boolean database = listed.contains(Path.of(DATABASE));
        if (!(storage.equals("sqlite") && database || storage.equals("files") && !database)) {
            failures.add("备份存储类型与数据库文件不匹配");
        }
        // 反向扫描目录，拦截未登记在清单中的多余文件
        try (Stream<Path> walk = Files.walk(directory)) {
            walk.filter(path -> !Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)).map(directory::relativize)
                .filter(path -> !path.equals(Path.of(FILE)) && !path.equals(Path.of(COMPLETE)))
                .filter(path -> !listed.contains(path))
                .forEach(path -> failures.add("文件未列入清单: " + portable(path)));
        }
        return new Check(listed.size(), failures);
    }

    /** 备份可能拿到另一台机器上恢复，路径里不能混入设备名、空段或结尾的点。 */
    static Path relative(String name) throws IOException {
        List<String> parts = List.of(name.split("/", -1));
        Checks.isTrue(
            !parts.stream()
                .anyMatch(part -> part.isEmpty() || part.endsWith(".") || part.endsWith(" ")
                    || NONPORTABLE.matcher(part).find() || WINDOWS_DEVICE.matcher(part).matches()),
            () -> new IOException("无效的备份相对路径: " + name));
        Path path = Path.of(name);
        Checks.isTrue(!path.isAbsolute() && portable(path).equals(name), () -> new IOException("无效的备份相对路径: " + name));
        return path;
    }

    /** 支持 POSIX 权限时，建目录的同时就把访问限制给当前用户。 */
    static Path privateDirectories(Path directory) throws IOException {
        try {
            return Files.createDirectories(directory,
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        } catch (UnsupportedOperationException e) {
            return Files.createDirectories(directory);
        }
    }

    /** 文件本身没问题也可能通过上级目录跳到别处，所以每一层都要检查。 */
    static boolean regularFile(Path root, Path relative) {
        Path current = root;
        for (Path part : relative) {
            current = current.resolve(part);
            if (Files.isSymbolicLink(current)) {
                return false;
            }
        }
        return Files.isRegularFile(current, LinkOption.NOFOLLOW_LINKS);
    }

    static String portable(Path path) {
        return StreamSupport.stream(path.spliterator(), false).map(Path::toString).collect(Collectors.joining("/"));
    }

    static String sha256(Path file) throws IOException {
        return Sha256.hex(file);
    }

    static boolean matches(Path file, JsonNode entry) throws IOException {
        return Files.size(file) == entry.path("bytes").asLong(-1)
            && entry.path("sha256").asText("").equals(sha256(file));
    }

    static void deleteTree(Path root) throws IOException {
        FileTrees.delete(root);
    }
}
