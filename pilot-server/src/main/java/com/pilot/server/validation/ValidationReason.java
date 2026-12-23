package com.pilot.server.validation;

/**
 * 验证结论的原因代号常量：供 {@link ValidationLedger.Report} 与 {@link ValidationSnapshot} 共用，界面据此决策而非匹配文案
 */
public final class ValidationReason {

    public static final String OK = "ok"; // 已通过且证据仍覆盖当前产物
    public static final String NO_EVIDENCE = "no_evidence"; // 还没有任何校验证据
    public static final String NO_CHANGES = "no_changes"; // 本轮无产物变化，无可校验对象
    public static final String STALE_CANDIDATE = "stale_candidate"; // 证据针对旧产物，校验后文件已变化
    public static final String FAILED = "failed"; // 最近一次校验未通过
    public static final String SKIPPED = "skipped"; // 有记录但校验未完整执行
    public static final String NOT_COVERED = "not_covered"; // 证据存在但未覆盖当前产物
    public static final String STORAGE_DEGRADED = "storage_degraded"; // 账本读写异常，结论不可信
    public static final String NO_WORKSPACE = "no_workspace"; // 缺少可校验的工作区

    private ValidationReason() {
    }
}
