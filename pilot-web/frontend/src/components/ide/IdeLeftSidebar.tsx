import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { api } from '../../api.js';
import { countChangeFiles, sortChangeFiles, splitPath, statusKind, sumChangeLines } from '../../lib/changes.js';
import { normalizePath } from '../../lib/diff.js';
import { errorInfo } from '../../lib/errors.js';
import { useIdeStore } from '../../lib/ide/ide-store.js';
import { useStore } from '../../store.js';
import type { ChangeFile } from '../../types/core.js';
import { FileIcon, Icon } from '../Icon.js';
import { statusLetter } from '../inspector/diff-format.js';
import { ActionButton, EmptyState, IconActionButton, StatusPill } from '../ui/index.js';
import { IdeTreeBranch } from './IdeFileTree.js';
import { flattenOutlineSymbols } from './IdeSearchEverywhere.js';

interface IdeLeftSidebarProps {
  sessionId: string | null;
  workspace: string;
}

function outlineKindBadge(kind: string): string {
  const lower = String(kind || '').toLowerCase();
  if (lower.includes('interface')) return 'I';
  if (lower.includes('class') || lower.includes('record') || lower.includes('struct')) return 'C';
  if (lower.includes('enum')) return 'E';
  if (lower.includes('method') || lower.includes('constructor')) return 'M';
  if (lower.includes('func')) return 'F';
  if (lower.includes('field') || lower.includes('prop') || lower.includes('const')) return 'V';
  return 'S';
}

