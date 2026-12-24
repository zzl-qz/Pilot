package com.pilot.server.run;

import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import com.pilot.core.session.SessionService;
import com.pilot.core.session.model.Session;
import com.pilot.kit.util.Checks;
import com.pilot.server.store.DataMaintenance;
import com.pilot.server.store.PilotDataDir;

/**
 * 服务重启时检查任务文件，避免用户主动暂停的任务被当成意外中断。
 */
@Component
public class TaskControlRecovery implements SmartInitializingSingleton {

    private final SessionService sessions; // 会话列表查询服务
    private final TaskControlService tasks; // 任务契约读写服务
    private DataMaintenance maintenance = new DataMaintenance(); // 存储维护窗口读写锁

    public TaskControlRecovery(SessionService sessions, TaskControlService tasks) {
        this.sessions = Checks.isNotNull(sessions, "SessionService 不能为空");
        this.tasks = Checks.isNotNull(tasks, "TaskControlService 不能为空");
    }

    @Autowired
    void useMaintenance(PilotDataDir dataDir) {
        Checks.isNotNull(dataDir, "PilotDataDir 不能为空");
        this.maintenance = dataDir.maintenance();
    }

    /** 在 Web 服务接收请求前收敛旧状态，避免把刚刚续跑的任务误标为中断。 */
    @Override
    public void afterSingletonsInstantiated() {
        try (DataMaintenance.Scope activity = maintenance.activity()) {
            recover();
        }
    }

    /** 上次退出时仍在执行的任务才算中断，已经由用户暂停的保持原样。 */
    private void recover() {
        for (Session session : sessions.list()) {
            TaskControlService.TaskContract task = tasks.load(session.id());
            if (task != null && TaskControlStatus.ACTIVE.is(task.status())) {
                tasks.status(session.id(), TaskControlStatus.INTERRUPTED);
            }
        }
    }
}
