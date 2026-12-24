package com.pilot.server.store;

import java.util.ArrayList;
import java.util.List;

import com.pilot.core.plan.PlanItem;
import com.pilot.core.session.repository.PlanRepository;
import com.pilot.kit.util.Checks;

/**
 * SQLite 版计划仓储：每次更新在事务内整体替换该会话的计划清单
 */
public class JdbcPlanRepository implements PlanRepository {

    private static final String DELETE = "DELETE FROM plan_items WHERE session_id = ?";
    private static final String INSERT =
        "INSERT INTO plan_items (session_id, ord, step, status, note, verification) VALUES (?, ?, ?, ?, ?, ?)";

    private final SqliteStore store; // SQLite 持久化底层

    public JdbcPlanRepository(SqliteStore store) {
        this.store = Checks.isNotNull(store, "store 不能为空");
    }

    @Override
    public List<PlanItem> load(String sessionId) {
        return store.query("SELECT step, status, note, verification FROM plan_items WHERE session_id = ? ORDER BY ord",
            statement -> statement.setString(1, sessionId),
            rows -> new PlanItem(rows.getString(1), rows.getString(2), rows.getString(3), rows.getString(4)),
            "读取计划失败: " + sessionId);
    }

    /** 一次保存整份计划，传空列表就清掉这个会话的旧步骤。 */
    @Override
    public void save(String sessionId, List<PlanItem> items) {
        List<PlanItem> safeItems = items == null ? List.of() : items;
        List<SqliteStore.Binder> rows = new ArrayList<>(safeItems.size());
        for (int ord = 0; ord < safeItems.size(); ord++) {
            PlanItem item = safeItems.get(ord);
            // 先记住当前下标，等批量写入时每个步骤才能拿到自己的顺序。
            int position = ord;
            rows.add(statement -> {
                statement.setString(1, sessionId);
                statement.setInt(2, position);
                statement.setString(3, item.step());
                statement.setString(4, item.status());
                statement.setString(5, item.note());
                statement.setString(6, item.verification());
            });
        }
        // 删除旧计划和写入新步骤放在一起，不能让人看到只更新了一半的计划。
        store.inTransaction(connection -> {
            store.exec(connection, DELETE, statement -> statement.setString(1, sessionId));
            store.batch(connection, INSERT, rows);
        }, "保存计划失败: " + sessionId);
    }

    @Override
    public void delete(String sessionId) {
        store.update(DELETE, statement -> statement.setString(1, sessionId), "删除计划失败: " + sessionId);
    }
}
