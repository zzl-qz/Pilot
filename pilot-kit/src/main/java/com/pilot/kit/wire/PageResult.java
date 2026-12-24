package com.pilot.kit.wire;

import com.pilot.kit.util.Copies;
import lombok.Getter;
import lombok.Setter;

import java.util.List;

/**
 * 统一分页响应对象，供 JSON-RPC 方法和列表接口共用
 */
@Getter
@Setter
public class PageResult<T> {

    private static final int DEFAULT_LIMIT = 50; // 未传 limit 或传入非正数时的默认每页条数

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
     * 从全量列表里按 offset/limit 切出一页，自动修正负数偏移、未传页大小和超过 maxLimit 的情况
     */
    public static <T> PageResult<T> slice(List<T> all, int rawOffset, int rawLimit, int maxLimit) {
        // 先把 offset 钳到 >= 0，limit 夹在 1..maxLimit 之间（<= 0 时用默认 50）
        List<T> safeList = all == null ? List.of() : all;
        int offset = Math.max(0, rawOffset);
        int boundedMax = Math.max(1, maxLimit);
        int limit = Math.max(1, Math.min(boundedMax, rawLimit <= 0 ? DEFAULT_LIMIT : rawLimit));

        // 偏移量已经越过列表末尾，直接返回空页且 hasMore=false
        if (offset >= safeList.size()) {
            return new PageResult<>(List.of(), safeList.size(), offset, limit, false);
        }

        // 截出 [offset, end) 这一页，并判断是否还有后续数据
        int end = Math.min(safeList.size(), offset + limit);
        return new PageResult<>(safeList.subList(offset, end), safeList.size(), offset, limit, end < safeList.size());
    }
}
