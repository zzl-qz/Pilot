package com.pilot.core.coordination;

import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Locale;

import com.pilot.kit.util.Checks;

/**
 * 文件或目录路径占用：占用方在租约期内独占目标位置，父子目录覆盖关系同样判定为冲突
 */
public record CoordinationClaim(String id, String projectId, String sessionId, String path, CoordinationClaimKind kind,
    Instant claimedAt, Instant expiresAt) {

    private static final String SEPARATOR = "/"; // 统一路径比较分隔符

    /** 校验占用核心字段非空，保证每条路径锁都有明确归属与过期时间 */
    public CoordinationClaim {
        Checks.isNotBlank(id, "id 不能为空");
        Checks.isNotBlank(sessionId, "sessionId 不能为空");
        Checks.isNotBlank(path, "path 不能为空");
        Checks.isNotNull(kind, "kind 不能为空");
        Checks.isNotNull(claimedAt, "claimedAt 不能为空");
        Checks.isNotNull(expiresAt, "expiresAt 不能为空");
    }

    public boolean expiredAt(Instant now) {
        return !expiresAt.isAfter(now);
    }

    public boolean ownedBy(String candidateSessionId) {
        return sessionId.equals(candidateSessionId);
    }

    /**
     * 判断两条占用是否存在路径重叠（目录占用覆盖其下全部文件，父子目录互为冲突）
     */
    public boolean overlaps(CoordinationClaim other, boolean caseInsensitive) {
        if (other == null) {
            return false;
        }
        String mine = key(path, caseInsensitive);
        String theirs = key(other.path(), caseInsensitive);
        if (mine.isEmpty() || theirs.isEmpty()) {
            return mine.equals(theirs);
        }
        return covers(mine, theirs) || covers(theirs, mine);
    }

    /**
     * 判断当前占用是否覆盖目标路径，用于写前冲突拦截
     */
    public boolean covers(String candidatePath, boolean caseInsensitive) {
        String mine = key(path, caseInsensitive);
        String target = key(candidatePath, caseInsensitive);
        return mine.isEmpty() ? target.isEmpty() : covers(mine, target);
    }

    private static boolean covers(String parentKey, String childKey) {
        return childKey.equals(parentKey) || childKey.startsWith(parentKey + SEPARATOR);
    }

    /** 把路径归一化成可比较的目录键，遇到非法路径字符串时退回原串比对 */
    private static String key(String path, boolean caseInsensitive) {
        try {
            return ProjectCoordinationScope.directoryKey(ProjectCoordinationScope.canonical(Path.of(path)),
                caseInsensitive);
        } catch (InvalidPathException invalid) {
            return caseInsensitive ? path.toLowerCase(Locale.ROOT) : path;
        }
    }
}
