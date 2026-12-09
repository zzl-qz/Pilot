import { useEffect, useMemo, useState } from 'react';
import { useStore } from '../store.js';
import { REVERIFY_TEXT, latestThreadChecks, rerunFailedText, stripView } from '../lib/verification/strip.js';
import type { ParsedCheckEntry } from '../lib/assistant-blocks.js';
import { latestRunResult } from '../lib/events.js';
import { ActionButton, StatusPill, type StatusPillTone } from './ui/index.js';
import './verification-strip.css';

const EMPTY_CHECKS: readonly ParsedCheckEntry[] = [];

const STRIP_PILL_TONE: Record<string, StatusPillTone> = {
  ok: 'ok',
  stale: 'warn',
  error: 'danger',
  muted: 'neutral'
};

/**
 * 输入框上方的验证结论条：每轮结束后以单一清晰真值展示当前验证结论、依据与重验动作，
 * 运行中及与 ResumeBar / 硬失败结果卡互斥隐藏，严守零叠条纪律。
 */
export function VerificationStrip() {
  const sessionId = useStore((state) => state.sessionId);
  const validation = useStore((state) => state.validation);
  const hasRun = useStore((state) => state.hasRun);
  const running = useStore((state) => state.running);
  const rows = useStore((state) => state.thread?.rows);
  // 运行中短路避免 60fps 扫描 rows；且与 ResumeBar（可续跑/待补充）和硬失败结果卡严格互斥，不叠条。
  const suppressedByOutcome = useStore((state) => {
    if (state.running) return true;
    if (state.lastOutcome === 'NEED_INPUT') return true;
    const latest = latestRunResult(state.thread?.rows);
    if (!latest || latest.continued) return false;
    return Boolean(latest.resumable || latest.tone === 'error');
  });
  const [open, setOpen] = useState(false);

  // 换会话时收起：展开状态跟内容走，不跟着组件实例走。
  useEffect(() => { setOpen(false); }, [sessionId]);

  const latestChecks = useMemo(
    () => (
      !running && hasRun && !validation?.report?.latest && (!validation?.report?.code || validation.report.code === 'no_evidence' || validation.report.code === 'not_covered')
        ? latestThreadChecks(rows)
        : EMPTY_CHECKS
    ),
    [running, hasRun, validation, rows]
  );

  if (!sessionId || running || suppressedByOutcome) return null;

  const view = stripView(validation, hasRun, running, latestChecks);
  if (!view.visible) return null;
  const failedCommands = view.failedCommands ?? [];
  const pillTone: StatusPillTone = STRIP_PILL_TONE[view.tone] ?? 'neutral';

  return (
    <section id="verification-strip" className="verification-strip" data-tone={view.tone} aria-label="验证结论">
      <div className="verification-strip-row">
        <StatusPill className="verification-strip-badge" tone={pillTone} size="sm" dot={view.tone !== 'muted'}>
          {view.label}
        </StatusPill>
        <span className="verification-strip-detail" title={view.detail}>{view.detail}</span>
        <div className="verification-strip-actions">
          {view.facts.length > 0 && (
            <ActionButton
              size="xs"
              variant="ghost"
              className="verification-strip-link"
              aria-expanded={open}
              label={open ? '收起依据' : '看依据'}
              onClick={() => setOpen((value) => !value)}
            />
          )}
          {failedCommands.length > 0 ? (
            <ActionButton
              size="xs"
              variant="secondary"
              className="verification-strip-button"
              label="重跑失败的检查"
              tooltip={failedCommands.join('\n')}
              onClick={() => { void useStore.getState().submitInput(rerunFailedText(failedCommands)); }}
            />
          ) : view.needsRerun && (
            <ActionButton
              size="xs"
              variant="secondary"
              className="verification-strip-button"
              label="重新验证"
              onClick={() => { void useStore.getState().submitInput(REVERIFY_TEXT); }}
            />
          )}
        </div>
      </div>
      {open && view.facts.length > 0 && (
        <ul className="verification-strip-facts">
          {view.facts.map((fact) => <li key={fact}>{fact}</li>)}
        </ul>
      )}
    </section>
  );
}
