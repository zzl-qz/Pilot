import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { api } from '../../api.js';
import { countChangeFiles, sortChangeFiles, splitPath, statusKind, sumChangeLines } from '../../lib/changes.js';
import { normalizePath } from '../../lib/diff.js';
import { errorInfo } from '../../lib/errors.js';
import { ideApi } from '../../lib/ide/ide-api.js';
import { useIdeStore } from '../../lib/ide/ide-store.js';
import { isImeComposing } from '../../lib/ime-guard.js';
import { useStore } from '../../store.js';
import type { ChangeFile } from '../../types/core.js';
import { Icon } from '../Icon.js';
import { statusLetter } from '../inspector/diff-format.js';
import { ActionButton, EmptyState, IconActionButton, StatusPill } from '../ui/index.js';
import { useDismissMenu } from './IdeEditorTopSpecOverlays.js';
import { IdeTreeBranch, IdeTreeContextMenu, type TreeContextTarget } from './IdeFileTree.js';
import { IdeFileIcon, IdeIcon, IdeSymbolBadge } from './IdeIcons.js';
import { flattenOutlineSymbols } from './IdeSearchEverywhere.js';
import {
  buildDirectoryGlob, computeRenameSelectionRange, copyTextWithNotice, triggerNativeFileOpen
} from './ide-tree-helpers.js';

interface IdeLeftSidebarProps {
  sessionId: string | null;
  workspace: string;
}

type FsPromptState =
  | { kind: 'create-file'; baseDir: string; value: string }
  | { kind: 'create-dir'; baseDir: string; value: string }
  | { kind: 'rename'; fromPath: string; directory: boolean; value: string };

