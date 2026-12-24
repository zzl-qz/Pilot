package com.pilot.server.usage;

import java.util.Map;

import org.springframework.stereotype.Component;

import com.pilot.kit.util.Checks;
import com.pilot.server.store.SettingsStore;

/**
 * 费用预算上限配置（美元）：默认 0.0 表示不启用预算熔断，由用户在设置页显式配置并持久化
 */
@Component
public class BudgetSettings {

    public static final String KEY_RUN_COST_CAP_USD = "budget.run_cost_cap_usd"; // 单次运行预算上限配置键
    public static final String KEY_DAILY_COST_CAP_USD = "budget.daily_cost_cap_usd"; // 单日累计预算上限配置键

    /** 预算上限不可变快照（跨包公开契约） */
    public record Snapshot(double runCostCapUsd, double dailyCostCapUsd) {
        public static final Snapshot DISABLED = new Snapshot(0.0, 0.0);
    }

    private final SettingsStore store; // 持久化设置存储
    private volatile Snapshot current; // 当前生效的预算快照

    public BudgetSettings(SettingsStore store) {
        this.store = Checks.isNotNull(store, "store 不能为空");
        this.current = new Snapshot(readCap(this.store, KEY_RUN_COST_CAP_USD),
            readCap(this.store, KEY_DAILY_COST_CAP_USD));
    }

    /** 返回当前生效的预算上限快照 */
    public Snapshot snapshot() {
        return current;
    }

    /** 更新并持久化预算上限，传入 null 的字段保持原值 */
    public synchronized Snapshot update(Double runCostCapUsd, Double dailyCostCapUsd) {
        Snapshot prev = current;
        double nextRun = runCostCapUsd == null ? prev.runCostCapUsd() : validateCap(runCostCapUsd, "runCostCapUsd");
        double nextDaily =
            dailyCostCapUsd == null ? prev.dailyCostCapUsd() : validateCap(dailyCostCapUsd, "dailyCostCapUsd");
        store.saveAll(
            Map.of(KEY_RUN_COST_CAP_USD, Double.toString(nextRun), KEY_DAILY_COST_CAP_USD, Double.toString(nextDaily)));
        Snapshot updated = new Snapshot(nextRun, nextDaily);
        current = updated;
        return updated;
    }

    private static double validateCap(double value, String field) {
        Checks.isTrue(Double.isFinite(value) && value >= 0.0, field + " 必须为 >= 0 的有限数值");
        return value;
    }

    /** 设置缺失或存下来的数字不合法时，沿用默认值，暂不限制费用。 */
    private static double readCap(SettingsStore store, String key) {
        return store.find(key).map(raw -> {
            try {
                double parsed = Double.parseDouble(raw.strip());
                return Double.isFinite(parsed) && parsed >= 0.0 ? parsed : 0.0;
            } catch (NumberFormatException ignored) {
                return 0.0;
            }
        }).orElse(0.0);
    }
}
