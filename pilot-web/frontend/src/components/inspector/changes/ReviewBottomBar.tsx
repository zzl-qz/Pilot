import { memo } from 'react';
import { shortcut } from '../../../lib/interaction.js';
import { Icon } from '../../Icon.jsx';
import { ActionButton } from '../../ui/ActionButton.js';
import { IconActionButton } from '../../ui/IconActionButton.js';
import { StatusPill } from '../../ui/StatusPill.js';
import type { GitDrawerKind, GitFeedbackBanner } from './shared.jsx';

export interface ReviewBottomBarProps {
  queuedCount: number;
  submittingComments?: boolean;
  onSubmitComments: () => void;
  onClearComments: () => void;
  dockFeedback?: GitFeedbackBanner | null;
  onDismissFeedback?: () => void;
  showGitActions: boolean;
  canCommit: boolean;
  fileCount: number;
  selectedCount: number;
  running: boolean;
  activeDrawer: GitDrawerKind | null;
  currentBranch?: string;
  onToggleDrawer: (drawer: GitDrawerKind) => void;
}

/** 审阅底部统一停靠条：按需整合批注队列「按批注改」与紧凑 Git 操作（工具 / 历史 / 准备提交 / 推送 / 创建 PR）。 */
export const ReviewBottomBar = memo(function ReviewBottomBar({
  queuedCount,
  submittingComments = false,
  onSubmitComments,
  onClearComments,
  dockFeedback,
  onDismissFeedback,
  showGitActions,
  canCommit,
  fileCount,
  selectedCount,
  running,
  activeDrawer,
  currentBranch,
  onToggleDrawer,
}: ReviewBottomBarProps) {
  if (queuedCount === 0 && !showGitActions && !dockFeedback) return null;
  return (
    <div id="review-bottom-bar" className="review-bottom-bar" role="region" aria-label="审阅底栏操作">
      {queuedCount > 0 && (
        <div className="review-bottom-comments">
          <StatusPill size="sm" tone="warn">{`待送回批注 ${queuedCount} 条`}</StatusPill>
          <div className="review-bottom-comment-actions">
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
        </div>
      )}
      {dockFeedback && !activeDrawer && (
        <div
          className={`review-dock-feedback git-commit-feedback${dockFeedback.error ? ' is-error' : ' is-ok'}`}
          role={dockFeedback.error ? 'alert' : 'status'}
        >
          <span className="review-dock-feedback-text">
            {dockFeedback.text}
            {dockFeedback.linkUrl && (
              <>
                {' '}
                <a href={dockFeedback.linkUrl} target="_blank" rel="noopener noreferrer">
                  {dockFeedback.linkLabel || dockFeedback.linkUrl}
                </a>
              </>
            )}
          </span>
          {onDismissFeedback && (
            <IconActionButton
              size="xs"
              variant="ghost"
              label="关闭提示"
              icon={<Icon name="close" />}
              onClick={onDismissFeedback}
            />
          )}
        </div>
      )}
      {showGitActions && (
        <div className="review-bottom-row">
          <div className="review-bottom-left">
            <ActionButton
              id="review-git-tools-btn"
              size="xs"
              variant={activeDrawer === 'tools' || activeDrawer === 'amend' ? 'secondary' : 'ghost'}
              className="review-branch-btn"
              icon={<Icon name="branch" />}
              aria-expanded={activeDrawer === 'tools' || activeDrawer === 'amend'}
              aria-controls="git-tools-drawer"
              title="切换本地分支、stash 与修改上次提交"
              label={currentBranch ? `Git 工具 · ${currentBranch}` : 'Git 工具'}
              onClick={() => onToggleDrawer('tools')}
            >
              {currentBranch || 'Git 工具'}
            </ActionButton>
            <ActionButton
              id="review-git-history-btn"
              size="xs"
              variant={activeDrawer === 'history' ? 'secondary' : 'ghost'}
              icon={<Icon name="clock" />}
              aria-expanded={activeDrawer === 'history'}
              aria-controls="git-history-drawer"
              title="查看近期提交历史"
              label="近期提交"
              onClick={() => onToggleDrawer('history')}
            >
              历史
            </ActionButton>
            {canCommit && (
              <span className="git-commit-count" title={`已选 ${selectedCount}/${fileCount} 个改动文件`}>
                {`${selectedCount}/${fileCount}`}
              </span>
            )}
          </div>
          <div className="review-bottom-git">
            {canCommit && (
              <ActionButton
                size="xs"
                variant={activeDrawer === 'commit' ? 'primary' : 'secondary'}
                aria-expanded={activeDrawer === 'commit'}
                aria-controls="git-commit-drawer"
                label="准备提交"
                disabled={running}
                onClick={() => onToggleDrawer('commit')}
              />
            )}
            <ActionButton
              size="xs"
              variant={activeDrawer === 'push' ? 'secondary' : 'ghost'}
              aria-expanded={activeDrawer === 'push'}
              label="推送"
              disabled={running}
              onClick={() => onToggleDrawer('push')}
            />
            <ActionButton
              size="xs"
              variant={activeDrawer === 'pr' ? 'secondary' : 'ghost'}
              aria-expanded={activeDrawer === 'pr'}
              label="创建 PR"
              disabled={running}
              onClick={() => onToggleDrawer('pr')}
            />
          </div>
        </div>
      )}
    </div>
  );
});
