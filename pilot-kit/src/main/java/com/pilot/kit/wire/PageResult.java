package com.pilot.kit.wire;

import com.pilot.kit.util.Copies;
import lombok.Getter;
import lombok.Setter;

import java.util.List;

/**
 * 统一分页响应载体，供 JSON-RPC 方法与列表接口复用
 */
@Getter
@Setter
public class PageResult<T> {

    private static final int DEFAULT_LIMIT = 50;

    private List<T> items = List.of(); // 当前页数据列表
    private int total; // 总条数
    private int offset; // 起始偏移量
    private int limit; // 每页上限
    private boolean hasMore; // 是否还有下一页

    public PageResult() {
    }

    public PageResult(List<T> items, int total, int offset, int limit, boolean hasMore) {
        this.items = Copies.list(items);
        this.total = total;
        this.offset = offset;
        this.limit = limit;
        this.hasMore = hasMore;
    }

    /**
     * 从完整列表切片构造分页结果，自动规范化 offset 与 limit 边界
     */
    public static <T> PageResult<T> slice(List<T> all, int rawOffset, int rawLimit, int maxLimit) {
        List<T> safeList = all == null ? List.of() : all;
        int offset = Math.max(0, rawOffset);
        int boundedMax = Math.max(1, maxLimit);
        int limit = Math.max(1, Math.min(boundedMax, rawLimit <= 0 ? DEFAULT_LIMIT : rawLimit));

        if (offset >= safeList.size()) {
            return new PageResult<>(List.of(), safeList.size(), offset, limit, false);
        }

        int end = Math.min(safeList.size(), offset + limit);
        return new PageResult<>(safeList.subList(offset, end), safeList.size(), offset, limit, end < safeList.size());
    }
}
