import { useCallback, useEffect, useRef, useState, type FormEvent } from 'react';
import { TextInput } from '@astryxdesign/core/TextInput';
import { SegmentedControl, SegmentedControlItem } from '@astryxdesign/core/SegmentedControl';
import {
  DEFAULT_AUTONOMY_SETTINGS,
  STALL_TIMEOUT_MAX_SECONDS,
  STALL_TIMEOUT_MIN_SECONDS,
  WATCHDOG_INTERVAL_MAX_SECONDS,
  WATCHDOG_INTERVAL_MIN_SECONDS,
  fetchAutonomySettings,
  saveAutonomySettings,
  validateStallTimeoutSeconds,
  validateWatchdogIntervalSeconds,
  watchdogIntervalMsToSeconds
} from '../../lib/coordination/autonomy-settings.js';
import type { AutonomySettingsPayload } from '../../types/coordination.js';
import { ActionButton } from '../ui/ActionButton.js';
import { StatusPill } from '../ui/StatusPill.js';

interface AutonomyWatchdogSettingsProps {
  initialSettings?: AutonomySettingsPayload | null;
  initialUnavailable?: boolean;
  initialError?: string;
  disableAutoFetch?: boolean;
}

interface AutonomyToggleRowProps {
  id: string;
  title: string;
  description: string;
  enabled: boolean;
  onToggle: (next: boolean) => void;
}

function AutonomyToggleRow({
  id,
  title,
  description,
  enabled,
  onToggle
}: AutonomyToggleRowProps) {
  return (
    <div className="settings-row">
      <div>
        <h3>{title}</h3>
        <p>{description}</p>
      </div>
      <SegmentedControl
        id={id}
        label={title}
        value={enabled ? 'on' : 'off'}
        onChange={(value) => onToggle(value === 'on')}
      >
        <SegmentedControlItem value="on" label="开启" />
        <SegmentedControlItem value="off" label="关闭" />
      </SegmentedControl>
    </div>
  );
}

/**
 * 无人值守与看门狗配置页：
 * 管理重启后自动续跑 Goal（附熔断保护说明）、看门狗定时巡检开关与周期、停滞超时阈值及子会话自动唤醒主会话。
 */
