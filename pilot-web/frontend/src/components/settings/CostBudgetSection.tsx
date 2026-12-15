import { useEffect, useState } from 'react';
import { TextInput } from '@astryxdesign/core/TextInput';
import { errorInfo } from '../../lib/errors.js';
import { useStore } from '../../store.js';
import { ActionButton } from '../ui/ActionButton.js';
import { StatusPill } from '../ui/StatusPill.js';

type BudgetParseResult =
  | { ok: true; value: number }
  | { ok: false; error: string };

/**
 * 解析美元预算上限输入：空白与 0 均表示不限制；正数保留最多 4 位小数。
 */
export function parseBudgetCapInput(raw: string): BudgetParseResult {
  const trimmed = raw.trim();
  if (!trimmed) {
    return { ok: true, value: 0 };
  }
  const num = Number(trimmed);
  if (!Number.isFinite(num) || num < 0) {
    return { ok: false, error: '请输入不小于 0 的美元金额（0 表示不限制）' };
  }
  return { ok: true, value: Math.round(num * 10000) / 10000 };
}

export function formatBudgetCapDraft(value: number | null | undefined): string {
  if (value == null || !Number.isFinite(value) || value <= 0) {
    return '0';
  }
  return String(Math.round(value * 10000) / 10000);
}

function normalizeCapNumber(value: number | null | undefined): number {
  if (value == null || !Number.isFinite(value) || value <= 0) return 0;
  return Math.round(value * 10000) / 10000;
}

/**
 * 费用预算上限设置区块：支持配置单轮与单日美元封顶（0 = 不限制），通过 PUT /api/settings/budget 保存。
 */
export function CostBudgetSection() {
  const settingsData = useStore((state) => state.settingsData);
  const savedRunCap = normalizeCapNumber(settingsData?.runCostCapUsd);
  const savedDailyCap = normalizeCapNumber(settingsData?.dailyCostCapUsd);

  const [runDraft, setRunDraft] = useState(() => formatBudgetCapDraft(savedRunCap));
  const [dailyDraft, setDailyDraft] = useState(() => formatBudgetCapDraft(savedDailyCap));
  const [busy, setBusy] = useState(false);
  const [statusMessage, setStatusMessage] = useState('');
  const [statusError, setStatusError] = useState(false);

  useEffect(() => {
    setRunDraft(formatBudgetCapDraft(savedRunCap));
    setDailyDraft(formatBudgetCapDraft(savedDailyCap));
  }, [savedRunCap, savedDailyCap]);

  const parsedRun = parseBudgetCapInput(runDraft);
  const parsedDaily = parseBudgetCapInput(dailyDraft);
  let validationError = '';
  if (!parsedRun.ok) validationError = parsedRun.error;
  else if (!parsedDaily.ok) validationError = parsedDaily.error;
  const dirty = Boolean(
    !validationError
    && parsedRun.ok
    && parsedDaily.ok
    && (parsedRun.value !== savedRunCap || parsedDaily.value !== savedDailyCap),
  );
  const hasAnyLimit = savedRunCap > 0 || savedDailyCap > 0;

  const submitBudget = async (nextRun: number, nextDaily: number) => {
    if (busy) return;
    setBusy(true);
    setStatusMessage('');
    setStatusError(false);
    try {
      const ok = await useStore.getState().saveBudgetSettings({
        runCostCapUsd: nextRun,
        dailyCostCapUsd: nextDaily,
      });
      if (ok) {
        setRunDraft(formatBudgetCapDraft(nextRun));
        setDailyDraft(formatBudgetCapDraft(nextDaily));
        setStatusMessage(
          nextRun === 0 && nextDaily === 0
            ? '已保存：当前不限制费用上限。'
            : `已保存预算上限（单轮 $${nextRun} · 单日 $${nextDaily}）。`,
        );
      } else {
        setStatusError(true);
        setStatusMessage(useStore.getState().ui.notice?.text || '保存预算上限失败，请重试。');
      }
    } catch (failure) {
      setStatusError(true);
      setStatusMessage(errorInfo(failure).message || '保存预算上限失败。');
    } finally {
      setBusy(false);
    }
  };

  return (
    <section className="settings-group" id="usage-budget-section" aria-labelledby="usage-budget-heading">
      <div className="settings-group-heading">
        <div className="usage-budget-title-row">
          <h3 id="usage-budget-heading">费用预算上限</h3>
          <StatusPill size="sm" tone={hasAnyLimit ? 'info' : 'neutral'}>
            {hasAnyLimit ? '已启用限额' : '不限制'}
          </StatusPill>
        </div>
        <p>设定单轮运行和每日累计的估算费用上限（单位：USD，填 0 表示不限制）。</p>
      </div>
      <div className="usage-budget-grid">
        <TextInput
          id="budget-run-cap"
          label="单轮上限 (USD)"
          description="0 = 不限制；达到上限时将提前拦截继续扣费"
          placeholder="0"
          value={runDraft}
          isDisabled={busy}
          onChange={(value) => {
            setRunDraft(value);
            setStatusMessage('');
            setStatusError(false);
          }}
        />
        <TextInput
          id="budget-daily-cap"
          label="每日上限 (USD)"
          description="0 = 不限制；按自然日累计所有对话请求估算费用"
          placeholder="0"
          value={dailyDraft}
          isDisabled={busy}
          onChange={(value) => {
            setDailyDraft(value);
            setStatusMessage('');
            setStatusError(false);
          }}
        />
      </div>
      <div className="settings-inline-actions">
        <ActionButton
          id="save-budget-btn"
          variant="primary"
          size="sm"
          label="保存预算上限"
          loadingLabel="保存中…"
          loading={busy}
          disabled={Boolean(validationError) || !dirty}
          onClick={() => {
            if (parsedRun.ok && parsedDaily.ok) {
              void submitBudget(parsedRun.value, parsedDaily.value);
            }
          }}
        />
        <ActionButton
          id="reset-budget-btn"
          variant="ghost"
          size="sm"
          label="全部设为不限制 (0)"
          disabled={busy || (!hasAnyLimit && runDraft === '0' && dailyDraft === '0')}
          onClick={() => void submitBudget(0, 0)}
        />
      </div>
      {validationError && (
        <p className="settings-status is-error" role="alert">{validationError}</p>
      )}
      {!validationError && statusMessage && (
        <p className={`settings-status${statusError ? ' is-error' : ''}`} role={statusError ? 'alert' : 'status'}>
          {statusMessage}
        </p>
      )}
    </section>
  );
}
