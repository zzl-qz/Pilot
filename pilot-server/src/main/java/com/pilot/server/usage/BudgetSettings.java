package com.pilot.server.usage;

import java.util.Map;

import org.springframework.stereotype.Component;

import com.pilot.kit.util.Checks;
import com.pilot.server.store.SettingsStore;

/**
 * 费用预算上限配置（美元）：默认 {@code 0.0} 表示不启用预算熔断，
 * 避免未经用户同意静默截断任务；由用户在设置页显式配置并持久化。
 */
@Component
public class BudgetSettings {
    public static final String KEY_RUN_COST_CAP_USD = "budget.run_cost_cap_usd";
    public static final String KEY_DAILY_COST_CAP_USD = "budget.daily_cost_cap_usd";

    public record Snapshot(double runCostCapUsd, double dailyCostCapUsd) {
        public static final Snapshot DISABLED = new Snapshot(0.0, 0.0);
    }

    private final SettingsStore store;
    private volatile Snapshot current;

    public BudgetSettings(SettingsStore store) {
        this.store = store;
        this.current = new Snapshot(readCap(store, KEY_RUN_COST_CAP_USD), readCap(store, KEY_DAILY_COST_CAP_USD));
    }

    public Snapshot snapshot() {
        return current;
    }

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
        Checks.isTrue(Double.isFinite(value) && value >= 0.0,
            () -> new IllegalArgumentException(field + " 必须为 >= 0 的有限数值"));
        return value;
    }

    private static double readCap(SettingsStore store, String key) {
        if (store == null) {
            return 0.0;
        }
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
