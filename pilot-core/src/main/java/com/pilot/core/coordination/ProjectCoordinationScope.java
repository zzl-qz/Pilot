package com.pilot.core.coordination;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import com.pilot.core.util.HostOs;
import com.pilot.kit.util.Checks;

/**
 * 协调范围：描述一个会话在跨会话协调中可见的全部目录集合与项目隔离边界。
 * 目录统一归一化为真实路径并去重折叠父子重叠，Windows 上按大小写不敏感比较；
 * 不同项目即便绑定同一目录也互不可见，无项目会话仅按自身主目录参与协调。
 */
public class ProjectCoordinationScope {

    private static final String SEPARATOR = "/"; // 统一路径比较分隔符

    private final String projectId; // 所属项目标识（无项目个人会话为 null）
    private final List<Directory> directories; // 规范化且去除嵌套冗余后的目录列表
    private final boolean caseInsensitive; // 路径比较是否忽略大小写

    /** 内部构造：保存项目边界、去重折叠后的目录列表和大小写语义 */
    private ProjectCoordinationScope(String projectId, List<Directory> directories, boolean caseInsensitive) {
        this.projectId = projectId;
        this.directories = List.copyOf(directories);
        this.caseInsensitive = caseInsensitive;
    }

    /**
     * 使用当前平台默认大小写规则构造协调范围；folders 为空时返回空范围
     */
    public static ProjectCoordinationScope of(String projectId, List<Path> folders) {
        return of(projectId, folders, windowsFileSystem());
    }

    /**
     * 按指定项目标识、目录列表与大小写语义构造协调范围
     */
    public static ProjectCoordinationScope of(String projectId, List<Path> folders, boolean caseInsensitive) {
        return new ProjectCoordinationScope(projectId, normalize(folders, caseInsensitive), caseInsensitive);
    }

    /**
     * 构造仅包含单个目录的无项目协调范围
     */
    public static ProjectCoordinationScope ofDirectory(Path directory) {
        return of(null, List.of(directory));
    }

    public static ProjectCoordinationScope ofDirectory(Path directory, boolean caseInsensitive) {
        return of(null, List.of(directory), caseInsensitive);
    }

    /**
     * 当前平台是否按 Windows 语义忽略路径大小写
     */
    public static boolean windowsFileSystem() {
        return HostOs.isWindows();
    }

    /**
     * 生成目录比较键：统一为 /、移除尾部多余分隔符，并在需要时折叠大小写
     */
    public static String directoryKey(Path directory, boolean caseInsensitive) {
        String text = directory.toString().replace('\\', '/');
        while (text.length() > 1 && text.endsWith(SEPARATOR)) {
            text = text.substring(0, text.length() - 1);
        }
        if (SEPARATOR.equals(text)) {
            return "";
        }
        return caseInsensitive ? text.toLowerCase(Locale.ROOT) : text;
    }

    /**
     * 归一化为真实路径：从最近已存在祖先取 real path 再拼接未创建后缀，兼顾符号链接与 Windows 短路径
     */
    public static Path canonical(Path path) {
        // 先转成规范绝对路径，沿着父目录往上找磁盘上还存在的最近祖先（用 NOFOLLOW 防坏链卡死）
        Path absolute = path.toAbsolutePath().normalize();
        Path existing = absolute;
        while (existing != null && !Files.exists(existing, LinkOption.NOFOLLOW_LINKS)) {
            existing = existing.getParent();
        }
        if (existing == null) {
            return absolute;
        }

        // 把存在的祖先解析成真实路径，再拼回还没建出来的尾部相对段；I/O 失败就退回词法绝对路径
        try {
            return existing.toRealPath().resolve(existing.relativize(absolute)).normalize();
        } catch (IOException e) {
            return absolute;
        }
    }

    public String projectId() {
        return projectId;
    }

    /**
     * 规范化后的顶层目录列表（被父目录覆盖的嵌套子目录已去除）
     */
    public List<Path> directories() {
        return directories.stream().map(Directory::path).toList();
    }

    public boolean caseInsensitive() {
        return caseInsensitive;
    }

    public boolean isEmpty() {
        return directories.isEmpty();
    }

    /**
     * 判断指定文件或目录路径是否落在当前协调范围内
     */
    public boolean includes(Path path) {
        if (path == null) {
            return false;
        }
        String key = directoryKey(canonical(path), caseInsensitive);
        return directories.stream().anyMatch(directory -> covers(directory.key(), key));
    }

    /**
     * 判断两个范围是否存在目录重叠（含父子目录覆盖关系）
     */
    public boolean intersects(ProjectCoordinationScope other) {
        if (other == null) return false;
        for (Directory mine : directories) {
            if (intersectsDirectory(mine, other)) return true;
        }
        return false;
    }

    /** 判断单个目录是否与对方范围里的任意目录存在父子覆盖或相等关系 */
    private boolean intersectsDirectory(Directory mine, ProjectCoordinationScope other) {
        for (Directory theirs : other.directories) {
            String theirKey = caseInsensitive == other.caseInsensitive ? theirs.key()
                : directoryKey(theirs.path(), caseInsensitive);
            if (covers(mine.key(), theirKey) || covers(theirKey, mine.key())) return true;
        }
        return false;
    }

    /**
     * 判断两个范围是否互相可见：目录必须重叠，且不能分属两个不同项目
     */
    public boolean sharesCoordinationWith(ProjectCoordinationScope other) {
        if (other == null || directories.isEmpty() || other.directories.isEmpty() || !intersects(other)) {
            return false;
        }
        return projectId == null || other.projectId == null || projectId.equals(other.projectId);
    }

    @Override
    public String toString() {
        return "ProjectCoordinationScope[project=" + projectId + ", directories="
            + directories.stream().map(Directory::key).toList() + "]";
    }

    /**
     * 纳入范围的单个目录项：真实路径及其比较键
     */
    public record Directory(Path path, String key) {
        /** 校验目录路径和比较键非空 */
        public Directory {
            Checks.isNotNull(path, "path 不能为空");
            Checks.isNotNull(key, "key 不能为空");
        }
    }

    /** 把原始目录列表做真实路径归一化、按比较键去重，并折叠掉被父目录包含的嵌套子目录 */
    private static List<Directory> normalize(List<Path> folders, boolean caseInsensitive) {
        if (folders == null || folders.isEmpty()) {
            return List.of();
        }
        // 按比较键去重，再剔除被外层父目录覆盖的嵌套目录
        Map<String, Directory> unique = new LinkedHashMap<>();
        for (Path folder : folders) {
            if (folder == null) {
                continue;
            }
            Path canonical = canonical(folder);
            String key = directoryKey(canonical, caseInsensitive);
            unique.putIfAbsent(key, new Directory(canonical, key));
        }
        List<Directory> result = new ArrayList<>();
        for (Directory candidate : unique.values()) {
            boolean covered = unique.values().stream()
                .anyMatch(other -> !other.key().equals(candidate.key()) && covers(other.key(), candidate.key()));
            if (!covered) {
                result.add(candidate);
            }
        }
        return result;
    }

    /** 判断 parentKey 是否等于 childKey 或是其严格祖先目录（空串代表根目录，覆盖一切） */
    private static boolean covers(String parentKey, String childKey) {
        if (parentKey.isEmpty()) {
            return true;
        }
        return childKey.equals(parentKey) || childKey.startsWith(parentKey + SEPARATOR);
    }
}
