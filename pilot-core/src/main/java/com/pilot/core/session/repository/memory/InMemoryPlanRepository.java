package com.pilot.core.session.repository.memory;

import com.pilot.core.plan.PlanItem;
import com.pilot.core.session.repository.PlanRepository;
import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;

import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * 进程内计划清单存储，供 memory 模式与单元测试使用，重启后数据不保留
 */
public class InMemoryPlanRepository implements PlanRepository {

    private final ConcurrentMap<String, List<PlanItem>> plans = new ConcurrentHashMap<>(); // sessionId -> 计划步骤列表

    @Override
    public List<PlanItem> load(String sessionId) {
        return sessionId == null ? List.of() : plans.getOrDefault(sessionId, List.of());
    }

    // 覆盖保存计划清单的不可变副本
    @Override
    public void save(String sessionId, List<PlanItem> items) {
        Checks.isNotNull(sessionId, "sessionId 不能为空");
        plans.put(sessionId, Copies.list(items));
    }

    // 按会话 ID 清空计划清单，null 直接忽略
    @Override
    public void delete(String sessionId) {
        if (sessionId == null) {
            return;
        }
        plans.remove(sessionId);
    }
}
