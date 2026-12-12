import { StatusPill } from './ui/index.js';
import type { HypothesisEntry } from '../types/thread.js';

function hypothesisTone(status: string): 'ok' | 'danger' | 'warn' | 'info' {
  if (status === 'CONFIRMED') return 'ok';
  if (status === 'REFUTED') return 'danger';
  if (status === 'TESTING') return 'warn';
  return 'info';
}

function hypothesisLabel(status: string): string {
  if (status === 'CONFIRMED') return '已证实';
  if (status === 'REFUTED') return '已证伪';
  if (status === 'TESTING') return '验证中';
  return '待验证';
}

export function HypothesisLedgerStrip({ hypotheses }: { hypotheses: Record<string, HypothesisEntry> | undefined }) {
  const entries = Object.values(hypotheses || {});
  if (!entries.length) return null;
  return (
    <section className="hypothesis-ledger" aria-label="/boost 假设与证据账本">
      <header className="hypothesis-ledger-head">
        <strong>深度推理假设账本（{entries.length}）</strong>
      </header>
      <ul className="hypothesis-ledger-list">
        {entries.map((item) => (
          <li key={item.hypothesisId} className="hypothesis-ledger-item">
            <div className="hypothesis-ledger-row">
              <code className="hypothesis-ledger-id">{item.hypothesisId}</code>
              <span className="hypothesis-ledger-title">{item.title}</span>
              <StatusPill tone={hypothesisTone(item.status)} size="sm">
                {hypothesisLabel(item.status)} · R{item.round}
              </StatusPill>
            </div>
            {item.falsificationCriteria && (
              <p className="hypothesis-ledger-meta">证伪标准：{item.falsificationCriteria}</p>
            )}
            {item.evidence && (
              <p className="hypothesis-ledger-evidence">
                {item.evidenceCallId
                  ? <>观察 <code>{item.evidenceCallId}</code>{item.evidenceVersion ? ` · v${item.evidenceVersion}` : ''}　</>
                  : '线索　'}
                {item.evidence}
              </p>
            )}
            {item.reason && <p className="hypothesis-ledger-meta">理由　{item.reason}</p>}
          </li>
        ))}
      </ul>
    </section>
  );
}
