import { memo } from 'react';
import { shortcut } from '../../../lib/interaction.js';
import { ActionButton } from '../../ui/ActionButton.js';
import { StatusPill } from '../../ui/StatusPill.js';

export interface ReviewBottomBarProps {
  queuedCount: number;
  submittingComments?: boolean;
  onSubmitComments: () => void;
  onClearComments: () => void;
  showGitActions: boolean;
  canCommit: boolean;
  selectedCount: number;
  running: boolean;
  onTriggerCommit: () => void;
  onTriggerPush: () => void;
  onTriggerPr: () => void;
}

/** 审阅主区底栏：集中展示待送回批注的一键「按批注改」入口，以及第一眼直达的提交/推送/创建 PR 操作。 */
export const ReviewBottomBar = memo(function ReviewBottomBar({
  queuedCount,
  submittingComments = false,
  onSubmitComments,
  onClearComments,
  showGitActions,
  canCommit,
  selectedCount,
  running,
  onTriggerCommit,
  onTriggerPush,
  onTriggerPr,
}: ReviewBottomBarProps) {
  if (queuedCount === 0 && !showGitActions) return null;
  return (
    <div id="review-bottom-bar" className="review-bottom-bar" role="region" aria-label="审阅底栏操作">
      {queuedCount > 0 && (
        <div className="review-bottom-comments">
          <StatusPill size="sm" tone="warn">{`待送回批注 ${queuedCount} 条`}</StatusPill>
          <ActionButton
            size="xs"
            variant="ghost"
            label="清空"
            disabled={submittingComments}
            onClick={onClearComments}
          />
          <ActionButton
            size="xs"
            variant="primary"
            label={submittingComments ? '送回中…' : `按批注改 (${queuedCount})`}
            title={`将 ${queuedCount} 条批注一次性发送给代理修改 (${shortcut('Enter')})`}
            disabled={submittingComments}
            onClick={onSubmitComments}
          />
        </div>
      )}
      {showGitActions && (
        <div className="review-bottom-git">
          {canCommit && (
            <ActionButton
              size="xs"
              variant="secondary"
              label={selectedCount > 0 ? `提交更改 (${selectedCount})` : '提交更改'}
              disabled={running}
              onClick={onTriggerCommit}
            />
          )}
          <ActionButton
            size="xs"
            variant="ghost"
            label="推送"
            disabled={running}
            onClick={onTriggerPush}
          />
          <ActionButton
            size="xs"
            variant="ghost"
            label="创建 PR"
            disabled={running}
            onClick={onTriggerPr}
          />
        </div>
      )}
    </div>
  );
});
