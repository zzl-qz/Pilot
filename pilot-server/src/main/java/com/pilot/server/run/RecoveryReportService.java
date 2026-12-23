package com.pilot.server.run;

import java.time.Instant;
import java.util.List;

import org.springframework.stereotype.Component;

import com.pilot.kit.util.Copies;

/**
 * 最近一次启动恢复结果的内存报告，供界面与诊断页展示被接管的遗留运行及租约处理详情。
 */
@Component
public class RecoveryReportService {

    private volatile Snapshot snapshot = new Snapshot(Instant.EPOCH, "", List.of(), "尚未执行启动恢复", false); // 最近一次启动恢复快照

    /** 启动恢复快照：记录恢复时间、实例标识、被接管条目清单、摘要说明与是否已完成。 */
    public record Snapshot(Instant recoveredAt, String instanceId, List<RunStateTracker.RecoveryEntry> entries,
        String note, boolean completed) {
        public Snapshot {
            entries = Copies.list(entries);
            note = Copies.text(note);
        }

        public int count() {
            return entries.size();
        }
    }

    public void record(String instanceId, List<RunStateTracker.RecoveryEntry> entries, String note) {
        snapshot = new Snapshot(Instant.now(), instanceId == null ? "" : instanceId, entries, note, true);
    }

    public Snapshot latest() {
        return snapshot;
    }
}
