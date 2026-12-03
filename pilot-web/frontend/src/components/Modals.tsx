import type * as S from '../types/server.js';
import type { ApiResults } from '../types/api.js';
import type { SessionSummary } from '../types/core.js';
type PaletteItem = { label: string; hint: string; run: () => unknown };
import { errorInfo } from '../lib/errors.js';
import { Suspense, lazy, useEffect, useId, useRef, useState } from 'react';
import { Button } from '@astryxdesign/core/Button';
import { TextArea } from '@astryxdesign/core/TextArea';
import { TextInput } from '@astryxdesign/core/TextInput';
import { Modal } from './Modal.jsx';
import { useStore } from '../store.js';
import { api } from '../api.js';
import { Icon, FileIcon } from './Icon.jsx';
import { writeClipboard } from '../lib/clipboard.js';
import { downloadSessionExport, exportFailureMessage, saveSessionMarkdown } from '../lib/session-export.js';
import { buildTranscript } from '../lib/transcript.js';
import { SessionActionDialog } from './SessionActionDialog.jsx';
import { ErrorBoundary } from './ErrorBoundary.jsx';
import { filterPaletteActions } from '../lib/commands.js';
import { shortcut } from '../lib/interaction.js';
import { verificationLabel, verificationHint, verificationTone, verificationNeedsRerun } from '../lib/verification/run.js';

const ProjectEditor = lazy(() => import('./ProjectEditor.jsx').then(m => ({ default: m.ProjectEditor })));
const SettingsModal = lazy(() => import('./Settings.jsx').then(m => ({ default: m.SettingsModal })));
const MobileConnectionContent = lazy(() => import('./MobileConnection.jsx').then(m => ({ default: m.MobileConnectionContent })));
import { reverifyPrompt } from '../lib/verification/products.js';
import { splitAttachmentMarkers } from '../lib/attachments/attachments.js';
import { toolArgsText, toolLabel } from '../lib/tool-meta.js';

export { Modal };

/** 任务契约状态 → 中文（与旧版 renderTaskContract 的映射一致）。 */
const TASK_STATUS_LABELS: Record<string, string> = {
  ACTIVE: '执行中', RUNNING: '执行中', WAITING_APPROVAL: '等待批准',
  PAUSED: '已暂停', INTERRUPTED: '已中断', CANCELLED: '已取消',
  AWAITING_REVIEW: '待验收', COMPLETED: '已验收', FAILED: '待处理',
  BLOCKED: '遇到阻塞', BUDGET_LIMITED: '已达预算',
  WAITING: '等待外部事件', NEED_INPUT: '需要输入',
  UNVERIFIED: '结果未验证', NO_PROGRESS: '暂无有效进展', REVIEW_UNAVAILABLE: '核验暂不可用'
};
const EXECUTION_MODES: Record<string, string> = { DIRECT: '普通执行', GOAL: '持续推进目标' };

