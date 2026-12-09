import type { ChangeFile } from '../types/core.js';
import React, { useEffect, useRef, useState } from 'react';
import { createPortal } from 'react-dom';
import { useStore } from '../store.js';
import { Icon } from './Icon.jsx';
import { Modal } from './Modal.jsx';
import { ActionButton } from './ui/ActionButton.js';
import { IconActionButton } from './ui/IconActionButton.js';
import { errorInfo } from '../lib/errors.js';

type ActionDialog = { type: 'branch' | 'undo'; files: ChangeFile[]; partial?: boolean };

const MAX_REVIEW_PATHS = 20;

/**
 * 构造架构师结对带教（/pair）或代码匠艺精修（/craft）提示词。
 * 优先采用当前有效勾选的非全选子集，路径过多时按上限折叠并附带剩余数量。
 */
export function buildArchitectReviewPrompt(
  files: readonly ChangeFile[],
  selectedPaths?: readonly string[],
  kind: 'pair' | 'craft' = 'pair'
): string {
  const allPaths: string[] = [];
  const allSet = new Set<string>();
  for (const file of files || []) {
    const path = file?.path?.trim();
    if (!path || allSet.has(path)) continue;
    allSet.add(path);
    allPaths.push(path);
  }

  const validSelected: string[] = [];
  const selectedSeen = new Set<string>();
  for (const raw of selectedPaths || []) {
    const path = raw?.trim();
    if (!path || !allSet.has(path) || selectedSeen.has(path)) continue;
    selectedSeen.add(path);
    validSelected.push(path);
  }

  const isPartial = validSelected.length > 0 && validSelected.length < allPaths.length;
  const targets = isPartial ? validSelected : allPaths;
  const listed = targets.slice(0, MAX_REVIEW_PATHS);
  const remaining = targets.length - listed.length;
  const fileList = listed.length
    ? `${listed.map(path => `- ${path}`).join('\n')}${remaining > 0 ? `\n- …其余 ${remaining} 个文件` : ''}`
    : '';

  if (kind === 'craft') {
    const scope = targets.length
      ? (isPartial
        ? `仅针对以下勾选的 ${targets.length} 个改动文件（当前共 ${allPaths.length} 个改动文件）`
        : `针对当前全部 ${targets.length} 个未提交改动文件`)
      : '针对当前工作区未提交改动';
    return [
      `/craft 请按简洁、高信噪比的代码匠艺原则重构以下改动（${scope}）：`,
      fileList,
      '请先查看当前未提交的 git_diff 与调用方影响面，消除冗余抽象与隐患，保持行为与契约清晰克制，重构完成后运行对应验证确保通过。'
    ].filter(Boolean).join('\n\n');
  }

  const scope = targets.length
    ? (isPartial
      ? `仅审阅以下勾选的 ${targets.length} 个改动文件（当前共 ${allPaths.length} 个改动文件）`
      : `审阅当前全部 ${targets.length} 个未提交改动文件`)
    : '审阅当前工作区未提交改动';
  return [
    `/pair 请以高级架构师视角结对带教审阅我的未提交改动（${scope}）：`,
    fileList,
    '请先查看当前未提交的 git_diff 与调用方影响面，再按 P0 / P1 / P2 逐条指出隐患、可读性改进与背后的工程原则；先讲透问题与改法，不要直接覆盖我的代码。'
  ].filter(Boolean).join('\n\n');
}

