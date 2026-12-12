import { memo, useEffect, useState, type ReactNode } from 'react';
import type { ChangeFile } from '../../../types/core.js';
import { splitPath, statusKind } from '../../../lib/changes.js';
import { useStore } from '../../../store.js';
import { statusLetter } from '../diff-format.js';
import { Icon } from '../../Icon.jsx';
import { ActionButton } from '../../ui/ActionButton.js';
import { DiffModeSwitch } from './ChangesStatusParts.jsx';
import { lineStat, UNTRACKED_LIMIT } from './shared.jsx';

export interface ChangeRowProps {
  file: ChangeFile;
  active: boolean;
  reviewed?: boolean;
  untracked?: boolean;
  selectable?: boolean;
  selected?: boolean;
  onToggleSelect?: (path: string) => void;
  confirming?: boolean;
  canUndo: boolean;
  busy: boolean;
  onAskUndo: (path: string) => void;
  onCancelUndo: () => void;
  onUndo: (path: string, isUntracked: boolean) => void;
}

/** 变更列表的一行：可选复选框 + 状态徽标 + 文件名（目录弱化）+ 已审阅标 + 增删行，悬停露出撤销。 */
export const ChangeRow = memo(function ChangeRow({
  file,
  active,
  reviewed,
  untracked,
  selectable,
  selected,
  onToggleSelect,
  confirming,
  canUndo,
  busy,
  onAskUndo,
  onCancelUndo,
  onUndo
}: ChangeRowProps) {
  const { name, dir } = splitPath(file.path);
  if (confirming && canUndo) {
    return (
      <div className="change-row is-confirm">
        <span className={`change-status is-${statusKind(file.status)}`}>{statusLetter(file.status)}</span>
        <span className="change-row-main">
          <span className="change-row-confirm">
            撤销 <b>{name}</b> 的改动？
          </span>
          <span className="change-row-dir">{untracked ? '未跟踪文件会被删除' : '放弃工作区未暂存改动（不影响已暂存内容）'}</span>
        </span>
        <span className="change-row-actions">
          <ActionButton size="xs" variant="danger" label="撤销" disabled={busy} onClick={() => onUndo(file.path, Boolean(untracked))} />
          <ActionButton size="xs" variant="ghost" label="取消" disabled={busy} onClick={onCancelUndo} />
        </span>
      </div>
    );
  }
  return (
    <div className={`change-row-wrap${active ? ' is-active' : ''}${reviewed ? ' is-reviewed' : ''}`}>
      {selectable && (
        <label className="change-select-cell" title={`勾选 ${file.path} 参与提交`}>
          <input
            type="checkbox"
            checked={Boolean(selected)}
            disabled={busy}
            aria-label={`选择提交 ${file.path}`}
            onChange={() => onToggleSelect?.(file.path)}
          />
        </label>
      )}
      <ActionButton
        variant="ghost"
        size="sm"
        className={`change-row${active ? ' is-active' : ''}`}
        label={file.path}
        title={file.path}
        onClick={() => useStore.getState().setUi({ changeView: file.path })}
      >
        <span className={`change-status is-${statusKind(file.status)}`}>{statusLetter(file.status)}</span>
        <span className="change-row-main">
          <span className="change-row-name">{name}</span>
          {dir && <span className="change-row-dir">{dir}</span>}
        </span>
        {reviewed && <span className="change-reviewed-mark" title="已审阅" aria-label="已审阅">✓</span>}
        {!untracked && lineStat(file, 'change-row-stat')}
      </ActionButton>
      {canUndo && (
        <ActionButton
          size="xs"
          variant="ghost"
          className="change-undo"
          title={`撤销 ${file.path} 的改动`}
          label={`撤销 ${file.path} 的改动`}
          disabled={busy}
          onClick={() => onAskUndo(file.path)}
        >
          撤销
        </ActionButton>
      )}
    </div>
  );
});

export interface ChangeFilesSectionProps {
  sessionId: string;
  tracked: ChangeFile[];
  untracked: ChangeFile[];
  empty: boolean;
  loading: boolean;
  hasError: boolean;
  scoped: boolean;
  runActive: boolean;
  changesState: string;
  emptyMessage: string;
  view: string | null | undefined;
  reviewedPaths: Set<string>;
  showCheckboxes: boolean;
  selectedSet: Set<string>;
  onToggleSelect: (path: string) => void;
  filesCollapsed: boolean;
  onToggleFilesCollapsed: () => void;
  diffMode: 'unified' | 'split' | 'all';
  onChangeDiffMode: (next: 'unified' | 'split' | 'all') => void;
  confirmPath: string | null;
  canUndo: boolean;
  busy: boolean;
  showUntracked: boolean;
  onToggleUntracked: () => void;
  onAskUndo: (path: string) => void;
  onCancelUndo: () => void;
  onUndo: (path: string, isUntracked: boolean) => void;
  children: ReactNode;
}