/** 极简 2 行头部左侧探索栏：文件树 / Git 变更（hover 浮现快捷模式）/ 符号大纲。 */
export function IdeLeftSidebar({ sessionId, workspace }: IdeLeftSidebarProps) {
  const leftTab = useIdeStore((s) => s.leftSidebarTab);
  const activeTabPath = useIdeStore((s) => s.activeTabPath);
  const tabs = useIdeStore((s) => s.tabs);
  const outlineByFile = useIdeStore((s) => s.outlineByFile);
  const treeLocateRequest = useIdeStore((s) => s.treeLocateRequest);
  const autoLocateInTree = useIdeStore((s) => s.autoLocateInTree);

  const changeReport = useStore((s) => s.changeReport);
  const changesState = useStore((s) => s.changesState);
  const filesRevision = useStore((s) => s.ui.filesRevision || 0);

  const [localRevision, setLocalRevision] = useState(0);
  const [collapseNonce, setCollapseNonce] = useState(0);
  const [fileFilter, setFileFilter] = useState('');
  const [flatFiles, setFlatFiles] = useState<string[] | null>(null);
  const [flatLoading, setFlatLoading] = useState(false);
  const [outlineFilter, setOutlineFilter] = useState('');
  const [outlineLoading, setOutlineLoading] = useState(false);
  const [outlineError, setOutlineError] = useState('');
  const [ctxMenu, setCtxMenu] = useState<TreeContextTarget | null>(null);
  const [moreMenuOpen, setMoreMenuOpen] = useState(false);
  const [fsPrompt, setFsPrompt] = useState<FsPromptState | null>(null);
  const [fsBusy, setFsBusy] = useState(false);
  const [fsError, setFsError] = useState('');

  const outlineSeqRef = useRef(0);
  const fsInputRef = useRef<HTMLInputElement | null>(null);
  const moreRef = useRef<HTMLDivElement | null>(null);
  const revision = localRevision + filesRevision;
  const closeMoreMenu = useCallback(() => setMoreMenuOpen(false), []);
  useDismissMenu(moreMenuOpen, moreRef, closeMoreMenu);

  useEffect(() => {
    if (!fsPrompt) return;
    const raf = typeof requestAnimationFrame === 'function'
      ? requestAnimationFrame(() => {
        const input = fsInputRef.current;
        if (!input) return;
        input.focus();
        if (fsPrompt.kind === 'rename') {
          const { start, end } = computeRenameSelectionRange(fsPrompt.fromPath, fsPrompt.directory);
          input.setSelectionRange(start, end);
        } else {
          input.setSelectionRange(input.value.length, input.value.length);
        }
      })
      : 0;
    return () => { if (raf && typeof cancelAnimationFrame === 'function') cancelAnimationFrame(raf); };
  }, [fsPrompt?.kind, fsPrompt && 'fromPath' in fsPrompt ? fsPrompt.fromPath : fsPrompt?.baseDir]);

  useEffect(() => {
    if (treeLocateRequest?.path && fileFilter) setFileFilter('');
  }, [treeLocateRequest?.nonce]);

  useEffect(() => {
    if (!autoLocateInTree || !activeTabPath || leftTab !== 'files') return;
    useIdeStore.getState().requestLocateInTree(activeTabPath);
  }, [autoLocateInTree, activeTabPath, leftTab]);

  const handleConsumeLocate = useCallback((nonce: number) => {
    if (useIdeStore.getState().treeLocateRequest?.nonce === nonce) {
      useIdeStore.getState().clearTreeLocateRequest();
    }
  }, []);

  const { changeFiles, gitStatuses, dirtyDirs, changeCounts, changeTotals } = useMemo(() => {
    const raw: ChangeFile[] = Array.isArray(changeReport?.files) ? changeReport.files : [];
    const sorted = sortChangeFiles(raw);
    const statusMap = new Map<string, string>();
    const dirs = new Set<string>();
    for (const file of sorted) {
      const clean = normalizePath(file.path || '');
      if (!clean) continue;
      statusMap.set(clean, file.status || 'M');
      const parts = clean.split('/');
      for (let i = 1; i < parts.length; i += 1) dirs.add(parts.slice(0, i).join('/'));
    }
    const tracked = sorted.filter((f) => f.status !== '??');
    return {
      changeFiles: sorted,
      gitStatuses: statusMap,
      dirtyDirs: dirs,
      changeCounts: countChangeFiles(sorted),
      changeTotals: sumChangeLines(tracked)
    };
  }, [changeReport]);

  useEffect(() => { setFlatFiles(null); }, [sessionId, workspace, revision]);

  useEffect(() => {
    if (leftTab !== 'files' || !fileFilter.trim() || flatFiles !== null || (!sessionId && !workspace)) return;
    let alive = true;
    setFlatLoading(true);
    const req = sessionId ? api.filesFlat(sessionId) : api.workspaceFiles(workspace);
    req
      .then((res) => { if (alive) setFlatFiles(Array.isArray(res?.files) ? res.files.map(normalizePath) : []); })
      .catch((err) => { console.debug('[ide-files-flat]', err); if (alive) setFlatFiles([]); })
      .finally(() => { if (alive) setFlatLoading(false); });
    return () => { alive = false; };
  }, [leftTab, fileFilter, flatFiles, sessionId, workspace]);

  const refreshOutline = useCallback(async (targetPath: string) => {
    if (!sessionId || !targetPath) return;
    const seq = ++outlineSeqRef.current;
    setOutlineLoading(true);
    setOutlineError('');
    try {
      await useIdeStore.getState().loadOutline(sessionId, targetPath);
      if (outlineSeqRef.current === seq) setOutlineLoading(false);
    } catch (err) {
      if (outlineSeqRef.current !== seq) return;
      setOutlineLoading(false);
      setOutlineError(errorInfo(err).message || '加载文件大纲失败');
    }
  }, [sessionId]);

  useEffect(() => {
    if (leftTab !== 'outline' || !sessionId || !activeTabPath) return;
    void refreshOutline(activeTabPath);
  }, [leftTab, sessionId, activeTabPath, refreshOutline]);

  const filteredFlatFiles = useMemo(() => {
    const needle = fileFilter.trim().toLowerCase();
    if (!needle || !flatFiles) return [];
    const tokens = needle.split(/\s+/).filter(Boolean);
    return flatFiles.filter((p) => tokens.every((tok) => p.toLowerCase().includes(tok))).slice(0, 120);
  }, [fileFilter, flatFiles]);

  const flatOutline = useMemo(() => {
    const raw = activeTabPath ? (outlineByFile[activeTabPath] ?? []) : [];
    const items = flattenOutlineSymbols(raw);
    const needle = outlineFilter.trim().toLowerCase();
    if (!needle) return items;
    return items.filter(({ symbol }) =>
      symbol.name.toLowerCase().includes(needle) || symbol.kind.toLowerCase().includes(needle)
    );
  }, [activeTabPath, outlineByFile, outlineFilter]);

  const openFileInEditor = useCallback((path: string, diffMode?: 'code' | 'split' | 'inline') => {
    void useIdeStore.getState().openFile(sessionId, workspace, path, diffMode ? { diffMode } : undefined);
  }, [sessionId, workspace]);

  const refreshWorkspaceTree = useCallback(() => {
    setLocalRevision((v) => v + 1);
    if (sessionId) void useStore.getState().loadChanges();
  }, [sessionId]);

  const startCreatePrompt = (kind: 'create-file' | 'create-dir', baseDir = '') => {
    setFsError('');
    setCtxMenu(null);
    setMoreMenuOpen(false);
    const prefix = baseDir ? `${normalizePath(baseDir)}/` : '';
    setFsPrompt({ kind, baseDir, value: prefix });
  };

  const startRenamePrompt = (targetPath: string, directory = false) => {
    setFsError('');
    setCtxMenu(null);
    setFsPrompt({ kind: 'rename', fromPath: targetPath, directory, value: targetPath });
  };

  const submitFsPrompt = async () => {
    if (!fsPrompt || !sessionId || fsBusy) return;
    const rawPath = normalizePath(fsPrompt.value.trim());
    if (!rawPath) { setFsError('路径不能为空'); return; }
    setFsBusy(true);
    setFsError('');
    try {
      if (fsPrompt.kind === 'rename') {
        const res = await ideApi.renamePath(sessionId, fsPrompt.fromPath, rawPath);
        useIdeStore.getState().renameOpenTab(fsPrompt.fromPath, res.path);
        useIdeStore.getState().setNotice({ tone: 'ok', text: `已重命名为 ${res.path}` });
      } else {
        const isDir = fsPrompt.kind === 'create-dir';
        const res = await ideApi.createPath(sessionId, rawPath, isDir);
        useIdeStore.getState().setNotice({ tone: 'ok', text: isDir ? `已新建目录 ${res.path}` : `已新建文件 ${res.path}` });
        if (!isDir) void openFileInEditor(res.path);
      }
      setFsPrompt(null);
      refreshWorkspaceTree();
    } catch (err) {
      setFsError(errorInfo(err).message || '文件操作失败');
    } finally {
      setFsBusy(false);
    }
  };

  const confirmDeleteTarget = (target: { path: string; name: string; directory: boolean }) => {
    setCtxMenu(null);
    if (!sessionId) return;
    useStore.getState().setUi({
      confirm: {
        title: target.directory ? '删除目录' : '删除文件',
        message: `确认永久删除 ${target.path}${target.directory ? ' 及其全部子文件' : ''}？此操作不可撤销。`,
        confirmText: '确认删除',
        danger: true,
        onConfirm: async () => {
          try {
            await ideApi.deletePath(sessionId, target.path);
            useIdeStore.getState().closeDeletedPaths(target.path);
            useIdeStore.getState().setNotice({ tone: 'info', text: `已删除 ${target.path}` });
            refreshWorkspaceTree();
          } catch (err) {
            useIdeStore.getState().setNotice({ tone: 'danger', text: `删除失败：${errorInfo(err).message}` });
          }
        }
      }
    });
  };

  const activeTitle = tabs.find((t) => t.path === activeTabPath)?.title ?? '';
  const activeDir = activeTabPath && activeTabPath.includes('/')
    ? activeTabPath.slice(0, activeTabPath.lastIndexOf('/'))
    : '';

  const renderFilesBody = () => {
    if (!workspace && !sessionId) {
      return <EmptyState title="未绑定工作区" description="请先在顶部选择工作区目录。" />;
    }
    if (fileFilter.trim()) {
      return (
        <div className="ide-flat-list">
          {flatLoading && <div className="ide-tree-note">正在索引工作区文件…</div>}
          {!flatLoading && filteredFlatFiles.length === 0 && (
            <div className="ide-tree-note">没有匹配“{fileFilter.trim()}”的文件</div>
          )}
          {filteredFlatFiles.map((filePath) => {
            const { name, dir } = splitPath(filePath);
            const status = gitStatuses.get(filePath) || '';
            const isActive = activeTabPath === filePath;
            return (
              <ActionButton
                key={filePath}
                role="treeitem"
                size="xs"
                variant="ghost"
                aria-selected={isActive}
                title={filePath}
                className={`ide-tree-row ide-flat-row${isActive ? ' is-active' : ''}`}
                onClick={() => openFileInEditor(filePath)}
              >
                <IdeFileIcon name={name} />
                <span className="ide-flat-text">
                  <span className="ide-tree-name">{name}</span>
                  {dir && <span className="ide-flat-dir">{dir}</span>}
                </span>
                {status && (
                  <span className={`ide-git-badge is-${statusKind(status)}`}>{statusLetter(status)}</span>
                )}
              </ActionButton>
            );
          })}
        </div>
      );
    }
    return (
      <IdeTreeBranch
        sessionId={sessionId}
        workspace={workspace}
        dirPath=""
        depth={0}
        revision={revision}
        collapseNonce={collapseNonce}
        locateTarget={treeLocateRequest}
        activeTabPath={activeTabPath}
        gitStatuses={gitStatuses}
        dirtyDirs={dirtyDirs}
        onOpenFile={(p) => openFileInEditor(p)}
        onContextMenu={(target) => setCtxMenu(target)}
        onConsumeLocate={handleConsumeLocate}
        onRenameNode={sessionId ? startRenamePrompt : undefined}
        onDeleteNode={sessionId ? confirmDeleteTarget : undefined}
      />
    );
  };

  const renderOutlineBody = () => {
    if (!activeTabPath) {
      return <EmptyState title="尚未打开文件" description="打开代码文件后即可查看类、方法与函数大纲。" />;
    }
    if (outlineLoading) return <div className="ide-tree-note">正在解析 {activeTitle} 的符号结构…</div>;
    if (outlineError) return <div className="ide-tree-note is-error">{outlineError}</div>;
    if (flatOutline.length === 0) {
      return <EmptyState title="暂无符号" description="当前文件未提取到类、接口、方法或函数符号。" />;
    }
    return (
      <div className="ide-outline-list" role="list" aria-label="符号大纲列表">
        {flatOutline.map(({ symbol, depth }, idx) => (
          <ActionButton
            key={`${symbol.name}:${symbol.line}:${idx}`}
            size="xs"
            variant="ghost"
            className="ide-outline-row"
            style={{ paddingLeft: `${10 + Math.min(depth, 5) * 14}px` }}
            title={symbol.signature ? `${symbol.signature} (L${symbol.line})` : `${symbol.name} (L${symbol.line})`}
            onClick={() => useIdeStore.getState().revealTabLine(activeTabPath, symbol.line, symbol.column ?? 1)}
          >
            <IdeSymbolBadge kind={symbol.kind} />
            <span className="ide-outline-name">{symbol.name}</span>
            <StatusPill tone="neutral" mono size="sm">L{symbol.line}</StatusPill>
          </ActionButton>
        ))}
      </div>
    );
  };

  return (
    <aside className="ide-left-sidebar" aria-label="IDE 探索侧栏">
      <div className="ide-sidebar-head">
        <div className="ide-sidebar-tabs" role="tablist" aria-label="探索栏视图">
          <ActionButton
            role="tab" size="xs" variant="ghost" aria-selected={leftTab === 'files'}
            className={`ide-sidebar-tab${leftTab === 'files' ? ' is-active' : ''}`}
            onClick={() => useIdeStore.getState().setLeftSidebarTab('files')}
          >
            文件
          </ActionButton>
          <ActionButton
            role="tab" size="xs" variant="ghost" aria-selected={leftTab === 'changes'}
            className={`ide-sidebar-tab${leftTab === 'changes' ? ' is-active' : ''}`}
            onClick={() => {
              useIdeStore.getState().setLeftSidebarTab('changes');
              if (sessionId) void useStore.getState().loadChanges();
            }}
          >
            <span>变更</span>
            {changeCounts.total > 0 && <span className="ide-tab-count">{changeCounts.total}</span>}
          </ActionButton>
          <ActionButton
            role="tab" size="xs" variant="ghost" aria-selected={leftTab === 'outline'}
            className={`ide-sidebar-tab${leftTab === 'outline' ? ' is-active' : ''}`}
            onClick={() => useIdeStore.getState().setLeftSidebarTab('outline')}
          >
            大纲
          </ActionButton>
        </div>

        {leftTab === 'files' && (
          <div className="ide-sidebar-head-ops">
            <IconActionButton id="ide-tree-new-file" size="xs" variant="ghost" label="新建文件" title="新建文件" disabled={!sessionId} icon={<IdeIcon name="file-plus" />} onClick={() => startCreatePrompt('create-file', activeDir)} />
            <IconActionButton id="ide-tree-new-dir" size="xs" variant="ghost" label="新建文件夹" title="新建文件夹" disabled={!sessionId} icon={<IdeIcon name="folder-plus" />} onClick={() => startCreatePrompt('create-dir', activeDir)} />
            <IconActionButton id="ide-tree-locate-file" size="xs" variant="ghost" label="定位当前打开文件" title="定位当前打开文件" disabled={!activeTabPath} icon={<IdeIcon name="locate-file" />} onClick={() => useIdeStore.getState().requestLocateInTree()} />
            <div ref={moreRef} className="ide-toolbar-more">
              <ActionButton
                id="ide-tree-more-btn"
                size="xs" variant="ghost" aria-haspopup="menu" aria-expanded={moreMenuOpen}
                title="自动定位 / 折叠目录 / 刷新"
                onClick={() => setMoreMenuOpen((prev) => !prev)}
              >
                ···
              </ActionButton>
              {moreMenuOpen && (
                <div className="ide-toolbar-more-menu" role="menu" aria-label="文件树更多操作">
                  <ActionButton
                    id="ide-tree-auto-locate"
                    role="menuitemcheckbox" aria-checked={autoLocateInTree}
                    size="xs" variant="ghost" className="ide-ctx-item"
                    onClick={() => {
                      const next = !autoLocateInTree;
                      useIdeStore.getState().setAutoLocateInTree(next);
                      if (next && activeTabPath) useIdeStore.getState().requestLocateInTree(activeTabPath);
                      setMoreMenuOpen(false);
                    }}
                  >
                    <span>自动定位当前文件</span>
                    <span className="ide-ctx-check" aria-hidden="true">{autoLocateInTree ? '✓' : ''}</span>
                  </ActionButton>
                  <ActionButton
                    role="menuitem" size="xs" variant="ghost" className="ide-ctx-item"
                    disabled={!activeTabPath}
                    onClick={() => { setMoreMenuOpen(false); useIdeStore.getState().requestLocateInTree(); }}
                  >
                    <span>定位当前打开文件</span>
                  </ActionButton>
                  <ActionButton
                    role="menuitem" size="xs" variant="ghost" className="ide-ctx-item"
                    onClick={() => { setMoreMenuOpen(false); setCollapseNonce((v) => v + 1); }}
                  >
                    <span>折叠全部目录</span>
                  </ActionButton>
                  <ActionButton
                    role="menuitem" size="xs" variant="ghost" className="ide-ctx-item"
                    onClick={() => { setMoreMenuOpen(false); refreshWorkspaceTree(); }}
                  >
                    <span>刷新文件树</span>
                  </ActionButton>
                </div>
              )}
            </div>
          </div>
        )}
      </div>

      {leftTab === 'files' && (
        <div className="ide-sidebar-panel" role="tabpanel" aria-label="工作区文件树">
          {fsPrompt && (
            <div className="ide-fs-prompt">
              <div className="ide-fs-prompt-head">
                <span>
                  {fsPrompt.kind === 'create-file' && '新建文件'}
                  {fsPrompt.kind === 'create-dir' && '新建目录'}
                  {fsPrompt.kind === 'rename' && '重命名'}
                </span>
                <IconActionButton size="xs" variant="ghost" label="取消" icon={<Icon name="close" />} onClick={() => setFsPrompt(null)} />
              </div>
              <div className="ide-fs-prompt-row">
                <input
                  ref={fsInputRef}
                  type="text"
                  className="ide-sidebar-input"
                  value={fsPrompt.value}
                  placeholder="输入相对路径，如 src/App.java"
                  onChange={(e) => { setFsPrompt({ ...fsPrompt, value: e.target.value }); if (fsError) setFsError(''); }}
                  onKeyDown={(e) => {
                    if (isImeComposing(e)) return;
                    if (e.key === 'Escape') { e.preventDefault(); setFsPrompt(null); }
                    if (e.key === 'Enter') { e.preventDefault(); void submitFsPrompt(); }
                  }}
                />
                <ActionButton size="xs" variant="primary" disabled={fsBusy} onClick={() => { void submitFsPrompt(); }}>
                  确定
                </ActionButton>
              </div>
              {fsError && <div className="ide-inline-error">{fsError}</div>}
            </div>
          )}

          <div className="ide-sidebar-search is-slim">
            <Icon name="search" className="ide-sidebar-search-icon" />
            <input
              type="text"
              className="ide-sidebar-input is-borderless"
              value={fileFilter}
              placeholder="筛选文件…"
              aria-label="实时筛选工作区文件"
              onChange={(e) => setFileFilter(e.target.value)}
            />
            {fileFilter && (
              <IconActionButton size="xs" variant="ghost" label="清空筛选" icon={<Icon name="close" />} onClick={() => setFileFilter('')} />
            )}
          </div>

          <div className="ide-sidebar-scroll" role="tree" aria-label="项目目录树">
            {renderFilesBody()}
          </div>
        </div>
      )}

      {leftTab === 'changes' && (
        <div className="ide-sidebar-panel" role="tabpanel" aria-label="Git 变更文件">
          <div className="ide-sidebar-subhead">
            <span className="ide-sidebar-summary">
              {changeCounts.total} 个改动
              {(changeTotals.added > 0 || changeTotals.removed > 0) && (
                <span className="ide-diff-totals">
                  <span className="is-add">+{changeTotals.added}</span>
                  <span className="is-del">-{changeTotals.removed}</span>
                </span>
              )}
            </span>
            <IconActionButton
              size="xs" variant="ghost" label="刷新变更列表" title="刷新 Git 工作区变更"
              disabled={!sessionId || changesState === 'loading'}
              icon={<Icon name="refresh" />}
              onClick={() => { if (sessionId) void useStore.getState().loadChanges(); }}
            />
          </div>

          <div className="ide-sidebar-scroll">
            {changeFiles.length === 0 ? (
              <EmptyState title="工作区很干净" description="当前没有未提交的 Git 变更文件。" />
            ) : (
              <div className="ide-changes-list">
                {changeFiles.map((file) => {
                  const cleanPath = normalizePath(file.path || '');
                  const { name, dir } = splitPath(cleanPath);
                  const letter = statusLetter(file.status || 'M');
                  const kind = statusKind(file.status || 'M');
                  const isActive = activeTabPath === cleanPath;
                  return (
                    <div key={cleanPath} className={`ide-change-row${isActive ? ' is-active' : ''}`}>
                      <ActionButton
                        size="xs" variant="ghost" title={`点击并排 Diff 查看 ${cleanPath}`}
                        className="ide-change-main"
                        onClick={() => openFileInEditor(cleanPath, 'split')}
                      >
                        <IdeFileIcon name={name} />
                        <span className={`ide-git-badge is-${kind}`}>{letter}</span>
                        <span className="ide-flat-text">
                          <span className="ide-tree-name">{name}</span>
                          {dir && <span className="ide-flat-dir">{dir}</span>}
                        </span>
                        <span className="ide-change-stats">
                          {typeof file.added === 'number' && file.added > 0 && <span className="is-add">+{file.added}</span>}
                          {typeof file.removed === 'number' && file.removed > 0 && <span className="is-del">-{file.removed}</span>}
                        </span>
                      </ActionButton>
                      <div className="ide-change-quick-modes">
                        <ActionButton size="xs" variant="ghost" title="以代码视图打开" onClick={() => openFileInEditor(cleanPath, 'code')}>代码</ActionButton>
                        <ActionButton size="xs" variant="ghost" title="以行内 Diff 打开" onClick={() => openFileInEditor(cleanPath, 'inline')}>行内</ActionButton>
                      </div>
                    </div>
                  );
                })}
              </div>
            )}
          </div>
        </div>
      )}

      {leftTab === 'outline' && (
        <div className="ide-sidebar-panel" role="tabpanel" aria-label="当前文件大纲">
          <div className="ide-sidebar-search is-slim">
            <Icon name="search" className="ide-sidebar-search-icon" />
            <input
              type="text"
              className="ide-sidebar-input is-borderless"
              value={outlineFilter}
              placeholder={activeTitle ? `筛选 ${activeTitle} 符号…` : '筛选符号…'}
              aria-label="筛选当前文件符号大纲"
              onChange={(e) => setOutlineFilter(e.target.value)}
            />
            <IconActionButton
              size="xs" variant="ghost" label="刷新符号大纲" title="重新解析当前文件符号"
              disabled={!activeTabPath || outlineLoading}
              icon={<Icon name="refresh" />}
              onClick={() => { if (activeTabPath) void refreshOutline(activeTabPath); }}
            />
          </div>
          <div className="ide-sidebar-scroll">{renderOutlineBody()}</div>
        </div>
      )}

      <IdeTreeContextMenu
        target={ctxMenu}
        canMutate={Boolean(sessionId)}
        onClose={() => setCtxMenu(null)}
        onOpen={(p) => openFileInEditor(p)}
        onCreateFile={(dir) => startCreatePrompt('create-file', dir)}
        onCreateDir={(dir) => startCreatePrompt('create-dir', dir)}
        onFindInDir={(dir) => useIdeStore.getState().openFindInFiles({ glob: buildDirectoryGlob(dir) })}
        onRename={startRenamePrompt}
        onCopyPath={(p) => { void copyTextWithNotice(p, '路径'); }}
        onOpenNative={(p, mode) => { triggerNativeFileOpen(sessionId, useStore.getState().workspace || 'default', p, mode); }}
        onDelete={confirmDeleteTarget}
      />
    </aside>
  );
}
