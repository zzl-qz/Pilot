import { useStore } from '../../store.js';
import { countChangeFiles, sumChangeLines } from '../../lib/changes.js';
import { ActionButton } from '../ui/ActionButton.js';

/** 改动文件汇总条：审阅面板收起且工作区有变更时显示，点击文件名或操作按钮直达 diff。 */
export function ComposerChangesStrip() {
  const files = useStore((state) => state.changeReport?.files);
  const inspectorOpen = useStore((state) => state.ui.inspectorOpen);
  // 只追踪末尾 result 行的 changedFiles 引用，避免流式回复更新末尾 turn 时 60fps 重渲染。
  const lastResultFiles = useStore((state) => {
    const rows = state.thread?.rows;
    const lastRow = rows?.[rows.length - 1];
    return lastRow?.type === 'result' ? lastRow.changedFiles : null;
  });
  const counts = countChangeFiles(files);
  if (inspectorOpen || !files || counts.display === 0) return null;
  const trackedFiles = files.filter((file) => file && file.status !== '??');
  const untrackedFiles = files.filter((file) => file && file.status === '??');
  const primaryFiles = counts.tracked > 0 ? trackedFiles : untrackedFiles;
  // 若消息流末尾的运行结果卡已经紧贴输入框展示同一批改动文件，则不重复叠放第二条改动列表。
  if (lastResultFiles?.length) {
    const shown = new Set(lastResultFiles.map((item) => item.path));
    if (primaryFiles.every((file) => shown.has(file.path))) return null;
  }
  const lineTotals = counts.tracked > 0 ? sumChangeLines(trackedFiles) : null;
  const openReview = (filePath?: string) => {
    const target = filePath || primaryFiles[0]?.path || '';
    useStore.getState().setUi({ inspectorOpen: true, inspectorTab: 'changes', changeView: target });
  };
  const visibleFiles = primaryFiles.slice(0, 3);
  const extraCount = primaryFiles.length - visibleFiles.length;
  return (
    <div id="composer-changes-strip" className="composer-changes-strip" role="region" aria-label="本次工作区改动汇总">
      <div className="composer-changes-summary">
        <span className="composer-changes-dot" aria-hidden="true" />
        <span className="composer-changes-count">
          {counts.tracked > 0 ? `${counts.display} 个文件改动` : `${counts.display} 个未跟踪文件`}
          {counts.tracked > 0 && counts.untracked > 0 ? ` · 未跟踪 ${counts.untracked}` : ''}
        </span>
        {lineTotals && !lineTotals.known && (
          <span className="composer-changes-diff" title={lineTotals.note || '部分文件未算出逐行差异'}>
            行数未知
          </span>
        )}
        {lineTotals && lineTotals.known && (lineTotals.added > 0 || lineTotals.removed > 0) && (
          <span className="composer-changes-diff tabular-nums" aria-label={`新增 ${lineTotals.added} 行，删除 ${lineTotals.removed} 行`}>
            {lineTotals.added > 0 && <span className="diff-add">+{lineTotals.added}</span>}
            {lineTotals.removed > 0 && <span className="diff-del">-{lineTotals.removed}</span>}
          </span>
        )}
      </div>
      <div className="composer-changes-files">
        {visibleFiles.map((file) => {
          const base = String(file.path || '').split(/[\\/]/).filter(Boolean).pop() || file.path;
          return (
            <ActionButton
              key={file.path}
              variant="subtle"
              size="xs"
              className="composer-change-chip"
              label={base}
              title={file.path}
              onClick={() => openReview(file.path)}
            >
              <span className="composer-change-chip-name">{base}</span>
            </ActionButton>
          );
        })}
        {extraCount > 0 && <span className="composer-changes-more tabular-nums">+{extraCount}</span>}
      </div>
      <ActionButton
        variant="subtle"
        size="xs"
        className="composer-changes-action"
        label="审阅改动"
        endContent={<span aria-hidden="true">→</span>}
        onClick={() => openReview()}
      />
    </div>
  );
}
