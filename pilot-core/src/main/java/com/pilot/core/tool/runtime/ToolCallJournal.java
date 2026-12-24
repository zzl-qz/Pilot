package com.pilot.core.tool.runtime;

import com.pilot.core.message.ToolCall;
import com.pilot.core.tool.ToolSupport;
import com.pilot.core.util.Sha256;
import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;

import java.util.List;
import java.util.Optional;

/**
 * 工具调用幂等账本：记录运行期内成功写文件调用的结果与内容指纹，
 * 重启接管重放前核对文件现状，仅在磁盘未漂移时复用结果，避免覆盖人工修改
 * <p>
 * 仅对写文件类工具启用重放，命令类工具每次重跑属于预期行为。
 */
public interface ToolCallJournal {

    /**
     * 已落账的调用记录（fingerprint 为工具名与规范化参数哈希，postHash 为写后文件指纹，replayable 仅写文件成功时为 true）
     */
    record Recorded(
            String result,
            List<String> changedPaths,
            List<String> checks,
            String fingerprint,
            String postHash,
            boolean replayable) {

        public Recorded {
            changedPaths = Copies.list(changedPaths);
            checks = Copies.list(checks);
            result = Copies.text(result);
            postHash = Copies.text(postHash);
        }
    }

    /**
     * 查询可复用的历史执行记录；无记录或记录已失效时返回空，由调用方正常执行
     */
    Optional<Recorded> replay(String runId, ToolCall call);

    /**
     * 记录本次工具执行结果，由实现方结合工作区路径计算写出内容的现状指纹
     */
    void record(String runId, ToolCall call, String result, List<String> changedPaths, List<String> checks,
                boolean replayable);

    /**
     * 持久化有界的不可重放观察记录，供故障恢复直接读取而不重跑工具
     */
    default void recordObservation(String runId, ToolCall call, String result) {
    }

    /**
     * 按模型调用编号取回已留存的原始观察输出
     */
    default Optional<String> observation(String runId, String callId) {
        return Optional.empty();
    }

    int deleteBySession(String sessionId);

    /**
     * 空账本实现：不记录也不重放
     */
    static ToolCallJournal none() {
        // 无持久化场景或单测默认空实现：所有读写与清理均直接空转返回
        return new ToolCallJournal() {
            @Override
            public Optional<Recorded> replay(String runId, ToolCall call) {
                return Optional.empty();
            }

            @Override
            public void record(String runId, ToolCall call, String result, List<String> changedPaths,
                               List<String> checks, boolean replayable) {
            }

            @Override
            public void recordObservation(String runId, ToolCall call, String result) {
            }

            @Override
            public Optional<String> observation(String runId, String callId) {
                return Optional.empty();
            }

            @Override
            public int deleteBySession(String sessionId) {
                return 0;
            }
        };
    }

    /**
     * 计算工具名 + 规范化参数（键排序、去空白）的 SHA-256 指纹，忽略 callId
     */
    static String fingerprint(ToolCall call) {
        Checks.isNotNull(call, "call 不能为空");
        return Sha256.hex(
                call.name() + "\0" + ToolSupport.argumentSignature(call.args(), value -> String.valueOf(value).strip()));
    }
}