/** 独立持有文件路径筛选 query 状态，输入筛选词时不触发父级 ChangesPanel 或 4,000 行 DiffView 重渲染。 */
export const ChangeFilesSection = memo(function ChangeFilesSection({
  sessionId,
  tracked,
  untracked,
  empty,
  loading,
  hasError,
  scoped,
  runActive,
  changesState,
  emptyMessage,
  view,
  reviewedPaths,
  showCheckboxes,
  selectedSet,
  onToggleSelect,
  filesCollapsed,
  onToggleFilesCollapsed,
  diffMode,
  onChangeDiffMode,
  confirmPath,
  canUndo,
  busy,
  showUntracked,
  onToggleUntracked,
  onAskUndo,
  onCancelUndo,
  onUndo,
  children
}: ChangeFilesSectionProps) {
  const [query, setQuery] = useState('');

  useEffect(() => {
    setQuery('');
  }, [sessionId]);

  const keyword = query.trim().toLowerCase();
  const visibleTracked = keyword
    ? tracked.filter((file) => file.path.toLowerCase().includes(keyword))
    : tracked;
  const visibleUntracked = keyword
    ? untracked.filter((file) => file.path.toLowerCase().includes(keyword))
    : untracked;

  const renderRow = (file: ChangeFile, isUntracked: boolean) => (
    <ChangeRow
      key={file.path}
      file={file}
      active={view === file.path}
      reviewed={reviewedPaths.has(file.path)}
      untracked={isUntracked || undefined}
      selectable={showCheckboxes}
      selected={selectedSet.has(file.path)}
      onToggleSelect={onToggleSelect}
      confirming={confirmPath === file.path}
      canUndo={canUndo}
      busy={busy}
      onAskUndo={onAskUndo}
      onCancelUndo={onCancelUndo}
      onUndo={onUndo}
    />
  );

  const listCollapsed = filesCollapsed && Boolean(view);
  const totalVisibleFiles = tracked.length > 0 ? tracked.length : untracked.length;

  return (
    <>
      {!empty && (
        <div className="changes-toolbar">
          <div className="changes-toolbar-left">
            {view ? (
              <ActionButton
                size="xs"
                variant="ghost"
                className={`changes-files-toggle${listCollapsed ? ' is-collapsed' : ''}`}
                icon={<Icon name="chevron" />}
                label={listCollapsed ? `展开改动文件 (${totalVisibleFiles})` : `收起改动文件 (${totalVisibleFiles})`}
                aria-expanded={!listCollapsed}
                aria-controls="change-files"
                onClick={onToggleFilesCollapsed}
              >
                {`文件 ${totalVisibleFiles}`}
              </ActionButton>
            ) : (
              <span className="changes-toolbar-label">{`文件 ${totalVisibleFiles}`}</span>
            )}
            {tracked.length > 5 && !listCollapsed && (
              <>
                <input
                  className="changes-search"
                  placeholder="筛选路径"
                  aria-label="筛选变更文件"
                  value={query}
                  onChange={(event) => setQuery(event.target.value)}
                />
                <span className="changes-filter-count">
                  {`${visibleTracked.length}/${tracked.length}`}
                </span>
              </>
            )}
          </div>
          <div className="changes-toolbar-right">
            <DiffModeSwitch diffMode={diffMode} onChange={onChangeDiffMode} />
          </div>
        </div>
      )}
      <div className="changes-body">
        {!scoped && changesState === 'loading' && empty && <p className="panel-empty change-empty">读取变更中…</p>}
        {empty && !loading && !hasError && (
          <div className="changes-empty-state">
            <span className="changes-empty-icon" aria-hidden="true">
              <svg viewBox="0 0 20 20" width="16" height="16" fill="none" stroke="currentColor" strokeWidth="1.5" strokeLinecap="round" strokeLinejoin="round">
                <circle cx="10" cy="10" r="7.5" />
                <path d="M7 10.2l2 2 4-4.2" />
              </svg>
            </span>
            <p className="changes-empty-title">{emptyMessage}</p>
            {scoped && runActive && (
              <p className="changes-empty-hint">当前轮次仍在执行，完成后将展示逐行差异。</p>
            )}
          </div>
        )}
        {!empty && !listCollapsed && (
          <div id="change-files" className="change-files">
            {visibleTracked.map((file) => renderRow(file, false))}
            {keyword && !visibleTracked.length && <p className="change-more">{`没有匹配「${query}」的文件。`}</p>}
            {untracked.length > 0 && (
              <ActionButton
                variant="ghost"
                size="sm"
                className={`change-row change-untracked-toggle${showUntracked ? ' is-open' : ''}`}
                label={`未跟踪文件 ${untracked.length}`}
                aria-expanded={showUntracked}
                onClick={onToggleUntracked}
              >
                <span className="change-status is-untracked">?</span>
                <span className="change-row-main">
                  <span className="change-row-name">{`未跟踪文件 · ${untracked.length}`}</span>
                  <span className="change-row-dir">{showUntracked ? '点击收起' : '没纳入版本管理，点开可看全文'}</span>
                </span>
                <span className="change-row-stat">{showUntracked ? '收起' : '展开'}</span>
              </ActionButton>
            )}
            {showUntracked && visibleUntracked.slice(0, UNTRACKED_LIMIT).map((file) => renderRow(file, true))}
            {showUntracked && visibleUntracked.length > UNTRACKED_LIMIT && (
              <p className="change-more">{`还有 ${visibleUntracked.length - UNTRACKED_LIMIT} 个未跟踪文件没列出，建议先清理或写进 .gitignore。`}</p>
            )}
            {showUntracked && keyword && !visibleUntracked.length && (
              <p className="change-more">{`未跟踪文件里没有匹配「${query}」的。`}</p>
            )}
          </div>
        )}
        {children}
      </div>
    </>
  );
});
