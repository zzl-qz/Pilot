import { useStore } from '../../store.js';
import { ActionButton } from '../ui/index.js';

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
  if (inspectorOpen || !files || !files.length) return null;
  // 若消息流末尾的运行结果卡已经紧贴输入框展示同一批改动文件，则不重复叠放第二条改动列表。
  if (lastResultFiles?.length) {
    const shown = new Set(lastResultFiles.map((item) => item.path));
    if (files.every((file) => shown.has(file.path))) return null;
  }
  // 这条汇总读的是工作区 git diff，行数都由补丁算出来，不存在「未知」的情况
  let added = 0;
  let removed = 0;
  for (const file of files) {
    added += Number(file.added) || 0;
    removed += Number(file.removed) || 0;
  }
  const openReview = (filePath?: string) => {
    const target = filePath || files[0]?.path || '';
    useStore.getState().setUi({ inspectorOpen: true, inspectorTab: 'changes', changeView: target });
  };
  const visibleFiles = files.slice(0, 3);
  const extraCount = files.length - visibleFiles.length;
  return (
    <div id="composer-changes-strip" className="composer-changes-strip" role="region" aria-label="本次工作区改动汇总">
      <div className="composer-changes-summary">
        <span className="composer-changes-dot" aria-hidden="true" />
        <span className="composer-changes-count">{files.length} 个文件改动</span>
        {(added > 0 || removed > 0) && (
          <span className="composer-changes-diff tabular-nums" aria-label={`新增 ${added} 行，删除 ${removed} 行`}>
            {added > 0 && <span className="diff-add">+{added}</span>}
            {removed > 0 && <span className="diff-del">-{removed}</span>}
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