export function AutonomyWatchdogSettings({
  initialSettings = null,
  initialUnavailable = false,
  initialError = '',
  disableAutoFetch = false
}: AutonomyWatchdogSettingsProps = {}) {
  const seed = initialSettings ?? DEFAULT_AUTONOMY_SETTINGS;
  const [saved, setSaved] = useState<AutonomySettingsPayload | null>(initialSettings);
  const [unavailable, setUnavailable] = useState(initialUnavailable);
  const [loading, setLoading] = useState(!disableAutoFetch && !initialSettings && !initialUnavailable);
  const [saving, setSaving] = useState(false);
  const [loadError, setLoadError] = useState(initialError);
  const [feedback, setFeedback] = useState<{ text: string; isError?: boolean } | null>(null);

  const [autoResumeGoals, setAutoResumeGoals] = useState(seed.autoResumeGoals);
  const [watchdogEnabled, setWatchdogEnabled] = useState(seed.watchdogEnabled);
  const [autoWakeMaster, setAutoWakeMaster] = useState(seed.autoWakeMaster);
  const [intervalDraft, setIntervalDraft] = useState(() => String(watchdogIntervalMsToSeconds(seed.watchdogIntervalMs)));
  const [stallTimeoutDraft, setStallTimeoutDraft] = useState(() => String(seed.stallTimeoutSeconds));

  const requestSeq = useRef(0);

  const applySettings = useCallback((data: AutonomySettingsPayload) => {
    setSaved(data);
    setUnavailable(false);
    setAutoResumeGoals(data.autoResumeGoals);
    setWatchdogEnabled(data.watchdogEnabled);
    setAutoWakeMaster(data.autoWakeMaster);
    setIntervalDraft(String(watchdogIntervalMsToSeconds(data.watchdogIntervalMs)));
    setStallTimeoutDraft(String(data.stallTimeoutSeconds));
  }, []);

  const load = useCallback(async () => {
    const seq = ++requestSeq.current;
    setLoading(true);
    setLoadError('');
    try {
      const result = await fetchAutonomySettings();
      if (seq !== requestSeq.current) return;
      if (result.data) {
        applySettings(result.data);
      } else {
        setSaved(null);
        setUnavailable(result.unavailable);
        setLoadError(result.error);
      }
    } finally {
      if (seq === requestSeq.current) setLoading(false);
    }
  }, [applySettings]);

  useEffect(() => {
    if (disableAutoFetch) return;
    void load();
    return () => { requestSeq.current++; };
  }, [disableAutoFetch, load]);

  const parsedInterval = validateWatchdogIntervalSeconds(intervalDraft);
  const parsedStallTimeout = validateStallTimeoutSeconds(stallTimeoutDraft);
  let validationError = '';
  if (!parsedInterval.ok) validationError = parsedInterval.error;
  else if (!parsedStallTimeout.ok) validationError = parsedStallTimeout.error;

  const isDirty = Boolean(
    saved
    && (
      autoResumeGoals !== saved.autoResumeGoals
      || watchdogEnabled !== saved.watchdogEnabled
      || autoWakeMaster !== saved.autoWakeMaster
      || (parsedInterval.ok && parsedInterval.value * 1000 !== saved.watchdogIntervalMs)
      || (parsedStallTimeout.ok && parsedStallTimeout.value !== saved.stallTimeoutSeconds)
      || !parsedInterval.ok
      || !parsedStallTimeout.ok
    )
  );

  const handleSave = async (event: FormEvent<HTMLFormElement>) => {
    event.preventDefault();
    if (saving || !parsedInterval.ok || !parsedStallTimeout.ok) return;
    setSaving(true);
    setFeedback(null);
    try {
      const next = await saveAutonomySettings({
        autoResumeGoals,
        autoWakeMaster,
        watchdogEnabled,
        watchdogIntervalMs: parsedInterval.value * 1000,
        stallTimeoutSeconds: parsedStallTimeout.value
      });
      applySettings(next);
      setFeedback({ text: '无人值守与看门狗设置已保存，新策略立即生效。' });
    } catch (failure) {
      setFeedback({
        text: failure instanceof Error ? failure.message : '保存无人值守与看门狗设置失败。',
        isError: true
      });
    } finally {
      setSaving(false);
    }
  };

  if (loading && !saved) {
    return <p className="settings-status" role="status">正在读取自治与看门狗设置…</p>;
  }

  if (unavailable && !saved) {
    return (
      <section className="settings-group" id="autonomy-watchdog-section" data-testid="autonomy-settings-unavailable">
        <div className="settings-group-heading">
          <h3>无人值守与看门狗</h3>
          <p>
            {loadError || '服务端尚未启用自治与看门狗配置接口（/api/settings/autonomy），当前已自动降级，不影响其他工作区设置。'}
          </p>
        </div>
        <div className="settings-inline-actions">
          <ActionButton variant="secondary" label="重新检测" disabled={loading} onClick={() => void load()} />
        </div>
      </section>
    );
  }

  return (
    <form
      className="settings-form"
      id="autonomy-watchdog-section"
      data-testid="autonomy-watchdog-settings"
      onSubmit={(event) => void handleSave(event)}
    >
      <div className="alert-env-note" role="status">
        <strong>安全边界：受 3 次/快速崩溃熔断保护</strong>
        <p>
          开启重启自动续跑 Goal 或看门狗自愈后，系统内置连续 3 次失败及短时间快速崩溃熔断机制，触发熔断后会自动停止续跑并等待人工介入。
        </p>
      </div>

      <section className="settings-group">
        <div className="settings-group-heading">
          <div className="web-search-heading-row">
            <h3>自治行为开关</h3>
            <StatusPill tone={watchdogEnabled ? 'ok' : 'neutral'} size="sm" dot={watchdogEnabled}>
              {watchdogEnabled ? '看门狗已启用' : '看门狗已关闭'}
            </StatusPill>
          </div>
          <p>控制服务端重启后的 Goal 续跑、后台看门狗巡检与子会话完成/异常时的主会话唤醒策略。</p>
        </div>

        <AutonomyToggleRow
          id="autonomy-auto-resume-goals"
          title="重启后自动续跑 Goal 任务"
          description="服务进程重启后自动恢复中断的 Goal 长程任务（默认关闭；受 3 次/快速崩溃熔断保护，防止反复崩溃循环）。"
          enabled={autoResumeGoals}
          onToggle={(next) => {
            setAutoResumeGoals(next);
            setFeedback(null);
          }}
        />

        <AutonomyToggleRow
          id="autonomy-watchdog-enabled"
          title="看门狗定时巡检"
          description="按配置周期自动巡检多会话委派、文件占用与跨会话互等依赖，识别停滞后按策略催办或自愈。"
          enabled={watchdogEnabled}
          onToggle={(next) => {
            setWatchdogEnabled(next);
            setFeedback(null);
          }}
        />

        <AutonomyToggleRow
          id="autonomy-auto-wake-master"
          title="子会话完成/异常自动唤醒主会话"
          description="委派子会话执行完成、失败或异常中断时，自动将结果摘要回传并唤醒主会话继续编排。"
          enabled={autoWakeMaster}
          onToggle={(next) => {
            setAutoWakeMaster(next);
            setFeedback(null);
          }}
        />
      </section>

      <section className="settings-group">
        <div className="settings-group-heading">
          <h3>巡检与停滞超时参数</h3>
          <p>调整看门狗巡检频率与委派任务停滞判定阈值；数值超出范围时将禁止保存。</p>
        </div>

        <div className="settings-field-grid">
          <TextInput
            id="autonomy-watchdog-interval"
            label={`巡检周期（秒，${WATCHDOG_INTERVAL_MIN_SECONDS}–${WATCHDOG_INTERVAL_MAX_SECONDS}）`}
            description="看门狗后台定时巡检间隔，对应 watchdogIntervalMs"
            size="lg"
            width="100%"
            inputMode="numeric"
            value={intervalDraft}
            isDisabled={saving}
            placeholder="30"
            onChange={(value) => {
              setIntervalDraft(value);
              setFeedback(null);
            }}
          />
          <TextInput
            id="autonomy-stall-timeout"
            label={`停滞超时（秒，${STALL_TIMEOUT_MIN_SECONDS}–${STALL_TIMEOUT_MAX_SECONDS}）`}
            description="委派会话超过此时长无新活动将标记为疑似停滞"
            size="lg"
            width="100%"
            inputMode="numeric"
            value={stallTimeoutDraft}
            isDisabled={saving}
            placeholder="300"
            onChange={(value) => {
              setStallTimeoutDraft(value);
              setFeedback(null);
            }}
          />
        </div>

        <div className="settings-form-actions">
          {isDirty && <span className="settings-status">有未保存修改</span>}
          <ActionButton
            variant="ghost"
            label="重新读取"
            disabled={loading || saving}
            onClick={() => void load()}
          />
          <ActionButton
            id="autonomy-save-btn"
            type="submit"
            variant="primary"
            label="保存设置"
            loadingLabel="保存中…"
            loading={saving}
            disabled={saving || Boolean(validationError) || !isDirty}
          />
        </div>

        {validationError && (
          <p className="settings-status" role="alert">{validationError}</p>
        )}
        {!validationError && feedback && (
          <p className="settings-status" role={feedback.isError ? 'alert' : 'status'}>
            {feedback.text}
          </p>
        )}
      </section>
    </form>
  );
}