/** IDE 左侧项目探索栏：文件树 / Git 变更 / 当前文件符号大纲。 */
export function IdeLeftSidebar({ sessionId, workspace }: IdeLeftSidebarProps) {
  const leftTab = useIdeStore((s) => s.leftSidebarTab);
  const activeTabPath = useIdeStore((s) => s.activeTabPath);
  const tabs = useIdeStore((s) => s.tabs);
  const outlineByFile = useIdeStore((s) => s.outlineByFile);

  const changeReport = useStore((s) => s.changeReport);
  const changesState = useStore((s) => s.changesState);
  const filesRevision = useStore((s) => s.ui.filesRevision || 0);

  const [localRevision, setLocalRevision] = useState(0);
  const [fileFilter, setFileFilter] = useState('');
  const [flatFiles, setFlatFiles] = useState<string[] | null>(null);
  const [flatLoading, setFlatLoading] = useState(false);
  const [outlineFilter, setOutlineFilter] = useState('');
  const [outlineLoading, setOutlineLoading] = useState(false);
  const [outlineError, setOutlineError] = useState('');
  const outlineSeqRef = useRef(0);

  const revision = localRevision + filesRevision;

  // 工作区变更映射（同时收集父目录脏状态集合）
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
      for (let i = 1; i < parts.length; i += 1) {
        dirs.add(parts.slice(0, i).join('/'));
      }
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

  useEffect(() => {
    setFlatFiles(null);
  }, [sessionId, workspace, revision]);

  // 过滤输入非空时按需加载扁平文件列表
  useEffect(() => {
    if (leftTab !== 'files' || !fileFilter.trim() || flatFiles !== null || (!sessionId && !workspace)) return;
    let alive = true;
    setFlatLoading(true);
    const req = sessionId ? api.filesFlat(sessionId) : api.workspaceFiles(workspace);
    req
      .then((res) => {
        if (alive) setFlatFiles(Array.isArray(res?.files) ? res.files.map(normalizePath) : []);
      })
      .catch((err) => {
        console.debug('[ide-files-flat]', err);
        if (alive) setFlatFiles([]);
      })
      .finally(() => {
        if (alive) setFlatLoading(false);
      });
    return () => { alive = false; };
  }, [leftTab, fileFilter, flatFiles, sessionId, workspace]);

  // 切换到大纲标签或切换活跃文件时自动加载大纲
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
    return flatFiles.filter((filePath) => {
      const lower = filePath.toLowerCase();
      return tokens.every((tok) => lower.includes(tok));
    }).slice(0, 120);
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

  const activeTitle = tabs.find((t) => t.path === activeTabPath)?.title ?? '';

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
                <FileIcon name={name} />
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
        activeTabPath={activeTabPath}
        gitStatuses={gitStatuses}
        dirtyDirs={dirtyDirs}
        onOpenFile={(p) => openFileInEditor(p)}
      />
    );
  };

  const renderOutlineBody = () => {
    if (!activeTabPath) {
      return <EmptyState title="尚未打开文件" description="在编辑器中打开代码文件后即可查看类、方法与函数大纲。" />;
    }
    if (outlineLoading) {
      return <div className="ide-tree-note">正在解析 {activeTitle} 的符号结构…</div>;
    }
    if (outlineError) {
      return <div className="ide-tree-note is-error">{outlineError}</div>;
    }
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
            onClick={() => {
              useIdeStore.getState().revealTabLine(activeTabPath, symbol.line, symbol.column ?? 1);
            }}
          >
            <span className="ide-outline-badge" aria-hidden="true">{outlineKindBadge(symbol.kind)}</span>
            <span className="ide-outline-name">{symbol.name}</span>
            <StatusPill tone="neutral" mono size="sm">L{symbol.line}</StatusPill>
          </ActionButton>
        ))}
      </div>
    );
  };

  return (
    <aside className="ide-left-sidebar" aria-label="IDE 探索侧栏">
      <div className="ide-sidebar-tabs" role="tablist" aria-label="探索栏视图">
        <ActionButton
          role="tab"
          size="xs"
          variant="ghost"
          aria-selected={leftTab === 'files'}
          className={`ide-sidebar-tab${leftTab === 'files' ? ' is-active' : ''}`}
          onClick={() => useIdeStore.getState().setLeftSidebarTab('files')}
        >
          文件
        </ActionButton>
        <ActionButton
          role="tab"
          size="xs"
          variant="ghost"
          aria-selected={leftTab === 'changes'}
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
          role="tab"
          size="xs"
          variant="ghost"
          aria-selected={leftTab === 'outline'}
          className={`ide-sidebar-tab${leftTab === 'outline' ? ' is-active' : ''}`}
          onClick={() => useIdeStore.getState().setLeftSidebarTab('outline')}
        >
          大纲
        </ActionButton>
      </div>

      {leftTab === 'files' && (
        <div className="ide-sidebar-panel" role="tabpanel" aria-label="工作区文件树">
          <div className="ide-sidebar-search">
            <Icon name="search" className="ide-sidebar-search-icon" />
            <input
              type="text"
              className="ide-sidebar-input"
              value={fileFilter}
              placeholder="实时筛选文件…"
              aria-label="实时筛选工作区文件"
              onChange={(e) => setFileFilter(e.target.value)}
            />
            {fileFilter && (
              <IconActionButton
                size="xs"
                variant="ghost"
                label="清空筛选"
                icon={<Icon name="close" />}
                onClick={() => setFileFilter('')}
              />
            )}
            <IconActionButton
              size="xs"
              variant="ghost"
              label="刷新文件树"
              title="刷新工作区文件树"
              icon={<Icon name="refresh" />}
              onClick={() => setLocalRevision((v) => v + 1)}
            />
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
              size="xs"
              variant="ghost"
              label="刷新变更列表"
              title="刷新 Git 工作区变更"
              disabled={!sessionId || changesState === 'loading'}
              icon={<Icon name="refresh" />}
              onClick={() => { if (sessionId) void useStore.getState().loadChanges(); }}
            />
          </div>

          <div className="ide-sidebar-scroll">
            {changeFiles.length === 0 ? (
              <EmptyState
                title="工作区很干净"
                description="当前没有未提交的 Git 变更文件。"
              />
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
                        size="xs"
                        variant="ghost"
                        title={`点击并排 Diff 查看 ${cleanPath}`}
                        className="ide-change-main"
                        onClick={() => openFileInEditor(cleanPath, 'split')}
                      >
                        <span className={`ide-git-badge is-${kind}`}>{letter}</span>
                        <span className="ide-flat-text">
                          <span className="ide-tree-name">{name}</span>
                          {dir && <span className="ide-flat-dir">{dir}</span>}
                        </span>
                        <span className="ide-change-stats">
                          {typeof file.added === 'number' && file.added > 0 && (
                            <span className="is-add">+{file.added}</span>
                          )}
                          {typeof file.removed === 'number' && file.removed > 0 && (
                            <span className="is-del">-{file.removed}</span>
                          )}
                        </span>
                      </ActionButton>
                      <div className="ide-change-quick-modes">
                        <ActionButton
                          size="xs"
                          variant="ghost"
                          title="以纯代码视图打开"
                          onClick={() => openFileInEditor(cleanPath, 'code')}
                        >
                          代码
                        </ActionButton>
                        <ActionButton
                          size="xs"
                          variant="ghost"
                          title="以行内 Diff 打开"
                          onClick={() => openFileInEditor(cleanPath, 'inline')}
                        >
                          行内
                        </ActionButton>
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
          <div className="ide-sidebar-search">
            <Icon name="search" className="ide-sidebar-search-icon" />
            <input
              type="text"
              className="ide-sidebar-input"
              value={outlineFilter}
              placeholder={activeTitle ? `筛选 ${activeTitle} 符号…` : '筛选符号…'}
              aria-label="筛选当前文件符号大纲"
              onChange={(e) => setOutlineFilter(e.target.value)}
            />
            <IconActionButton
              size="xs"
              variant="ghost"
              label="刷新符号大纲"
              title="重新解析当前文件符号"
              disabled={!activeTabPath || outlineLoading}
              icon={<Icon name="refresh" />}
              onClick={() => { if (activeTabPath) void refreshOutline(activeTabPath); }}
            />
          </div>

          <div className="ide-sidebar-scroll">
            {renderOutlineBody()}
          </div>
        </div>
      )}
    </aside>
  );
}
