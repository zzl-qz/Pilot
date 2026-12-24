package com.pilot.core.session.repository;

import com.pilot.core.plan.PlanItem;

import java.util.List;

/**
 * 计划清单存储：按会话保存任务步骤，用于跨轮次与跨进程恢复进度
 */
public interface PlanRepository {

    List<PlanItem> load(String sessionId);

    void save(String sessionId, List<PlanItem> items);

    void delete(String sessionId);

    /**
     * 不落盘的空实现，用于无需保存计划进度的场景
     */
    static PlanRepository noop() {
        // 读永远返回空清单，写删直接忽略，供无计划持久化场景占位
        return new PlanRepository() {
            @Override
            public List<PlanItem> load(String sessionId) {
                return List.of();
            }

            @Override
            public void save(String sessionId, List<PlanItem> items) {
            }

            @Override
            public void delete(String sessionId) {
            }
        };
    }
}
