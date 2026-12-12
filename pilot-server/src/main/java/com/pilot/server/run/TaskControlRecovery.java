package com.pilot.server.run;

import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.stereotype.Component;

import com.pilot.core.session.SessionService;
import com.pilot.core.session.model.Session;

import lombok.RequiredArgsConstructor;

/** 重启后只有目标记录仍处于执行中才标记中断；用户暂停的任务继续保持暂停。 */
@Component
@RequiredArgsConstructor
public class TaskControlRecovery implements SmartInitializingSingleton {
    private com.pilot.server.store.DataMaintenance maintenance = new com.pilot.server.store.DataMaintenance();

    @org.springframework.beans.factory.annotation.Autowired
    void useMaintenance(com.pilot.server.store.PilotDataDir dataDir) {
        this.maintenance = dataDir.maintenance();
    }

    private final SessionService sessions;
    private final TaskControlService tasks;

    /** 在 Web 服务开始接收请求前处理旧状态，避免把刚刚续跑的任务也标为中断。 */
    @Override
    public void afterSingletonsInstantiated() {
        try (var activity = maintenance.activity()) {
            recover();
        }
    }

    private void recover() {
        for (Session session : sessions.list()) {
            TaskControlService.TaskContract task = tasks.load(session.id());
            if (task != null && TaskControlStatus.ACTIVE.is(task.status())) {
                tasks.status(session.id(), TaskControlStatus.INTERRUPTED);
            }
        }
    }
}
