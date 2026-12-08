import { useEffect, useRef, useState } from 'react';
import { Button } from '@astryxdesign/core/Button';
import { Dialog } from '@astryxdesign/core/Dialog';
import { TextInput } from '@astryxdesign/core/TextInput';
import type { ApiResults } from '../types/api.js';
import { api } from '../api.js';
import { errorInfo } from '../lib/errors.js';
import { resolveFolders, samePath } from '../lib/project/sessions.js';
import { useStore } from '../store.js';
import { DialogCloseButton } from './DialogHeader.jsx';
import { Icon } from './Icon.jsx';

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
          <p>为当前对话选择文件夹，或创建独立检出。</p>
        </div>
        <DialogCloseButton label="关闭工作区" onClose={onClose} />
      </header>
      {folders.length > 0 && <div className="workbench-workspace-folders">
        {folders.map(folder => {
          const current = samePath(folder, workspace);
          return <Button key={folder} label={folder} tooltip={folder}
            variant={current ? 'secondary' : 'ghost'} className="workbench-workspace-folder"
            aria-current={current ? 'true' : undefined}
            onClick={() => {
              onClose();
              if (!current) void useStore.getState().switchWorkspace(folder);
            }} />;
        })}
      </div>}
      <Button label={folders.length ? '选择其他文件夹' : '选择文件夹'} icon={<Icon name="folder" />}
        onClick={() => { onClose(); useStore.getState().setUi({ picker: { title: '切换工作区' } }); }} />
      <section className="workbench-workspace-section" aria-labelledby="workbench-worktree-title">
        <h3 id="workbench-worktree-title">独立检出（并行 Worktree）</h3>
        {inspectionError && <p role="alert">读取检出状态失败：{inspectionError}</p>}
        <form className="workbench-worktree-form" onSubmit={event => {
          event.preventDefault();
          if (!workspace) return;
          onClose();
          void useStore.getState().openWorktree(worktreeBranch.trim(), includeUncommitted);
        }}>
          <TextInput label="基线分支" placeholder="留空基于当前分支新建 pilot/wt_* 分支" value={worktreeBranch}
            isDisabled={!workspace} onChange={setWorktreeBranch} onKeyDown={event => {
              if (event.key === 'Enter' && (event.nativeEvent.isComposing || event.keyCode === 229)) {
                event.preventDefault();
              }
            }} />
          <Button type="submit" label="创建 worktree" variant="primary" isDisabled={!workspace} />
        </form>
        <label className="workbench-worktree-option">
          <input type="checkbox" checked={includeUncommitted} onChange={(e) => setIncludeUncommitted(e.target.checked)} />
          <span>带入当前未提交改动作为起点（仅基线为当前分支时生效）</span>
        </label>
        {worktree && (
          <>
            <p title={worktree.path}>
              当前检出：{worktree.worktreeBranch || worktree.branch}（基线 {worktree.branch} · {(worktree.commit || '').slice(0, 7)}）
            </p>
            <div className="workbench-worktree-options">
              <label className="workbench-worktree-option">
                <input type="checkbox" checked={cleanupAfterHandoff} onChange={(e) => setCleanupAfterHandoff(e.target.checked)} />
                <span>无冲突交回后自动清理 worktree 目录</span>
              </label>
              {cleanupAfterHandoff && (
                <label className="workbench-worktree-option">
                  <input type="checkbox" checked={deleteBranchAfterHandoff} onChange={(e) => setDeleteBranchAfterHandoff(e.target.checked)} />
                  <span>同时删除临时分支（推荐默认勾选，保持本地分支干净；有冲突时会自动保留作备份）</span>
                </label>
              )}
              <label className="workbench-worktree-option">
                <input type="checkbox" checked={verifyAfterHandoff} onChange={(e) => setVerifyAfterHandoff(e.target.checked)} />
                <span>无冲突交回后自动在主工作区运行联调测试</span>
              </label>
            </div>
            <div className="workbench-worktree-actions">
              <Button label="三方合并交回本地" variant="primary" isDisabled={!sessionId}
                onClick={() => {
                  onClose();
                  void useStore.getState().handoffWorktree({
                    threeWay: true,
                    cleanup: cleanupAfterHandoff,
                    deleteBranch: cleanupAfterHandoff && deleteBranchAfterHandoff,
                    verifyAfterHandoff
                  });
                }} />
              <Button label="删除这个 worktree" variant="destructive"
                onClick={() => {
                  onClose();
                  const branchLabel = worktree.worktreeBranch || worktree.branch;
                  useStore.getState().askConfirm({
                    title: '删除 worktree',
                    message: `会删除 ${worktree.path} 这个检出目录并清理临时分支 ${branchLabel}。未交回的改动会丢失，确定吗？`,
                    confirmText: '删除',
                    danger: true,
                    onConfirm: async () => {
                      try {
                        await api.worktreeRemove(worktree.path, true);
                        useStore.getState().showNotice('已删除 worktree 及临时分支');
                        if (worktree.base) await useStore.getState().switchWorkspace(worktree.base);
                      } catch (error) {
                        useStore.getState().showNotice('删除 worktree 失败：' + errorInfo(error).message);
                      }
                    }
                  });
                }}
              />
            </div>
          </>
        )}
        {worktreeList.length > 0 && (
          <div className="workbench-worktree-list">
            <div className="workbench-worktree-list-head">
              <span>已登记 worktree（{worktreeList.length}）</span>
              {orphanCount > 0 && (
                <Button size="sm" variant="ghost" label={pruning ? '清理中…' : `清理 ${orphanCount} 个孤儿`}
                  isDisabled={pruning}
                  onClick={async () => {
                    setPruning(true);
                    try {
                      const res = await api.worktreePrune(true);
                      useStore.getState().showNotice(`已清理 ${res?.removed?.length || 0} 个孤儿 worktree`);
                      if (workspace) await refreshWorktrees(workspace, () => true);
                    } catch (error) {
                      useStore.getState().showNotice('清理孤儿失败：' + errorInfo(error).message);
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
                    {item.orphan ? '孤儿（无关联会话）' : (item.sessionTitle || item.sessionId)}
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
