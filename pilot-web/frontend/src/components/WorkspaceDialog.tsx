import { useEffect, useRef, useState } from 'react';
import { Dialog } from '@astryxdesign/core/Dialog';
import { TextInput } from '@astryxdesign/core/TextInput';
import type { ApiResults } from '../types/api.js';
import { api } from '../api.js';
import { errorInfo } from '../lib/errors.js';
import { resolveFolders, samePath } from '../lib/project/sessions.js';
import { useStore } from '../store.js';
import { DialogCloseButton } from './DialogHeader.jsx';
import { Icon } from './Icon.jsx';
import { ActionButton } from './ui/ActionButton.js';
import { CopyButton } from './ui/CopyButton.js';

export default function WorkspaceDialog({ onClose }: { onClose: () => void }) {
  const workspace = useStore((state) => state.workspace);
  const projects = useStore((state) => state.projects);
  const sessions = useStore((state) => state.sessions);
  const sessionId = useStore((state) => state.sessionId);
  const currentProjectId = useStore((state) => state.currentProjectId);
  const projectId = currentProjectId || sessions.find((item) => item.id === sessionId)?.projectId || null;
  const project = projects.find((item) => item.id === projectId) || null;
  const folders = resolveFolders(project, workspace);
  const [worktree, setWorktree] = useState<ApiResults['worktreeInfo'] | null>(null);
  const [worktreeList, setWorktreeList] = useState<ApiResults['worktreeList']>([]);
  const [worktreeBranch, setWorktreeBranch] = useState('');
  const [includeUncommitted, setIncludeUncommitted] = useState(true);
  const [cleanupAfterHandoff, setCleanupAfterHandoff] = useState(true);
  const [deleteBranchAfterHandoff, setDeleteBranchAfterHandoff] = useState(true);
  const [verifyAfterHandoff, setVerifyAfterHandoff] = useState(false);
  const [inspectionError, setInspectionError] = useState('');
  const [pruning, setPruning] = useState(false);
  const titleRef = useRef<HTMLHeadingElement>(null);

  useEffect(() => {
    const frame = requestAnimationFrame(() => titleRef.current?.focus({ preventScroll: true }));
    return () => cancelAnimationFrame(frame);
  }, []);

  const refreshWorktrees = async (target: string, alive: () => boolean) => {
    try {
      const [info, listed] = await Promise.all([
        api.worktreeInfo(target),
        api.worktreeList(target).catch(() => [])
      ]);
      if (!alive()) return;
      setWorktree(info?.worktree ? info : null);
      setWorktreeList(Array.isArray(listed) ? listed : []);
      setInspectionError('');
    } catch (error) {
      if (!alive()) return;
      setWorktree(null);
      setWorktreeList([]);
      setInspectionError(errorInfo(error).message || '无法读取工作区状态');
    }
  };

  // 当前目录是不是某个 worktree：是的话给出分支、三方合并与清理入口，同时列出同仓库活跃/孤儿检出
  useEffect(() => {
    let alive = true;
    setWorktree(null);
    setWorktreeList([]);
    setInspectionError('');
    if (!workspace) return undefined;
    void refreshWorktrees(workspace, () => alive);
    return () => { alive = false; };
  }, [workspace]);

  const orphanCount = worktreeList.filter((item) => item.orphan).length;

  return (
    <Dialog isOpen onOpenChange={open => { if (!open) onClose(); }} purpose="form" width={560}
      maxHeight="calc(100dvh - 32px)" className="workbench-workspace-dialog"
      aria-labelledby="workbench-workspace-title" onKeyDown={event => event.stopPropagation()}>
      <header className="workbench-workspace-heading">
        <div>
          <h2 ref={titleRef} id="workbench-workspace-title" tabIndex={-1}>工作区</h2>
          <p>为当前对话切换文件夹，或创建并行副本。</p>
        </div>
        <DialogCloseButton label="关闭工作区" onClose={onClose} />
      </header>
      {folders.length > 0 && <div className="workbench-workspace-folders">
        {folders.map(folder => {
          const current = samePath(folder, workspace);
          return (
            <div key={folder} className={`workbench-workspace-folder-row${current ? ' is-current' : ''}`}>
              <ActionButton
                label={folder}
                title={folder}
                variant={current ? 'secondary' : 'ghost'}
                size="sm"
                className="workbench-workspace-folder"
                aria-current={current ? 'true' : undefined}
                onClick={() => {
                  onClose();
                  if (!current) void useStore.getState().switchWorkspace(folder);
                }}
              />
              <CopyButton
                value={folder}
                iconOnly
                size="xs"
                variant="ghost"
                label="复制路径"
                copiedLabel="已复制路径"
                className="workbench-workspace-folder-copy"
              />
            </div>
          );
        })}
      </div>}
      <div className="workbench-worktree-actions">
        <ActionButton label={folders.length ? '选择其他文件夹' : '选择文件夹'} variant="secondary" size="sm" icon={<Icon name="folder" />}
          onClick={() => { onClose(); useStore.getState().setUi({ picker: { title: '切换工作区' } }); }} />
        <ActionButton label="在终端打开" variant="ghost" size="sm" disabled={!workspace}
          onClick={() => {
            if (!workspace) return;
            onClose();
            void api.openFileNative(sessionId, workspace, '.', 'terminal')
              .then((res) => useStore.getState().showNotice(res?.ok ? res.message : [res?.message, res?.alternative].filter(Boolean).join(' ') || '打开外部终端失败'))
              .catch((error) => useStore.getState().showNotice(errorInfo(error).message || '打开外部终端失败'));
          }} />
        <ActionButton label="在 IDE 中打开" variant="ghost" size="sm" disabled={!workspace}
          onClick={() => {
            if (!workspace) return;
            onClose();
            void api.openFileNative(sessionId, workspace, '.', 'ide')
              .then((res) => useStore.getState().showNotice(res?.ok ? res.message : [res?.message, res?.alternative].filter(Boolean).join(' ') || '打开 IDE 失败'))
              .catch((error) => useStore.getState().showNotice(errorInfo(error).message || '打开 IDE 失败'));
          }} />
      </div>
      <section className="workbench-workspace-section" aria-labelledby="workbench-worktree-title">
        <div>
          <h3 id="workbench-worktree-title">并行副本（Git Worktree）</h3>
          <p>在不影响当前工作区的前提下开一条独立分支并行开发</p>
        </div>
        {inspectionError && <p role="alert">读取工作区状态失败：{inspectionError}</p>}
        <form className="workbench-worktree-form" onSubmit={event => {
          event.preventDefault();
          if (!workspace) return;
          onClose();
          void useStore.getState().openWorktree(worktreeBranch.trim(), includeUncommitted);
        }}>
          <TextInput label="基线分支" placeholder="留空基于当前分支新建分支" value={worktreeBranch}
            isDisabled={!workspace} onChange={setWorktreeBranch} onKeyDown={event => {
              if (event.key === 'Enter' && (event.nativeEvent.isComposing || event.keyCode === 229)) {
                event.preventDefault();
              }
            }} />
          <ActionButton type="submit" label="创建并行副本" variant="primary" size="md" disabled={!workspace} />
        </form>
        <details className="workbench-worktree-advanced">
          <summary>高级选项</summary>
          <div className="workbench-worktree-options">
            <label className="workbench-worktree-option">
              <input type="checkbox" checked={includeUncommitted} onChange={(e) => setIncludeUncommitted(e.target.checked)} />
              <span>带入当前未提交改动作为起点（仅基线为当前分支时生效）</span>
            </label>
          </div>
        </details>
        {worktree && (
          <>
            <p title={worktree.path}>
              当前副本：{worktree.worktreeBranch || worktree.branch}（基线 {worktree.branch} · {(worktree.commit || '').slice(0, 7)}）
            </p>
            <div className="workbench-worktree-actions">
              <ActionButton label="合并回主工作区" variant="primary" size="sm" disabled={!sessionId}
                onClick={() => {
                  onClose();
                  void useStore.getState().handoffWorktree({
                    threeWay: true,
                    cleanup: cleanupAfterHandoff,
                    deleteBranch: cleanupAfterHandoff && deleteBranchAfterHandoff,
                    verifyAfterHandoff
                  });
                }} />
              <ActionButton label="删除副本" variant="danger" size="sm"
                onClick={() => {
                  onClose();
                  const branchLabel = worktree.worktreeBranch || worktree.branch;
                  useStore.getState().askConfirm({
                    title: '删除并行副本',
                    message: `会删除 ${worktree.path} 这个副本目录并清理临时分支 ${branchLabel}。未合并的改动会丢失，确定吗？`,
                    confirmText: '删除',
                    danger: true,
                    onConfirm: async () => {
                      try {
                        await api.worktreeRemove(worktree.path, true);
                        useStore.getState().showNotice('已删除并行副本及临时分支');
                        if (worktree.base) await useStore.getState().switchWorkspace(worktree.base);
                      } catch (error) {
                        useStore.getState().showNotice('删除并行副本失败：' + errorInfo(error).message);
                      }
                    }
                  });
                }}
              />
            </div>
            <details className="workbench-worktree-advanced">
              <summary>高级选项</summary>
              <div className="workbench-worktree-options">
                <label className="workbench-worktree-option">
                  <input type="checkbox" checked={cleanupAfterHandoff} onChange={(e) => setCleanupAfterHandoff(e.target.checked)} />
                  <span>无冲突合并后自动清理副本目录</span>
                </label>
                {cleanupAfterHandoff && (
                  <label className="workbench-worktree-option">
                    <input type="checkbox" checked={deleteBranchAfterHandoff} onChange={(e) => setDeleteBranchAfterHandoff(e.target.checked)} />
                    <span>同时删除临时分支（有冲突时会自动保留作备份）</span>
                  </label>
                )}
                <label className="workbench-worktree-option">
                  <input type="checkbox" checked={verifyAfterHandoff} onChange={(e) => setVerifyAfterHandoff(e.target.checked)} />
                  <span>无冲突合并后自动在主工作区运行联调测试</span>
                </label>
              </div>
            </details>
          </>
        )}
        {worktreeList.length > 0 && (
          <div className="workbench-worktree-list">
            <div className="workbench-worktree-list-head">
              <span>已登记的并行副本（{worktreeList.length}）</span>
              {orphanCount > 0 && (
                <ActionButton size="xs" variant="ghost" label={`清理 ${orphanCount} 个闲置副本`}
                  loading={pruning} loadingLabel="清理中"
                  onClick={async () => {
                    setPruning(true);
                    try {
                      const res = await api.worktreePrune(true);
                      useStore.getState().showNotice(`已清理 ${res?.removed?.length || 0} 个闲置副本`);
                      if (workspace) await refreshWorktrees(workspace, () => true);
                    } catch (error) {
                      useStore.getState().showNotice('清理闲置副本失败：' + errorInfo(error).message);
                    } finally {
                      setPruning(false);
                    }
                  }} />
              )}
            </div>
            <ul>
              {worktreeList.map((item) => (
                <li key={item.id}>
                  <span title={item.path}>
                    <strong>{item.worktreeBranch || item.id}</strong>
                    {' · '}
                    {item.orphan ? '闲置（无关联会话）' : (item.sessionTitle || item.sessionId)}
                    {item.changedFiles.length > 0 ? ` · ${item.changedFiles.length} 个改动` : ''}
                  </span>
                </li>
              ))}
            </ul>
          </div>
        )}
      </section>
    </Dialog>
  );
}
