package com.pilot.core.workspace;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * 可见目录真实路径解析工具：将目录转为 realPath 并剔除不存在、重复或重叠条目
 * 路径校验与命令沙箱共用此规则，避免 Windows 8.3 短名与符号链接导致边界判定不一致。
 */
public final class RealPaths {

    private RealPaths() {
    }

    /**
     * 将目录解析为真实路径；目录不存在或不可访问时返回 null
     */
    public static Path directory(Path path) {
        try {
            Path absolute = path.toAbsolutePath().normalize();
            return Files.isDirectory(absolute) ? absolute.toRealPath() : null;
        } catch (IOException e) {
            return null;
        }
    }

    /**
     * 将路径文本解析为真实路径；不存在或解析失败时回退为规范化绝对路径
     */
    public static String realOrAbsolute(String raw) {
        try {
            return Path.of(raw).toRealPath().toString();
        } catch (Exception e) {
            return Path.of(raw).toAbsolutePath().normalize().toString();
        }
    }

    /**
     * 组装主根在前的可见目录列表（仅保留真实存在的目录）
     * nested 为 true 时剔除与任意已有根重叠的子目录；为 false 时仅跳过与主根重叠的子目录。
     */
    public static List<Path> visible(Path primary, List<Path> candidates, boolean nested) {
        // 主工作区永远排第一位
        List<Path> visible = new ArrayList<>();
        visible.add(primary);
        if (candidates == null) {
            return List.copyOf(visible);
        }

        // 逐个解析候选目录的真实路径，丢掉不存在的，以及已被主根或已有根目录覆盖的重复子目录
        for (Path candidate : candidates) {
            Path real = candidate == null ? null : directory(candidate);
            if (real == null) {
                continue;
            }
            List<Path> compared = nested ? visible : List.of(primary);
            if (compared.stream().anyMatch(real::startsWith)) {
                continue;
            }
            visible.add(real);
        }
        return List.copyOf(visible);
    }
}