/** 审阅时只露出常用操作；Git 操作按需打开，不挤占文件统计。 */
export function ReviewActions({
  files,
  isGit,
  canUndo,
  loading,
  restoring,
  scoped = false,
  selectedPaths,
  onRefresh
}: {
  files: ChangeFile[];
  isGit: boolean;
  canUndo: boolean;
  loading: boolean;
  restoring: boolean;
  scoped?: boolean;
  selectedPaths?: readonly string[];
  onRefresh: () => void;
}) {
  const running = useStore(state => state.running);
  const [open, setOpen] = useState(false);
  const [dialog, setDialog] = useState<ActionDialog | null>(null);
  const [branch, setBranch] = useState('');
  const [error, setError] = useState('');
  const [busy, setBusy] = useState(false);
  const root = useRef<HTMLDivElement>(null);
  const trigger = useRef<HTMLButtonElement>(null);
  const pending = useRef(false);
  const mounted = useRef(true);
  useEffect(() => { mounted.current = true; return () => { mounted.current = false; }; }, []);
  useEffect(() => {
    if (!open) return;
    const items = () => [...(root.current?.querySelectorAll<HTMLElement>('[role="menuitem"]:not(:disabled)') || [])];
    items()[0]?.focus();
    const outside = (event: Event) => { if (event.target instanceof Node && !root.current?.contains(event.target)) setOpen(false); };
    const key = (event: KeyboardEvent) => {
      if (event.isComposing) return;
      if (event.key === 'Escape') {
        event.preventDefault(); event.stopImmediatePropagation(); setOpen(false); trigger.current?.focus();
      } else if (['ArrowDown', 'ArrowUp', 'Home', 'End'].includes(event.key)) {
        event.preventDefault(); event.stopImmediatePropagation();
        const options = items(), index = options.findIndex(option => option === document.activeElement);
        const next = event.key === 'Home' ? 0 : event.key === 'End' ? options.length - 1 : (index + (event.key === 'ArrowDown' ? 1 : -1) + options.length) % options.length;
        options[next]?.focus();
      } else if (event.key === 'Tab') setOpen(false);
    };
    document.addEventListener('pointerdown', outside);
    document.addEventListener('focusin', outside);
    window.addEventListener('keydown', key, true);
    return () => {
      document.removeEventListener('pointerdown', outside);
      document.removeEventListener('focusin', outside);
      window.removeEventListener('keydown', key, true);
    };
  }, [open]);
  const show = (type: ActionDialog['type']) => {
    if (!isGit || running || restoring || pending.current || (type === 'undo' && (!canUndo || loading))) return;
    setOpen(false); setError('');
    // 固定确认时可见的文件，避免撤销刷新后新出现、尚未审阅的文件。
    setDialog({ type, files: files.map(file => ({ ...file })) });
    trigger.current?.focus();
  };
  const close = () => { if (!pending.current) setDialog(null); };
  const submit = async (event: React.FormEvent) => {
    event.preventDefault();
    if (!dialog || !isGit || pending.current || restoring || useStore.getState().running) return;
    if (dialog.type === 'branch' && !branch.trim()) return;
    if (dialog.type === 'undo' && (!canUndo || loading || dialog.partial)) return;
    pending.current = true; setBusy(true); setError('');
    try {
      if (dialog.type === 'branch') {
        const result = await useStore.getState().createBranch(branch.trim());
        if (!mounted.current) return;
        if (!result.ok) { setError(result.error || '创建分支失败'); return; }
        setBranch('');
      } else {
        const result = await useStore.getState().restoreChanges(dialog.files.map(file => file.path), false);
        if (!mounted.current) return;
        if (!result || result.error || result.failed?.length) {
          setError(result?.error || (result?.failed?.length ? `${result.failed.length} 个文件未能撤销：${result.failed[0].path}（${result.failed[0].reason}）。请关闭弹窗，检查剩余改动后重试。` : '撤销失败，请检查连接后重试。'));
          // 部分成功后重新打开确认，不能重复删除已撤销后又被修改的文件。
          if (result?.failed?.length) setDialog(current => current && ({ ...current, partial: true }));
          return;
        }
      }
      setDialog(null);
    } catch (failure) {
      if (mounted.current) setError(errorInfo(failure).message || '操作失败，请重试');
    } finally {
      pending.current = false;
      if (mounted.current) setBusy(false);
    }
  };
  const startReview = (kind: 'pair' | 'craft') => {
    if (scoped || !files.length || loading || restoring || busy) return;
    const prompt = buildArchitectReviewPrompt(files, selectedPaths, kind);
    if (!prompt) return;
    setOpen(false);
    const state = useStore.getState();
    state.setUi({ reviewExpanded: false });
    if (state.running) {
      const composer = state.composerApi;
      if (composer) {
        if (composer.getText().trim()) composer.appendText(`\n\n${prompt}`);
        else composer.setText(prompt);
        composer.focus();
        state.showNotice(kind === 'craft'
          ? '当前任务正在运行，已将 /craft 精修请求填入输入框，任务结束后可直接发送。'
          : '当前任务正在运行，已将 /pair 架构师审阅请求填入输入框，任务结束后可直接发送。');
      } else {
        state.showNotice('当前任务正在运行，请等待任务结束后再发起审阅。');
      }
      return;
    }
    void state.submitInput(prompt);
  };
  const untracked = dialog?.files.filter(file => file.status === '??').length || 0;
  return <div className="changes-actions" ref={root}>
    {!scoped && files.length > 0 && <ActionButton
      id="changes-architect-review"
      size="xs"
      variant="secondary"
      label="架构师审阅"
      title="以高级架构师视角结对带教审阅当前未提交改动（/pair）"
      disabled={running || loading || restoring || busy}
      onClick={() => startReview('pair')}
    />}
    <IconActionButton
      id="changes-refresh"
      variant="ghost"
      size="sm"
      className="icon-btn"
      label="刷新变更"
      title="刷新变更"
      icon={<Icon name="refresh" />}
      disabled={restoring || loading || busy}
      onClick={onRefresh}
    />
    <IconActionButton
      id="changes-more"
      ref={trigger}
      variant="ghost"
      size="sm"
      className="icon-btn"
      label="更多变更操作"
      title="更多变更操作"
      icon={<Icon name="more" />}
      aria-haspopup="menu"
      aria-expanded={open}
      aria-controls={open ? 'changes-menu' : undefined}
      disabled={!isGit || restoring || busy}
      onClick={() => setOpen(value => !value)}
    />
    {open && <div id="changes-menu" className="review-menu" role="menu" aria-label="变更操作">
      {!scoped && files.length > 0 && <ActionButton
        id="changes-craft-review"
        variant="ghost"
        size="sm"
        width="100%"
        role="menuitem"
        icon={<Icon name="skill" />}
        label="按代码匠艺精修 (/craft)"
        disabled={loading || restoring || busy}
        onClick={() => startReview('craft')}
      />}
      <ActionButton
        variant="ghost"
        size="sm"
        width="100%"
        role="menuitem"
        icon={<Icon name="branch" />}
        label="创建并切换分支…"
        disabled={running}
        onClick={() => show('branch')}
      />
      {canUndo && <ActionButton
        id="changes-undo-all"
        variant="ghost"
        size="sm"
        width="100%"
        role="menuitem"
        className="is-danger"
        icon={<Icon name="trash" />}
        label="撤销全部改动…"
        disabled={running || loading}
        onClick={() => show('undo')}
      />}
      {running && <p className="review-menu-hint">任务结束后可操作 Git 改动</p>}
    </div>}
    {dialog && createPortal(<Modal id="review-action-dialog" title={dialog.type === 'branch' ? '创建并切换分支' : '撤销全部改动？'} onClose={close} dismissible={!busy} purpose="form">
      <form onSubmit={submit} aria-busy={busy}>
        {dialog.type === 'branch' ? <>
          <p className="review-dialog-note">从当前分支创建新分支并切换，未提交的改动会保留。</p>
          <label className="task-field">分支名称<input aria-label="新 Git 分支名" placeholder="例如 feature/review" autoComplete="off" spellCheck={false} maxLength={200} value={branch} disabled={busy} onChange={event => { setBranch(event.target.value); setError(''); }} onKeyDown={event => { if (event.key === 'Enter' && (event.nativeEvent.isComposing || event.keyCode === 229)) event.preventDefault(); }} /></label>
        </> : <p className="review-dialog-note">将撤销当前列出的 {dialog.files.length} 个文件的改动：{dialog.files.length - untracked > 0 && ` ${dialog.files.length - untracked} 个已跟踪文件恢复到 HEAD；`}{untracked > 0 && ` ${untracked} 个未跟踪文件会被删除；`}可能包含你或其他任务的修改，此操作无法撤回。</p>}
        {error && <p className="review-dialog-error" role="alert">{error}</p>}
        {running && <p role="status" className="review-dialog-note">当前任务正在运行，请等待结束后再操作。</p>}
        <footer className="modal-foot">
          <ActionButton
            size="sm"
            variant="secondary"
            label={dialog.partial ? '关闭' : '取消'}
            disabled={busy}
            onClick={close}
          />
          <ActionButton
            type="submit"
            id={dialog.type === 'branch' ? 'branch-create' : 'review-undo-confirm'}
            size="sm"
            variant={dialog.type === 'branch' ? 'primary' : 'danger'}
            label={busy ? (dialog.type === 'branch' ? '创建中…' : '撤销中…') : dialog.type === 'branch' ? '创建并切换' : `撤销 ${dialog.files.length} 个文件的改动`}
            disabled={busy || restoring || running || !isGit || (dialog.type === 'branch' ? !branch.trim() : !canUndo || loading || dialog.partial)}
          />
        </footer>
      </form>
    </Modal>, document.body)}
  </div>;
}
