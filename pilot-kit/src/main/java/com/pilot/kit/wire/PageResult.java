package com.pilot.kit.wire;

import java.util.List;

import com.pilot.kit.util.Copies;

/**
 * 统一分页响应载体（P5）：供 JSON-RPC 方法与列表接口复用。
 */
public record PageResult<T>(List<T> items, int total, int offset, int limit, boolean hasMore) {
    public PageResult {
        items = Copies.list(items);
    }

    /** 从完整列表切片构造分页结果，自动规范化 offset / limit 边界。 */
    public static <T> PageResult<T> slice(List<T> all, int rawOffset, int rawLimit, int maxLimit) {
        List<T> safe = all == null ? List.of() : all;
        int offset = Math.max(0, rawOffset);
        int limit = Math.max(1, Math.min(Math.max(1, maxLimit), rawLimit <= 0 ? 50 : rawLimit));
        if (offset >= safe.size()) {
            return new PageResult<>(List.of(), safe.size(), offset, limit, false);
        }
        int end = Math.min(safe.size(), offset + limit);
        return new PageResult<>(safe.subList(offset, end), safe.size(), offset, limit, end < safe.size());
    }
}
