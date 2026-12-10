package com.pilot.server.store;

import java.util.ArrayList;
import java.util.List;

import com.pilot.core.plan.PlanItem;
import com.pilot.core.session.repository.PlanRepository;

import lombok.RequiredArgsConstructor;

/** SQLite 版计划存储：每次 update_plan 整体替换该会话的清单。 */
@RequiredArgsConstructor
public final class JdbcPlanRepository implements PlanRepository {
    private static final String DELETE = "DELETE FROM plan_items WHERE session_id = ?";
    private static final String INSERT =
        "INSERT INTO plan_items (session_id, ord, step, status, note, verification) VALUES (?, ?, ?, ?, ?, ?)";

    private final SqliteStore store;

    @Override
    public List<PlanItem> load(String sessionId) {
        return store.query("SELECT step, status, note, verification FROM plan_items WHERE session_id = ? ORDER BY ord",
            statement -> statement.setString(1, sessionId),
            rows -> new PlanItem(rows.getString(1), rows.getString(2), rows.getString(3), rows.getString(4)),
            "读取计划失败: " + sessionId);
    }

    @Override
    public void save(String sessionId, List<PlanItem> items) {
        List<SqliteStore.Binder> rows = new ArrayList<>();
        for (int ord = 0; ord < items.size(); ord++) {
            PlanItem item = items.get(ord);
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
