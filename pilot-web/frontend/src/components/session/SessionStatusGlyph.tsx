import './session-status.css';

export const SESSION_STATUS_LABELS: Record<string, string> = {
  running: '执行中',
  waiting_approval: '等待批准',
  waiting_question: '等待选择',
  paused: '已暂停',
  interrupted: '已中断',
  blocked: '遇到阻塞',
  budget_limited: '已达预算',
  failed: '执行失败',
  error: '执行失败',
  cancelled: '已取消',
  canceled: '已取消',
  completed: '已完成',
  done: '已完成',
  idle: '就绪',
  created: '就绪',
  ready: '就绪'
};

type SessionGlyphKind =
  | 'running'
  | 'approval'
  | 'question'
  | 'paused'
  | 'warn'
  | 'failed'
  | 'none';

interface SessionStatusVisual {
  glyph: SessionGlyphKind;
  tone: 'info' | 'warn' | 'danger' | 'neutral';
  pendingBadge: '' | '待批准' | '待选择';
  pendingKind: 'approval' | 'question' | null;
}

export function resolveSessionStatusVisual(
  status: string,
  hasPendingApproval: boolean,
  hasPendingQuestion: boolean
): SessionStatusVisual {
  if (hasPendingApproval) {
    return { glyph: 'approval', tone: 'danger', pendingBadge: '待批准', pendingKind: 'approval' };
  }
  if (hasPendingQuestion) {
    return { glyph: 'question', tone: 'info', pendingBadge: '待选择', pendingKind: 'question' };
  }
  if (status === 'waiting_approval') {
    return { glyph: 'approval', tone: 'warn', pendingBadge: '', pendingKind: null };
  }
  if (status === 'waiting_question') {
    return { glyph: 'question', tone: 'info', pendingBadge: '', pendingKind: null };
  }
  if (status === 'running') {
    return { glyph: 'running', tone: 'info', pendingBadge: '', pendingKind: null };
  }
  if (status === 'failed' || status === 'error') {
    return { glyph: 'failed', tone: 'danger', pendingBadge: '', pendingKind: null };
  }
  if (status === 'paused') {
    return { glyph: 'paused', tone: 'warn', pendingBadge: '', pendingKind: null };
  }
  if (status === 'interrupted' || status === 'blocked' || status === 'budget_limited') {
    return { glyph: 'warn', tone: 'warn', pendingBadge: '', pendingKind: null };
  }
  return { glyph: 'none', tone: 'neutral', pendingBadge: '', pendingKind: null };
}

export function SessionStatusGlyph({
  kind,
  tone,
  label
}: {
  kind: Exclude<SessionGlyphKind, 'none'>;
  tone: SessionStatusVisual['tone'];
  label?: string;
}) {
  const cls = `session-status-glyph is-${kind} tone-${tone}`;
  if (kind === 'running') {
    return (
      <span className={cls} title={label || '执行中'} aria-label={label || '执行中'}>
        <svg width="13" height="13" viewBox="0 0 16 16" fill="none" stroke="currentColor" strokeWidth="1.75" strokeLinecap="round" aria-hidden="true">
          <circle cx="8" cy="8" r="5.5" opacity="0.22" />
          <path d="M8 2.5a5.5 5.5 0 0 1 5.5 5.5" className="session-glyph-spin" />
        </svg>
      </span>
    );
  }
  if (kind === 'approval') {
    return (
      <span className={cls} title={label || '等待批准'} aria-label={label || '等待批准'}>
        <svg width="13" height="13" viewBox="0 0 16 16" fill="none" stroke="currentColor" strokeWidth="1.5" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">
          <circle cx="8" cy="8" r="5.5" />
          <path d="M8 5.2v3.2" />
          <circle cx="8" cy="10.9" r="0.65" fill="currentColor" stroke="none" />
        </svg>
      </span>
    );
  }
  if (kind === 'question') {
    return (
      <span className={cls} title={label || '等待选择'} aria-label={label || '等待选择'}>
        <svg width="13" height="13" viewBox="0 0 16 16" fill="none" stroke="currentColor" strokeWidth="1.5" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">
          <circle cx="8" cy="8" r="5.5" />
          <path d="M6.5 6.4a1.6 1.6 0 0 1 3 .65c0 1-1.45 1.2-1.45 2.05" />
          <circle cx="8" cy="11.1" r="0.65" fill="currentColor" stroke="none" />
        </svg>
      </span>
    );
  }
  if (kind === 'paused') {
    return (
      <span className={cls} title={label || '已暂停'} aria-label={label || '已暂停'}>
        <svg width="13" height="13" viewBox="0 0 16 16" fill="none" stroke="currentColor" strokeWidth="1.5" strokeLinecap="round" aria-hidden="true">
          <circle cx="8" cy="8" r="5.5" />
          <path d="M6.5 5.7v4.6M9.5 5.7v4.6" />
        </svg>
      </span>
    );
  }
  if (kind === 'warn') {
    return (
      <span className={cls} title={label || '已中断'} aria-label={label || '已中断'}>
        <svg width="13" height="13" viewBox="0 0 16 16" fill="none" stroke="currentColor" strokeWidth="1.5" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">
          <path d="M8 2.8 13.4 12.5H2.6L8 2.8Z" />
          <path d="M8 6.4v2.6" />
          <circle cx="8" cy="10.9" r="0.65" fill="currentColor" stroke="none" />
        </svg>
      </span>
    );
  }
  return (
    <span className={cls} title={label || '执行失败'} aria-label={label || '执行失败'}>
      <svg width="13" height="13" viewBox="0 0 16 16" fill="none" stroke="currentColor" strokeWidth="1.5" strokeLinecap="round" aria-hidden="true">
        <circle cx="8" cy="8" r="5.5" />
        <path d="m5.8 5.8 4.4 4.4m0-4.4-4.4 4.4" />
      </svg>
    </span>
  );
}

export function formatCompactSessionTime(raw?: string): string {
  if (!raw) return '';
  const ts = Date.parse(raw);
  if (!Number.isFinite(ts)) return '';
  const diffSec = Math.max(0, Math.floor((Date.now() - ts) / 1000));
  if (diffSec < 60) return '刚刚';
  const diffMin = Math.floor(diffSec / 60);
  if (diffMin < 60) return `${diffMin}m`;
  const diffHour = Math.floor(diffMin / 60);
  if (diffHour < 24) return `${diffHour}h`;
  const diffDay = Math.floor(diffHour / 24);
  if (diffDay < 7) return `${diffDay}d`;
  const date = new Date(ts);
  const now = new Date();
  const md = `${date.getMonth() + 1}/${date.getDate()}`;
  return date.getFullYear() === now.getFullYear() ? md : `${String(date.getFullYear()).slice(-2)}/${md}`;
}
