import { ActionButton } from '../../ui/ActionButton.js';
import { SelectField } from '../../ui/SelectField.js';
import type { ReviewReport } from './shared.jsx';

interface ChangeCountsSummary {
  total: number;
  tracked: number;
  untracked: number;
  display: number;
}

interface ChangeLineTotals {
  added: number;
  removed: number;
  known: boolean;
  note?: string | null;
}

/** 统一推导变更面板的空态与汇总文案。 */
export function deriveChangesSummary({
  scoped,
  runReport,
  runId,
  runActive,
  loading,
  runError,
  changesState
}: {
  scoped: boolean;
  runReport?: ReviewReport;
  runId: string | null | undefined;
  runActive: boolean;
  loading: boolean;
  runError?: string;
  changesState: string;
}): { emptyMessage: string; totalSummary: string } {
  let emptyMessage = scoped && runReport?.snapshot ? '本轮没有改动' : '暂无未提交改动';
  if (scoped && !runId) emptyMessage = '还没有运行记录';
  if (scoped && runActive) emptyMessage = '本轮结束后显示逐行差异';
  if (loading) emptyMessage = '读取中…';
  if (scoped ? runError : changesState === 'error') emptyMessage = '变更读取失败';
  const totalSummary = loading || (scoped && (runActive || !runId || runError)) || (!scoped && changesState === 'error')
    ? emptyMessage
    : '0 个文件';
  return { emptyMessage, totalSummary };
}

/** 变更面板顶栏左侧：统一审阅范围下拉（工作区/最近一轮/当前分支）与紧凑计数摘要。 */
export function ChangesTotalsMeta({
  scope,
  isGit,
  isBranchScope = false,
  branchSummary = '',
  lastRunId,
  empty,
  loading,
  totalSummary,
  counts,
  reviewedCount,
  trackedCount,
  totals,
  onScopeChange
}: {
  scope: string;
  isGit: boolean;
  isBranchScope?: boolean;
  branchSummary?: string;
  lastRunId: string | null | undefined;
  empty: boolean;
  loading: boolean;
  totalSummary: string;
  counts: ChangeCountsSummary;
  reviewedCount: number;
  trackedCount: number;
  totals: ChangeLineTotals;
  onScopeChange: (nextScope: string) => void;
}) {
  const scopeHint = scope === 'workspace'
    ? '包含你和其他任务的未提交改动'
    : scope === 'branch'
      ? '对比当前分支相对基线分支的全部已提交改动'
      : '仅显示所选任务轮次范围内的改动';

  const totalsSummary = [
    counts.tracked > 0 ? `${counts.display} 个文件` : `未跟踪 ${counts.display}`,
    counts.tracked > 0 && counts.untracked > 0 ? `未跟踪 ${counts.untracked}` : '',
    reviewedCount > 0 ? `已审阅 ${reviewedCount}/${counts.display}` : '',
    trackedCount > 0 ? (totals.known ? `+${totals.added} −${totals.removed}` : totals.note || '行数未知') : ''
  ].filter(Boolean).join(' · ');

  return (
    <div className="changes-meta">
      <SelectField
        size="xs"
        wrapperClassName="changes-scope-wrap"
        className="changes-scope-select"
        aria-label="审阅范围"
        aria-description="切换查看工作区未提交改动、最近一轮或当前分支相对基线的改动"
        title={scopeHint}
        value={scope}
        onChange={(event) => onScopeChange(event.target.value)}
      >
        <option value="workspace" disabled={!isGit}>工作区改动</option>
        <option value="run" disabled={isGit && !lastRunId}>最近一轮</option>
        <option value="branch" disabled={!isGit}>当前分支</option>
        {scope === 'selected' && <option value="selected">所选轮次</option>}
      </SelectField>
      {empty ? (
        <span id="changes-totals" className="changes-totals">
          <span className="changes-count" role={loading ? 'status' : undefined}>{totalSummary}</span>
        </span>
      ) : (
        <span id="changes-totals" className="changes-totals" title={totalsSummary}>
          <span className="changes-count">
            {counts.tracked > 0 ? `${counts.display} 个文件` : `未跟踪 ${counts.display}`}
          </span>
          {counts.tracked > 0 && counts.untracked > 0 && (
            <span className="changes-untracked-count" title="未纳入 Git 版本管理的新增文件，可展开下方列表查看">
              {`未跟踪 ${counts.untracked}`}
            </span>
          )}
          {reviewedCount > 0 && (
            <span className="changes-reviewed-progress" title="当前会话已标记审阅的改动文件">
              {`已审阅 ${reviewedCount}/${counts.display}`}
            </span>
          )}
          {trackedCount > 0 && (totals.known ? (
            <span className="changes-line-counts" title="已跟踪文件的增删行数">
              <span className="add">+{totals.added}</span>
              <span className="del">−{totals.removed}</span>
            </span>
          ) : (
            <span className="changes-line-counts" title={totals.note || '部分文件没算出逐行差异'}>
              <span className="changes-unknown">行数未知</span>
            </span>
          ))}
          {isBranchScope && branchSummary && (
            <span className="changes-branch-meta" title={branchSummary}>{branchSummary}</span>
          )}
        </span>
      )}
    </div>
  );
}

/** 差异展示模式切换组（统一 / 分栏 / 全部统一）。 */
export function DiffModeSwitch({
  diffMode,
  onChange
}: {
  diffMode: 'unified' | 'split' | 'all';
  onChange: (next: 'unified' | 'split' | 'all') => void;
}) {
  return (
    <div className="diff-mode-switch" role="group" aria-label="差异展示模式">
      <ActionButton size="xs" variant="ghost" label="统一" active={diffMode === 'unified'} onClick={() => onChange('unified')} />
      <ActionButton size="xs" variant="ghost" label="分栏" active={diffMode === 'split'} onClick={() => onChange('split')} />
      <ActionButton size="xs" variant="ghost" label="全部统一" active={diffMode === 'all'} onClick={() => onChange('all')} />
    </div>
  );
}

/** 变更面板顶栏下方状态与错误提示条。 */
export function ChangesStatusBanners({
  scoped,
  scope,
  runReport,
  runError,
  fileCount,
  gitError,
  gitFeedback,
  restoring,
  changesState,
  empty
}: {
  scoped: boolean;
  scope: string;
  runReport?: ReviewReport;
  runError?: string;
  fileCount: number;
  gitError: string;
  gitFeedback: string;
  restoring: boolean;
  changesState: string;
  empty: boolean;
}) {
  return (
    <>
      {scoped && runReport && !runReport.snapshot && fileCount > 0 && (
        <p className="review-scope-note" role="status">
          {runReport.gitRepository ? '这轮没有保存逐行快照，差异仍相对 HEAD，可能包含本轮之外的修改。' : '这轮只有文件记录，无法查看逐行差异。'}
        </p>
      )}
      {scoped && runError && <p className="changes-progress changes-alert" role="alert">{runError}</p>}
      {scoped && runReport?.truncated && <p className="changes-progress" role="status">本轮改动超过展示上限，部分文件或补丁已截断。</p>}
      {gitError && <p role="alert" className="changes-progress git-tools-error">{gitError}</p>}
      {!gitError && gitFeedback && <p role="status" className="changes-progress">{gitFeedback}</p>}
      {restoring && <p className="changes-progress">撤销中…</p>}
      {changesState === 'error' && scope === 'workspace' && (
        <p className="changes-progress changes-alert" role="alert">读取失败，请刷新重试。{!empty && '当前显示上次读取的改动。'}</p>
      )}
    </>
  );
}