/** 任务契约：目标 / 约束 / 验收记录 / 执行评估，随事件更新，可手动补充约束。 */
export function TaskContract() {
  const task = useStore((state) => state.task);
  const dirty = useStore(state => state.taskDirty);
  const busy = useStore(state => state.taskBusy);
  const running = useStore(state => state.running);
  const [constraints, setConstraints] = useState('');
  const [criteria, setCriteria] = useState('');
  const [open, setOpen] = useState(false);
  const [newCriterion, setNewCriterion] = useState('');

  useEffect(() => {
    setConstraints((task?.constraints || []).join('\n'));
    setCriteria((task?.acceptance || [])
      .map((item) => `${item.checked ? '[x]' : '[ ]'} ${item.text || ''}${item.evidence ? ` —— ${item.evidence}` : ''}`)
      .join('\n'));
  }, [task]);

  if (!task) {
    return null;
  }
  const goal = task.originalGoal || task.goal || '';
  const goalParts = splitAttachmentMarkers(goal);
  const displayGoal = goalParts.body || (goalParts.files.length
    ? `查看附件：${goalParts.files.map(file => file.name).join('、')}`
    : goal);
  // 顶栏单行摘要去掉裸 Markdown 反引号与多余空白，避免把原始源码符号直接铺在标题栏。
  const summaryGoal = displayGoal.replace(/`+/g, '').replace(/\s+/g, ' ').trim();
  const items = Array.isArray(task.acceptance) ? task.acceptance : [];
  const checked = items.filter((item) => item.checked).length;
  const status = String(task.status || '').toUpperCase();
  // 没有验收条件时 COMPLETED 只代表正常收尾，不能显示成「已验收」
  const lifecycle = status === 'COMPLETED' && !items.length
    ? '执行结束'
    : (TASK_STATUS_LABELS[status] || status || '已保存');
  const execution = task.execution || null;
  const hasExplicitContract = Boolean(
    (task.constraints || []).length
    || items.length
    || (task.corrections || []).length
    || execution?.gap
    || (execution?.criteria || []).length
    || ['AWAITING_REVIEW', 'FAILED', 'BLOCKED', 'UNVERIFIED', 'NO_PROGRESS', 'BUDGET_LIMITED', 'NEED_INPUT'].includes(status)
  );
  return (
    <details id="task-contract" className={`task-contract${hasExplicitContract ? '' : ' is-quiet'}`} open={open} onToggle={(event) => setOpen(event.currentTarget.open)}>
      <summary id="task-contract-summary">
        <span className="task-contract-label">任务契约</span>
        <span className="task-contract-goal" title={displayGoal}>{summaryGoal || '未设定目标'}</span>
        <span className="task-contract-status">{lifecycle}{items.length ? ` · 验收 ${checked}/${items.length}` : ''}</span>
      </summary>
      <div className="task-contract-body">
        <p id="task-original-goal"><b>目标：</b>{displayGoal || '（未设定）'}</p>
        {execution && (
          <div id="task-execution" className="task-execution">
            <p className="task-help">
              {EXECUTION_MODES[execution.mode] || execution.mode}
              {' · '}
              {verificationLabel(execution.phase)}
              {execution.requests != null ? ` · 已调用模型 ${execution.requests} 次` : ''}
            </p>
            {execution.reason && <p className="task-help">{execution.reason}</p>}
            <div className="task-verification" data-tone={verificationTone(execution.phase)} data-verification-phase={execution.phase}>
              <p><span className="task-verification-badge">{verificationLabel(execution.phase)}</span>
                {verificationHint(execution.phase)}</p>
              {verificationNeedsRerun(execution.phase) && <button className="btn" disabled={running} onClick={() => {
                // 让会话按当前文件重新跑一次验证；不做「重放上次命令」，因为历史证据只存了结果摘要。
                void useStore.getState().submitInput(reverifyPrompt(verificationHint(execution.phase)));
              }}>重新验证</button>}
            </div>
            {(execution.criteria || []).length > 0 && (
              <ul className="task-criteria">
                {execution.criteria.map((criterion, index) => (
                  <li key={index}>
                    {`${criterion.required === false ? '[可选]' : '[必需]'} ${criterion.outcome}；验证：${criterion.verification}`}
                  </li>
                ))}
              </ul>
            )}
            {execution.gap && <p className="task-help">当前缺口：{execution.gap}</p>}
          </div>
        )}
        {(task.corrections || []).length > 0 && (
          <div id="task-corrections" className="task-corrections">
            <p className="task-help">已记录的引导</p>
            <ol>{(task.corrections || []).map((text, index) => <li key={index}>{text}</li>)}</ol>
          </div>
        )}
        <div className="task-contract-fields">
          <TextArea id="task-constraints" label="约束（每行一条）" width="100%" value={constraints}
            onChange={value => { setConstraints(value); useStore.setState(draft => { draft.taskDirty = true; draft.taskDraftRevision++; }); }} rows={3} />
          <TextArea id="task-acceptance" label="验收记录" description="每行一条，用 [x] 标记完成，可接「—— 证据」。"
            width="100%" value={criteria} onChange={value => { setCriteria(value); useStore.setState(draft => { draft.taskDirty = true; draft.taskDraftRevision++; }); }} rows={4} />
        </div>
        <div className="task-contract-actions">
          <TextInput id="task-add-criterion" label="追加验收标准" isLabelHidden placeholder="追加验收标准…"
            value={newCriterion} onChange={setNewCriterion} onEnter={() => {
              if (newCriterion.trim()) {
                setCriteria(current => `${current}\n[ ] ${newCriterion.trim()}`.trim());
                setNewCriterion('');
                useStore.setState(draft => { draft.taskDirty = true; draft.taskDraftRevision++; });
              }
            }} />
          <Button id="task-contract-save" label={busy ? '保存中…' : '保存要求与验收记录'} variant="primary" isDisabled={!dirty || busy}
            onClick={() => useStore.getState().saveTask(
              constraints.split('\n').map((line) => line.trim()).filter(Boolean),
              parseAcceptanceLines(criteria, items)
            )} />
        </div>
      </div>
    </details>
  );
}

/**
 * 文本框 → 接口的 acceptance。
 * 后端字段是 {checked,text,evidence}，之前发的是 {done,text}：Jackson 不认 done，
 * 勾选的验收项在保存后会全部变回未勾选，证据也丢了。
 */
function parseAcceptanceLines(text: string, previous: S.TaskControlServiceAcceptance[] = []) {
  const evidence = new Map((previous || []).map((item) => [item.text, item.evidence]));
  return String(text || '')
    .split('\n')
    .map((line) => line.trim())
    .filter(Boolean)
    .map((line) => {
      const itemChecked = /^\[[xX]\]/.test(line);
      const body = line.replace(/^\[[ xX]\]\s*/, '');
      const [main, ...rest] = body.split('——');
      const name = main.trim();
      const evidenceText = rest.join('——').trim() || evidence.get(name) || '';
      return { checked: itemChecked, text: name, evidence: evidenceText };
    });
}

function ModalLoadError({ name, close }: { name: string; close: () => void }) {
  return (
    <Modal id="modal-load-error" title={`${name}加载失败`} width={420} onClose={close}>
      <p role="alert">{name}加载或渲染失败，请关闭后重试或重新载入工作台。</p>
      <div className="workbench-worktree-actions">
        <button type="button" className="btn" onClick={close}>关闭</button>
        <button type="button" className="btn btn-primary" onClick={() => { close(); void useStore.getState().reloadWorkbench(); }}>重新载入工作台</button>
      </div>
    </Modal>
  );
}

/** 全部弹层：工作区选择 / 项目编辑 / 设置 / 命令面板 / 检查点。 */
export function Modals() {
  const picker = useStore((state) => state.ui.picker);
  const projectEditor = useStore((state) => state.ui.projectEditor);
  const settingsOpen = useStore((state) => state.ui.settingsOpen);
  const exportCopy = useStore(state => state.ui.exportCopy);
  const paletteOpen = useStore((state) => state.ui.paletteOpen);
  const checkpoint = useStore((state) => state.ui.checkpointDialog);
  const confirm = useStore((state) => state.ui.confirm);
  const workspaceConflict = useStore((state) => state.ui.workspaceConflict);
  const mobileConnectionOpen = useStore((state) => state.ui.mobileConnectionOpen);
  const shortcutsOpen = useStore((state) => state.ui.shortcutsOpen);
  const closePicker = () => useStore.getState().setUi({ picker: null });
  const closeProject = () => useStore.getState().setUi({ projectEditor: null });
  const closeSettings = () => useStore.getState().setUi({ settingsOpen: false });
  return (
    <>
      {picker && <ErrorBoundary name="工作区选择" onReset={closePicker} fallback={<ModalLoadError name="工作区选择" close={closePicker} />}><WorkspacePicker /></ErrorBoundary>}
      {projectEditor && <ErrorBoundary name="项目设置" onReset={closeProject} fallback={<ModalLoadError name="项目设置" close={closeProject} />}><Suspense fallback={null}><ProjectEditor /></Suspense></ErrorBoundary>}
      {settingsOpen && <ErrorBoundary name="设置" onReset={closeSettings} fallback={<ModalLoadError name="设置" close={closeSettings} />}><Suspense fallback={null}><SettingsModal /></Suspense></ErrorBoundary>}
      {exportCopy != null && <SessionActionDialog action={{ kind: 'copy', value: exportCopy, title: '', trigger: null }}
        onClose={() => useStore.getState().setUi({ exportCopy: null })} />}
      {paletteOpen && <Palette />}
      {checkpoint && <CheckpointDialog key={checkpoint.sequence} />}
      {confirm && <ConfirmDialog />}
      {workspaceConflict && <WorkspaceConflictModal />}
      {shortcutsOpen && <ShortcutsModal />}
      {mobileConnectionOpen && <Modal id="mobile-connection" title="连接手机" width={760} onClose={() => useStore.getState().setUi({ mobileConnectionOpen: false })}>
        <ErrorBoundary name="手机连接" onReset={() => useStore.getState().setUi({ mobileConnectionOpen: false })}><Suspense fallback={null}>
          <MobileConnectionContent onDone={() => useStore.getState().setUi({ mobileConnectionOpen: false })} />
        </Suspense></ErrorBoundary>
      </Modal>}
    </>
  );
}

/** 同一物理工作区已有其他写会话在跑时，让用户明确选择隔离并行、排队或只读，不静默撞车。 */
function WorkspaceConflictModal() {
  const dialog = useStore((state) => state.ui.workspaceConflict);
  const [busy, setBusy] = useState(false);
  const close = () => useStore.getState().setUi({ workspaceConflict: null });
  if (!dialog) return null;
  const { conflict, text, attachments, imagePositions } = dialog;
  const resolve = async (options: { conflictPolicy: 'worktree' | 'queue' | 'plan' | 'coordinate'; mode?: 'act' | 'plan' }) => {
    setBusy(true);
    try {
      close();
      await useStore.getState().submitInput(text, attachments, imagePositions, options);
    } finally {
      setBusy(false);
    }
  };
  return (
    <Modal id="workspace-conflict-dialog" title="工作区正被其他会话写入" width={560} onClose={close} dismissible={!busy} footer={<>
      <Button label="取消" isDisabled={busy} onClick={close} />
      <Button label="只读 Plan" isDisabled={busy} onClick={() => void resolve({ conflictPolicy: 'plan', mode: 'plan' })} />
      <Button label="排队等待" isDisabled={busy} onClick={() => void resolve({ conflictPolicy: 'queue' })} />
      {!conflict.operation && (
        <Button variant={conflict.gitRepository ? 'secondary' : 'primary'} label="协同并行" isDisabled={busy}
          onClick={() => void resolve({ conflictPolicy: 'coordinate' })} />
      )}
      {conflict.gitRepository && (
        <Button variant="primary" label="新建 Worktree 并行运行" isDisabled={busy}
          onClick={() => void resolve({ conflictPolicy: 'worktree' })} />
      )}
    </>}>
      <p>{conflict.message}</p>
      {conflict.workspace && <p className="checkpoint-hint">目标目录：<code>{conflict.workspace}</code></p>}
      <p className="checkpoint-hint">
        {conflict.gitRepository
          ? '推荐使用独立 Worktree：自动新建命名分支并带入未提交改动，完成后三方合并回本地并自动清理多余分支；也可选择「协同并行」在同一目录按文件原子认领与协商。'
          : '当前目录不是 Git 仓库，无法创建 Worktree：可选择「协同并行」（自动启用文件级原子认领与跨会话提醒协商，防互相覆盖与死锁），或排队等待/只读 Plan 分析。'}
      </p>
    </Modal>
  );
}

/** 通用二次确认：删除会话、清 Key、删 worktree 这类不可逆操作统一走这里。 */
function ConfirmDialog() {
  const dialog = useStore((state) => state.ui.confirm);
  const close = () => useStore.getState().setUi({ confirm: null });
  if (!dialog) return null;
  const cancel = () => {
    close();
    dialog.onCancel?.();
  };
  return (
    <Modal id="confirm-dialog" title={dialog.title || '确认操作'} onClose={cancel} initialFocus="#confirm-cancel" footer={<>
      <Button id="confirm-cancel" label="取消" onClick={cancel} />
      <Button id="confirm-ok" variant={dialog.danger ? 'destructive' : 'primary'} label={dialog.confirmText || '确定'}
        onClick={async () => {
          const pending = dialog.onConfirm?.();
          close();
          await pending;
        }} />
    </>}>
      <p className="confirm-message">{dialog.message}</p>
    </Modal>
  );
}

function ShortcutsModal() {
  const sendKey = useStore((state) => state.alertPrefs.sendKey);
  const close = () => useStore.getState().setUi({ shortcutsOpen: false });
  const groups = [
    {
      title: '输入与对话控制',
      items: [
        ['发送消息', sendKey === 'mod-enter' ? `${shortcut('Enter')}` : 'Enter'],
        ['换行', sendKey === 'mod-enter' ? 'Enter' : 'Shift+Enter'],
        ['切换分析 / 执行模式', 'Shift+Tab'],
        ['引用文件 / 快捷指令', '@ /'],
        ['翻阅本会话历史输入', '↑ / ↓'],
        ['中断运行中的任务', 'Esc']
      ]
    },
    {
      title: '等待审批与用户选择',
      items: [
        ['批准第一条待审批操作', 'Alt+Y'],
        ['拒绝第一条待审批操作', 'Alt+N'],
        ['快速选择第 1-9 个提问选项', 'Alt+1 .. 9'],
        ['在选项卡片内移动焦点', '↑ / ↓']
      ]
    },
    {
      title: '工作台导航',
      items: [
        ['新建任务', shortcut('N')],
        ['命令面板 / 会话跳转', shortcut('K')],
        ['搜索历史消息与书签', shortcut('Shift+F')],
        ['展开 / 收起左侧栏', shortcut('B')],
        ['展开 / 收起右侧审阅面板', shortcut('J')],
        ['打开设置', shortcut(',')],
        ['打开 / 关闭快捷键速查表', shortcut('/')]
      ]
    }
  ];
  return (
    <Modal id="shortcuts-modal" title="键盘快捷键速查" onClose={close} footer={
      <Button label="关闭" variant="primary" onClick={close} />
    }>
      <div className="shortcuts-grid">
        {groups.map((group) => (
          <section key={group.title} className="shortcuts-section">
            <h3>{group.title}</h3>
            <dl className="shortcut-list">
              {group.items.map(([label, keys]) => (
                <div key={label}><dt>{label}</dt><dd><kbd>{keys}</kbd></dd></div>
              ))}
            </dl>
          </section>
        ))}
      </div>
    </Modal>
  );
}

/* ---------- 工作区选择 ---------- */

function WorkspacePicker() {
  const picker = useStore(state => state.ui.picker);
  const workspace = useStore(state => state.workspace);
  const [roots, setRoots] = useState<(S.WorkspaceServiceRootEntry & { name?: string })[]>([]);
  const [path, setPath] = useState(workspace || '');
  const [directory, setDirectory] = useState<ApiResults['workspaceBrowse'] | null>(null);
  const [error, setError] = useState('');
  const [busy, setBusy] = useState(true);
  const [selecting, setSelecting] = useState(false);
  const [retry, setRetry] = useState<(() => void) | null>(null);
  const version = useRef(0);
  const errorRef = useRef<HTMLParagraphElement>(null);
  useEffect(() => { errorRef.current?.scrollIntoView({ block: 'nearest' }); }, [error]);

  async function browse(target: string) {
    const request = ++version.current;
    setBusy(true);
    setError('');
    setRetry(null);
    try {
      const data = await api.workspaceBrowse(target);
      if (!data || typeof data.path !== 'string') throw new Error('服务端返回空目录信息，请重试。');
      if (request !== version.current) return;
      setPath(data.path);
      setDirectory(data);
    } catch (failure) {
      if (request !== version.current) return;
      setError(errorInfo(failure).message || '无法读取该文件夹。');
      setRetry(() => () => { void browse(target); });
    } finally {
      if (request === version.current) setBusy(false);
    }
  }

  async function loadRoots() {
    const request = ++version.current;
    setBusy(true);
    setError('');
    setRetry(null);
    try {
      const data = await api.workspaceRoots();
      if (request !== version.current) return;
      const next = Array.isArray(data) ? data : [];
      setRoots(next);
      await browse(workspace || next[0]?.path || '');
    } catch (failure) {
      if (request !== version.current) return;
      setError(errorInfo(failure).message || '无法读取文件夹入口。');
      setRetry(() => () => { void loadRoots(); });
      setBusy(false);
    }
  }

  useEffect(() => {
    void loadRoots();
    return () => { version.current++; };
  }, []);

  const close = () => useStore.getState().setUi({ picker: null });
  const canPick = Boolean(directory?.path && path.trim() === directory.path && !busy && !selecting && !retry);
  async function selectDirectory() {
    if (!directory || !canPick) return;
    setSelecting(true);
    setError('');
    try {
      if (picker?.onPick) await picker.onPick(directory.path);
      else await useStore.getState().switchWorkspace(directory.path, { throwOnError: true });
      if (useStore.getState().ui.picker === picker) close();
    } catch (failure) {
      setError(errorInfo(failure).message || '无法选择该文件夹，请重试。');
    } finally {
      setSelecting(false);
    }
  }

  const entries = directory?.directories || directory?.entries || [];
  return <Modal id="picker" title={picker?.title || '选择工作区'} onClose={close} dismissible={!selecting} footer={<>
    <span id="picker-selected">{directory?.path || '选择一个文件夹'}</span>
    <Button id="picker-confirm" label={selecting ? '正在选择…' : '选择此文件夹'} variant="primary" isDisabled={!canPick} onClick={selectDirectory} />
  </>}>
    {!!roots.length && <div className="picker-roots" role="group" aria-label="常用文件夹">
      {roots.map(root => <Button key={root.path} label={root.label || root.name || root.path} isDisabled={busy || selecting}
        onClick={() => browse(root.path)} />)}
    </div>}
    <form className="picker-toolbar" onSubmit={event => {
      event.preventDefault();
      if (!busy && !selecting) void browse(path);
    }} onKeyDown={event => {
      if (event.key === 'Enter' && (event.nativeEvent.isComposing || event.keyCode === 229)) event.preventDefault();
    }}>
      <TextInput id="picker-path" label="工作区路径" size="lg" width="100%" value={path} hasSpellCheck={false} autoComplete="off"
        isDisabled={busy || selecting} onChange={setPath} />
      <Button id="picker-up" label="上一级" isDisabled={busy || selecting || !directory?.parent} onClick={() => browse(directory?.parent || '')} />
      <Button id="picker-go" label="前往" type="submit" isDisabled={busy || selecting} />
    </form>
    {busy && <p className="picker-status" role="status">正在读取文件夹…</p>}
    {error && <div className="picker-status">
      <p ref={errorRef} id="picker-error" className="pilot-inline-status" role="alert">{error}</p>
      {retry && <Button label="重试读取文件夹" onClick={retry} />}
    </div>}
    <ul id="picker-list" className="picker-list" aria-label="文件夹" aria-busy={busy}>
      {entries.map(entry => <li key={entry.path}>
        <button type="button" className="picker-item" disabled={busy || selecting} onClick={() => browse(entry.path)}>
          <FileIcon directory /><span>{entry.name || entry.path}</span><Icon name="chevron" />
        </button>
      </li>)}
      {!busy && !error && !entries.length && directory && <li className="panel-empty">这个文件夹没有子目录，可以直接选择。</li>}
    </ul>
  </Modal>;
}

/* ---------- 命令面板 ---------- */

function Palette() {
  const [query, setQuery] = useState('');
  const [index, setIndex] = useState(0);
  const sessions = useStore(state => state.sessions);
  const items = paletteItems(query, sessions);
  const activeIndex = Math.min(index, items.length - 1);
  const listId = useId();
  const close = () => useStore.getState().setUi({ paletteOpen: false });

  useEffect(() => {
    if (activeIndex >= 0) document.getElementById(`${listId}-${activeIndex}`)?.scrollIntoView({ block: 'nearest' });
  }, [activeIndex, listId]);

  function pick(item: PaletteItem | undefined) {
    if (!item) return;
    item.run();
    close();
  }

  return <Modal id="palette" title="命令面板" onClose={close}>
    <div className="palette-search">
      <Icon name="search" />
      <input id="palette-input" role="combobox" aria-label="搜索命令或对话" aria-autocomplete="list" aria-expanded="true"
        aria-controls="palette-list" aria-activedescendant={activeIndex >= 0 ? `${listId}-${activeIndex}` : undefined}
        autoComplete="off" spellCheck={false} value={query} placeholder="搜索会话或输入命令…"
        onChange={event => { setQuery(event.target.value); setIndex(0); }}
        onKeyDown={event => {
          if (event.nativeEvent.isComposing || event.keyCode === 229) return;
          if (event.key === 'Enter') {
            event.preventDefault();
            pick(items[activeIndex]);
          } else if (items.length && (event.key === 'ArrowDown' || event.key === 'ArrowUp')) {
            event.preventDefault();
            const delta = event.key === 'ArrowDown' ? 1 : -1;
            setIndex((activeIndex + delta + items.length) % items.length);
          }
        }} />
    </div>
    <ul id="palette-list" className="picker-list" role="listbox" aria-label="匹配的命令和对话">
      {items.map((item, position) => <li key={`${item.label}-${position}`} role="presentation">
        <button id={`${listId}-${position}`} type="button" role="option" tabIndex={-1} aria-selected={position === activeIndex}
          className={`picker-item${position === activeIndex ? ' is-on' : ''}`} title={item.label}
          onPointerMove={event => { if (event.pointerType === 'mouse') setIndex(position); }}
          onMouseDown={event => event.preventDefault()} onClick={() => pick(item)}>
          <span>{item.label}</span>
          {item.hint && <span className="picker-hint">{item.hint}</span>}
        </button>
      </li>)}
    </ul>
    {!items.length && <p className="pilot-inline-status" role="status">没有匹配的命令或会话。</p>}
  </Modal>;
}

/** 面板条目 = 会话 + 旧版动作表（lib/commands.js 里那份，之前没人用）。 */
function paletteItems(query: string, sessions: SessionSummary[]) {
  const needle = String(query || '').trim().toLowerCase();
  const items: PaletteItem[] = [];
  for (const session of sessions || []) {
    if (!needle || (session.title || '').toLowerCase().includes(needle)) {
      items.push({
        label: `会话 · ${session.title || '新对话'}`,
        hint: '',
        run: () => useStore.getState().activate(session.id)
      });
    }
  }
  for (const action of filterPaletteActions(query)) {
    items.push({ label: action.label, hint: action.hint || '', run: () => runPaletteAction(action.action) });
  }
  return items.slice(0, 16);
}

function runPaletteAction(action: string) {
  const state = useStore.getState();
  switch (action) {
    case 'refresh-workbench':
      state.refreshWorkbench();
      break;
    case 'reload-workbench':
      state.setUi({ paletteOpen: false });
      state.reloadWorkbench();
      break;
    case 'new-session':
      state.startNewSession();
      requestAnimationFrame(() => useStore.getState().composerApi?.focus());
      break;
    case 'pick-workspace':
      state.setUi({ picker: { title: '切换工作区' } });
      break;
    case 'toggle-theme': {
      const next = document.documentElement.dataset.theme === 'dark' ? 'light' : 'dark';
      state.setTheme(next);
      state.showNotice(next === 'dark' ? '已切换至深色外观' : '已切换至浅色外观');
      break;
    }
    case 'toggle-sidebar':
      state.setUi((ui) => ({ sidebarOpen: !ui.sidebarOpen }));
      break;
    case 'focus-composer':
      requestAnimationFrame(() => useStore.getState().composerApi?.focus());
      break;
    case 'open-context':
      state.setUi({ inspectorOpen: true, inspectorTab: 'usage' });
      break;
    case 'toggle-activity':
      state.setUi((ui) => ({ inspectorOpen: !ui.inspectorOpen }));
      break;
    case 'open-settings':
      state.setUi({ settingsOpen: true, settingsSection: 'appearance' });
      break;
    case 'refresh-changes':
      state.loadChanges();
      break;
    case 'copy-session-id':
      if (state.sessionId) {
        writeClipboard(state.sessionId).then(ok => state.showNotice(ok ? '会话 ID 已复制' : '自动复制不可用。请在对话操作中选择「复制会话 ID」，然后手动复制。'));
      }
      break;
    case 'reset-view':
      state.setUi({ filters: 'all', inspectorTab: 'activity', changeView: null });
      break;
    case 'export-markdown':
      exportTranscript();
      break;
    case 'toggle-notify':
      state.toggleNotify();
      break;
    case 'open-alerts':
      state.setUi({ settingsOpen: true, settingsSection: 'alerts' });
      break;
    case 'toggle-sound': {
      const next = !state.alertPrefs.soundEnabled;
      state.updateAlertPrefs({ soundEnabled: next });
      state.showNotice(next ? '已开启任务提示音' : '已关闭任务提示音');
      break;
    }
    case 'open-shortcuts':
      state.setUi({ shortcutsOpen: true });
      break;
    case 'reconnect':
      if (state.sessionId) {
        state.connectSse(state.sessionId, state.thread.cursor);
        state.showNotice('已重新连接事件流');
      }
      break;
    default:
      break;
  }
}

async function exportTranscript() {
  const state = useStore.getState();
  try {
    const result = state.sessionId
      ? await downloadSessionExport(state.sessionId, state.sessionTitle)
      : await saveSessionMarkdown(state.sessionTitle, () => {
          const rows = state.thread.rows.filter((row) => row.type === 'user' || row.type === 'turn');
          const messages: { role: string; text?: string; summary?: string }[] = [];
          for (const row of rows) {
            if (row.type === 'user') {
              messages.push({ role: 'user', text: row.text });
            } else {
              for (const tool of row.tools || []) {
                messages.push({ role: 'tools', summary: `${toolLabel(tool.name)} ${toolArgsText(tool.name, tool.args) || ''}`.trim() });
              }
              if (row.reply?.text) {
                messages.push({ role: 'assistant', text: row.reply.text });
              }
            }
          }
          return buildTranscript({ title: state.sessionTitle, workspace: state.workspace, exportedAt: new Date().toLocaleString(), messages });
        });
    if (result.mode === 'manual') state.setUi({ exportCopy: result.text });
    else state.showNotice(result.notice);
  } catch (error) {
    state.showNotice(exportFailureMessage(error));
  }
}

/* ---------- 检查点 ---------- */

/**
 * 回到某条消息发送前。
 *
 * <p>后端要求明确选择 code / conversation / both：一起撤、只撤代码、只撤对话三者差别很大
 * （对话回退会丢掉之后累积的模型记忆），不能让界面替用户猜。预览里的 revision 同时用于乐观锁。
 */
function CheckpointDialog() {
  const dialog = useStore((state) => state.ui.checkpointDialog);
  const info = dialog?.info;
  const code: Partial<S.RunSnapshotServiceRestorePreview> & { ready?: boolean } = info?.code || {};
  const canForce = Boolean(info) && Boolean(code.canForce) && !code.unavailable?.length && Boolean(code.files?.length);
  const [forceOverride, setForceOverride] = useState(false);
  const canCode = Boolean(info) && Boolean(code.files?.length) && !code.unavailable?.length
    && ((code.ready !== false && !code.conflicts?.length) || (forceOverride && canForce));
  const canConversation = Boolean(info?.conversationAvailable);
  const [mode, setMode] = useState('');
  const errorRef = useRef<HTMLParagraphElement>(null);
  useEffect(() => { errorRef.current?.scrollIntoView({ block: 'nearest' }); }, [dialog?.error]);

  // 预览到达或勾选强制覆盖后选一个可用范围：两者都能撤就默认「一起撤」
  useEffect(() => {
    if (!info) {
      return;
    }
    if (canCode && canConversation) {
      setMode('both');
    } else if (canCode) {
      setMode('code');
    } else if (canConversation) {
      setMode('conversation');
    } else {
      setMode('');
    }
  }, [info, forceOverride, canCode, canConversation]);

  const options = [
    ['both', '一起撤', '还原文件，移除这条消息及之后的对话，并把原消息回填到输入框', canCode && canConversation],
    ['code', '只撤代码', '只还原后续任务改过的文件，保留当前对话', canCode],
    ['conversation', '只撤对话', '移除这条消息及之后的对话并回填输入框，文件保持现状', canConversation]
  ] as const;
  const busy = Boolean(dialog?.applying);
  const close = () => useStore.getState().setUi({ checkpointDialog: null });
  const canRestore = options.some(([value, , , enabled]) => mode === value && enabled);
  const diffs = code.diffs || [];
  const diffStatusLabel = (status: string) => status === 'delete' ? '删除新建文件' : status === 'recreate' ? '恢复已删文件' : '还原内容';

  return (
    <Modal id="checkpoint-dialog" title="回到这条消息发送前" width={640} onClose={close} dismissible={!busy} footer={<>
      <Button label="取消" isDisabled={busy} onClick={close} />
      <Button id="checkpoint-fork" label="另开对话" isDisabled={!info || !canConversation || busy}
        onClick={() => { if (dialog?.sequence != null && info) void useStore.getState().forkCheckpoint(dialog.sequence, info.revision); }} />
      <Button id="checkpoint-restore" variant="destructive" label={busy ? '正在处理…' : (forceOverride && mode !== 'conversation' ? '强制回退（自动建撤销点）' : '确认回退')} isDisabled={!info || !canRestore || busy}
        onClick={() => { if (dialog?.sequence != null && info && canRestore) void useStore.getState().restoreCheckpoint(dialog.sequence, mode, info.revision, forceOverride && mode !== 'conversation'); }} />
    </>}>
      {dialog?.loading && <p className="pilot-inline-status" role="status">正在检查后续改动…</p>}
      {dialog?.error && <p ref={errorRef} className="pilot-inline-status" role="alert">{dialog.error}</p>}
      {info && (
        <>
          <blockquote className="checkpoint-excerpt">{info.input || '（这条消息没有可回填的文本）'}</blockquote>
          <p className="checkpoint-hint">
            将回退这条消息及之后的 {info.runs ?? 0} 轮任务，涉及 {(code.files || []).length} 个文件。{(code.files || []).length > 0 ? '选择还原文件时，这些改动中新建的文件会被删除，且系统会自动保存一份回退前撤销点。' : '没有文件需要还原。'}
          </p>
          {!!(code.conflicts || []).length && (
            <div className="checkpoint-block">
              <p>检测到后续外部修改，默认已阻止覆盖：</p>
              <ul>{(code.conflicts || []).map((path) => <li key={path}>{path}</li>)}</ul>
              {canForce && (
                <label className="checkpoint-force-toggle">
                  <input
                    id="checkpoint-force-checkbox"
                    type="checkbox"
                    checked={forceOverride}
                    disabled={busy}
                    onChange={(event) => setForceOverride(event.currentTarget.checked)}
                  />
                  <span>仍要强制还原这些文件（系统会在覆盖前自动保存撤销点，支持一键「撤销本次回退」）</span>
                </label>
              )}
            </div>
          )}
          {!!(code.unavailable || []).length && (
            <div className="checkpoint-block">
              <p>快照不可用，无法回退代码：</p>
              <ul>{(code.unavailable || []).map((text) => <li key={text}>{text}</li>)}</ul>
            </div>
          )}
          {diffs.length > 0 ? (
            <details className="checkpoint-block checkpoint-diff-panel" open={diffs.length <= 3}>
              <summary>预览回退差异（{diffs.length} 个文件）</summary>
              <div className="checkpoint-diff-list">
                {diffs.map((item) => (
                  <details key={item.path} className="checkpoint-diff-item" open={diffs.length === 1}>
                    <summary>
                      <code>{item.path}</code>
                      <span className="checkpoint-diff-meta">
                        {diffStatusLabel(item.status)}
                        {item.added || item.removed ? ` (+${item.added} -${item.removed})` : ''}
                      </span>
                    </summary>
                    {item.note && <p className="checkpoint-hint">{item.note}</p>}
                    {item.diff && <pre className="checkpoint-diff-patch">{item.diff}</pre>}
                  </details>
                ))}
              </div>
            </details>
          ) : !!(code.files || []).length && (
            <details className="checkpoint-block">
              <summary>涉及 {(code.files || []).length} 个文件</summary>
              <ul>{(code.files || []).map((path) => <li key={path}>{path}</li>)}</ul>
            </details>
          )}
          {!canConversation && (
            <p className="checkpoint-hint">这条历史消息没有可用的对话检查点，无法回退对话或另开分支。</p>
          )}
          <fieldset className="checkpoint-choices" id="checkpoint-choices">
            <legend>选择回退范围</legend>
            {options.map(([value, label, hint, enabled]) => (
              <label key={value} className={enabled ? '' : 'is-disabled'}>
                <input
                  type="radio"
                  name="checkpoint-mode"
                  value={value}
                  checked={mode === value}
                  disabled={!enabled || busy}
                  onChange={() => setMode(value)}
                />
                <span>
                  <strong>{label}</strong>
                  <small>{hint}</small>
                </span>
              </label>
            ))}
          </fieldset>
          <p className="checkpoint-hint">另开对话：保留原聊天，从此处历史开始新对话；若当前目录为 Git 仓库，将自动创建独立 Worktree 分支并带入当前文件状态。</p>
        </>
      )}
    </Modal>
  );
}
