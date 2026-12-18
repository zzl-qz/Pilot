import { ActionButton } from '../ui/ActionButton.js';
import { IconActionButton } from '../ui/IconActionButton.js';

export function ThreadLoadingSkeleton() {
  return (
    <div className="thread-scroll-region conversation-thread">
      <div className="thread is-loading" role="status" aria-label="正在加载会话历史">
        <div className="thread-column">
          <div className="thread-skeleton-turn">
            <div className="thread-skeleton-user pilot-shimmer" />
            <div className="thread-skeleton-line is-medium pilot-shimmer" />
            <div className="thread-skeleton-line is-long pilot-shimmer" />
            <div className="thread-skeleton-line is-short pilot-shimmer" />
          </div>
          <div className="thread-skeleton-turn">
            <div className="thread-skeleton-user is-short pilot-shimmer" />
            <div className="thread-skeleton-line is-long pilot-shimmer" />
            <div className="thread-skeleton-line is-medium pilot-shimmer" />
          </div>
        </div>
      </div>
    </div>
  );
}

export function ThreadBottomButton({ visible, hasNewer = false, hint, onJump, onReturnLatest }: {
  visible: boolean;
  hasNewer?: boolean;
  hint?: string;
  onJump: () => void;
  onReturnLatest?: () => void;
}) {
  const active = visible || hasNewer;
  // 始终保留固定高度停靠带，切换显隐时绝不改变上方 .thread 滚动容器高度，避免与贴底逻辑互搏。
  return (
    <div className={`thread-bottom-dock${active ? ' is-visible' : ''}`} aria-hidden={!active || undefined}>
      {hasNewer ? (
        <ActionButton
          size="sm"
          variant="secondary"
          className="conversation-return-latest"
          label="回到最新消息"
          onClick={onReturnLatest ?? onJump}
        />
      ) : visible ? (
        <>
          <IconActionButton
            variant="secondary"
            size="md"
            className="conversation-latest"
            label="回到底部"
            onClick={onJump}
            icon={(
              <svg width="16" height="16" viewBox="0 0 20 20" aria-hidden="true">
                <path d="M10 3.5v12M5.5 11l4.5 4.5 4.5-4.5" fill="none" stroke="currentColor" strokeWidth="1.7" strokeLinecap="round" strokeLinejoin="round" />
              </svg>
            )}
          />
          {hint && (
            <span
              className="latest-hint"
              data-tone={hint === '等待批准' || hint === '等待选择' ? 'warn' : 'info'}
              aria-hidden="true"
            >
              <span className="latest-hint-dot" />
              {hint}
            </span>
          )}
        </>
      ) : null}
    </div>
  );
}

export function RetryRow({ label, onClick, disabled = false }: {
  label: string;
  onClick: () => void;
  disabled?: boolean;
}) {
  return (
    <div className="history-more-wrap">
      <ActionButton size="sm" variant="ghost" label={label} disabled={disabled} onClick={onClick} />
    </div>
  );
}
