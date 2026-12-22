import { useEffect, useRef, useState, type KeyboardEvent as ReactKeyboardEvent, type MouseEvent as ReactMouseEvent } from 'react';
import { api } from '../../api.js';
import { statusKind } from '../../lib/changes.js';
import { normalizePath } from '../../lib/diff.js';
import { errorInfo } from '../../lib/errors.js';
import { isImeComposing } from '../../lib/ime-guard.js';
import type { SessionFilesControllerEntry } from '../../types/server.js';
import { Icon } from '../Icon.js';
import { statusLetter } from '../inspector/diff-format.js';
import { ActionButton } from '../ui/index.js';
import { IdeFileIcon, IdeIcon } from './IdeIcons.js';
import { resolveParentDir } from './ide-tree-helpers.js';

type TreeEntry = SessionFilesControllerEntry & { type?: string };

interface DirectoryState {
  entries: TreeEntry[];
  status: 'loading' | 'ready' | 'error';
  error?: string;
  truncated?: boolean;
}

export interface TreeContextTarget {
  path: string;
  name: string;
  directory: boolean;
  x: number;
  y: number;
}

interface TreeContextProps {
  sessionId: string | null;
  workspace: string;
  revision: number;
  collapseNonce: number;
  locateTarget: { path: string; nonce: number } | null;
  activeTabPath: string | null;
  gitStatuses: Map<string, string>;
  dirtyDirs: Set<string>;
  onOpenFile: (path: string) => void;
  onContextMenu?: (target: TreeContextTarget) => void;
  onConsumeLocate?: (nonce: number) => void;
  onRenameNode?: (path: string, directory: boolean) => void;
  onDeleteNode?: (target: { path: string; name: string; directory: boolean }) => void;
}

interface IdeTreeBranchProps extends TreeContextProps {
  dirPath: string;
  depth: number;
}

function isDirEntry(entry: TreeEntry): boolean {
  return Boolean(entry.directory || entry.type === 'directory');
}

function sortTreeEntries(entries: readonly TreeEntry[]): TreeEntry[] {
  return [...entries].sort((a, b) => {
    const dirDiff = Number(isDirEntry(b)) - Number(isDirEntry(a));
    if (dirDiff !== 0) return dirDiff;
    return a.name.localeCompare(b.name, undefined, { numeric: true, sensitivity: 'base' });
  });
}

function useIdeDirectory(
  sessionId: string | null,
  workspace: string,
  dirPath: string,
  enabled: boolean,
  revision: number
): DirectoryState {
  const [state, setState] = useState<DirectoryState>({ entries: [], status: 'loading' });
  useEffect(() => {
    if (!enabled || (!sessionId && !workspace)) return;
    let alive = true;
    setState((prev) => ({ ...prev, status: 'loading', error: '' }));
    const req = sessionId ? api.files(sessionId, dirPath) : api.workspaceTree(workspace, dirPath);
    req
      .then((res) => {
        if (!alive) return;
        setState({
          entries: sortTreeEntries(res?.entries || []),
          truncated: res?.truncated,
          status: 'ready'
        });
      })
      .catch((err) => {
        if (!alive) return;
        setState((prev) => ({ ...prev, status: 'error', error: errorInfo(err).message || '加载目录失败' }));
      });
    return () => { alive = false; };
  }, [sessionId, workspace, dirPath, enabled, revision]);
  return state;
}

/** JetBrains New UI 工作区懒加载目录树：彩色语言/语义目录图标、定位展开、全部折叠与右键菜单。 */
export function IdeTreeBranch(props: IdeTreeBranchProps) {
  const { dirPath, depth, ...ctx } = props;
  const data = useIdeDirectory(ctx.sessionId, ctx.workspace, dirPath, true, ctx.revision);
  if (data.status === 'loading' && data.entries.length === 0) {
    return <div className="ide-tree-note" style={{ paddingLeft: `${12 + depth * 14}px` }}>加载中…</div>;
  }
  if (data.status === 'error') {
    return <div className="ide-tree-note is-error" style={{ paddingLeft: `${12 + depth * 14}px` }}>{data.error}</div>;
  }
  if (data.entries.length === 0) {
    return <div className="ide-tree-note" style={{ paddingLeft: `${12 + depth * 14}px` }}>（空目录）</div>;
  }
  return (
    <div role="group" className="ide-tree-group">
      {data.entries.map((entry) => (
        <IdeTreeNode key={entry.path} entry={entry} depth={depth} {...ctx} />
      ))}
      {data.truncated && (
        <div className="ide-tree-note" style={{ paddingLeft: `${12 + depth * 14}px` }}>部分条目已省略，可使用顶部搜索定位</div>
      )}
    </div>
  );
}

interface TreeNodeProps extends TreeContextProps {
  entry: TreeEntry;
  depth: number;
}

function IdeTreeNode(props: TreeNodeProps) {
  const { entry, depth, ...ctx } = props;
  const {
    collapseNonce, locateTarget, activeTabPath, gitStatuses, dirtyDirs,
    onOpenFile, onContextMenu, onConsumeLocate, onRenameNode, onDeleteNode
  } = ctx;
  const [expanded, setExpanded] = useState(false);
  const nodeRef = useRef<HTMLDivElement | null>(null);
  const directory = isDirEntry(entry);
  const cleanPath = normalizePath(entry.path);
  const isActive = !directory && activeTabPath === cleanPath;
  const gitStatus = gitStatuses.get(cleanPath) || '';
  const hasDirChanges = directory && dirtyDirs.has(cleanPath);
  const badgeLetter = gitStatus ? statusLetter(gitStatus) : '';
  const badgeKind = gitStatus ? statusKind(gitStatus) : '';

  // 全部折叠信号
  useEffect(() => {
    if (collapseNonce > 0) setExpanded(false);
  }, [collapseNonce]);

  // 定位当前打开文件：若本目录是目标文件祖先则自动展开；若本节点即目标文件则滚动居中并消费请求，避免后续手动折叠后又弹开
  useEffect(() => {
    if (!locateTarget?.path) return;
    const target = normalizePath(locateTarget.path);
    if (directory && target.startsWith(`${cleanPath}/`)) {
      setExpanded(true);
    } else if (!directory && target === cleanPath) {
      nodeRef.current?.scrollIntoView?.({ block: 'center', behavior: 'smooth' });
      onConsumeLocate?.(locateTarget.nonce);
    }
  }, [locateTarget, directory, cleanPath, onConsumeLocate]);

  const moveFocusBy = (delta: number) => {
    const row = nodeRef.current?.querySelector<HTMLElement>(':scope > [role="treeitem"]');
    const tree = row?.closest<HTMLElement>('[role="tree"]');
    if (!row || !tree) return;
    const items = [...tree.querySelectorAll<HTMLElement>('[role="treeitem"]')];
    const idx = items.indexOf(row);
    if (idx < 0) return;
    items[Math.max(0, Math.min(items.length - 1, idx + delta))]?.focus();
  };

  const handleRowKeyDown = (event: ReactKeyboardEvent<HTMLElement>) => {
    if (isImeComposing(event) || event.getModifierState?.('AltGraph')) return;
    if (event.key === 'ArrowDown') { event.preventDefault(); moveFocusBy(1); return; }
    if (event.key === 'ArrowUp') { event.preventDefault(); moveFocusBy(-1); return; }
    if (event.key === 'ArrowRight') {
      event.preventDefault();
      if (directory && !expanded) setExpanded(true);
      else if (directory && expanded) moveFocusBy(1);
      return;
    }
    if (event.key === 'ArrowLeft') {
      event.preventDefault();
      if (directory && expanded) { setExpanded(false); return; }
      const parentNode = nodeRef.current?.parentElement?.closest<HTMLElement>('.ide-tree-node');
      parentNode?.querySelector<HTMLElement>(':scope > [role="treeitem"]')?.focus();
      return;
    }
    if (event.key === 'Enter' && !event.ctrlKey && !event.metaKey && !event.altKey) {
      event.preventDefault();
      if (directory) setExpanded((prev) => !prev);
      else onOpenFile(cleanPath);
      return;
    }
    if ((event.key === 'F2' && !event.shiftKey && !event.ctrlKey && !event.metaKey && !event.altKey)
      || (event.key === 'F6' && event.shiftKey && !event.ctrlKey && !event.metaKey && !event.altKey)) {
      if (!onRenameNode) return;
      event.preventDefault();
      onRenameNode(cleanPath, directory);
      return;
    }
    if (event.key === 'Delete' && !event.ctrlKey && !event.metaKey && !event.altKey && !event.shiftKey) {
      if (!onDeleteNode) return;
      event.preventDefault();
      onDeleteNode({ path: cleanPath, name: entry.name, directory });
    }
  };

  const handleContextMenu = (event: ReactMouseEvent) => {
    if (!onContextMenu) return;
    event.preventDefault();
    event.stopPropagation();
    const maxX = typeof window !== 'undefined' ? Math.max(12, window.innerWidth - 210) : event.clientX;
    const maxY = typeof window !== 'undefined' ? Math.max(12, window.innerHeight - 240) : event.clientY;
    onContextMenu({
      path: cleanPath,
      name: entry.name,
      directory,
      x: Math.max(8, Math.min(event.clientX, maxX)),
      y: Math.max(8, Math.min(event.clientY, maxY))
    });
  };

  return (
    <div ref={nodeRef} className="ide-tree-node">
      <ActionButton
        role="treeitem"
        variant="ghost"
        size="xs"
        aria-expanded={directory ? expanded : undefined}
        aria-selected={isActive}
        title={cleanPath}
        className={`ide-tree-row${isActive ? ' is-active' : ''}`}
        style={{ paddingLeft: `${8 + depth * 14}px` }}
        onContextMenu={handleContextMenu}
        onKeyDown={handleRowKeyDown}
        onClick={() => {
          if (directory) setExpanded((prev) => !prev);
          else onOpenFile(cleanPath);
        }}
      >
        <span className={`ide-tree-caret${directory ? '' : ' is-leaf'}${expanded ? ' is-open' : ''}`} aria-hidden="true">
          {directory && <Icon name="chevron" />}
        </span>
        <IdeFileIcon name={entry.name} directory={directory} open={expanded} />
        <span className="ide-tree-name">{entry.name}</span>
        {badgeLetter && (
          <span className={`ide-git-badge is-${badgeKind}`} aria-label={`Git 状态 ${badgeLetter}`}>
            {badgeLetter}
          </span>
        )}
        {!badgeLetter && hasDirChanges && (
          <span className="ide-git-dir-dot" aria-label="目录内有修改" />
        )}
      </ActionButton>
      {directory && expanded && (
        <IdeTreeBranch dirPath={entry.path} depth={depth + 1} {...ctx} />
      )}
    </div>
  );
}

interface IdeTreeContextMenuProps {
  target: TreeContextTarget | null;
  canMutate: boolean;
  onClose: () => void;
  onOpen: (path: string) => void;
  onCreateFile: (baseDir: string) => void;
  onCreateDir: (baseDir: string) => void;
  onFindInDir?: (dirPath: string) => void;
  onRename: (path: string, directory: boolean) => void;
  onCopyPath: (path: string) => void;
  onOpenNative?: (path: string, mode: 'open' | 'reveal') => void;
  onDelete: (target: TreeContextTarget) => void;
}

/** 项目树节点右键菜单（新建文件/目录、目录内查找、重命名、复制相对路径、本机打开/定位、安全删除）。 */
export function IdeTreeContextMenu({
  target,
  canMutate,
  onClose,
  onOpen,
  onCreateFile,
  onCreateDir,
  onFindInDir,
  onRename,
  onCopyPath,
  onOpenNative,
  onDelete
}: IdeTreeContextMenuProps) {
  const menuRef = useRef<HTMLDivElement | null>(null);

  useEffect(() => {
    if (!target || typeof document === 'undefined') return;
    const onPointerDown = (event: PointerEvent) => {
      if (menuRef.current && !menuRef.current.contains(event.target as Node)) onClose();
    };
    const onKeyDown = (event: KeyboardEvent) => {
      if (event.key === 'Escape') onClose();
    };
    document.addEventListener('pointerdown', onPointerDown);
    document.addEventListener('keydown', onKeyDown);
    return () => {
      document.removeEventListener('pointerdown', onPointerDown);
      document.removeEventListener('keydown', onKeyDown);
    };
  }, [target, onClose]);

  if (!target) return null;
  const createBaseDir = resolveParentDir(target.path, target.directory);
  const newFileLabel = target.directory ? '在此目录新建文件…' : '新建同级文件…';
  const newDirLabel = target.directory ? '在此目录新建文件夹…' : '新建同级文件夹…';

  return (
    <div
      ref={menuRef}
      className="ide-context-menu"
      role="menu"
      aria-label="文件树操作菜单"
      data-workbench-menu-open="true"
      style={{ top: `${target.y}px`, left: `${target.x}px` }}
    >
      {!target.directory && (
        <ActionButton
          role="menuitem" size="xs" variant="ghost" className="ide-ctx-item"
          onClick={() => { onOpen(target.path); onClose(); }}
        >
          <span>打开文件</span>
        </ActionButton>
      )}
      <ActionButton
        role="menuitem" size="xs" variant="ghost" className="ide-ctx-item"
        disabled={!canMutate}
        onClick={() => onCreateFile(createBaseDir)}
      >
        <span className="ide-ctx-label">
          <IdeIcon name="file-plus" />
          <span>{newFileLabel}</span>
        </span>
      </ActionButton>
      <ActionButton
        role="menuitem" size="xs" variant="ghost" className="ide-ctx-item"
        disabled={!canMutate}
        onClick={() => onCreateDir(createBaseDir)}
      >
        <span className="ide-ctx-label">
          <IdeIcon name="folder-plus" />
          <span>{newDirLabel}</span>
        </span>
      </ActionButton>
      {target.directory && onFindInDir && (
        <ActionButton
          role="menuitem" size="xs" variant="ghost" className="ide-ctx-item"
          onClick={() => { onFindInDir(target.path); onClose(); }}
        >
          <span className="ide-ctx-label">
            <IdeIcon name="find-in-files" colored />
            <span>在此目录中查找…</span>
          </span>
        </ActionButton>
      )}
      <ActionButton
        role="menuitem" size="xs" variant="ghost" className="ide-ctx-item"
        disabled={!canMutate}
        onClick={() => onRename(target.path, target.directory)}
      >
        <span className="ide-ctx-label">
          <Icon name="edit" />
          <span>重命名…</span>
        </span>
      </ActionButton>
      <ActionButton
        role="menuitem" size="xs" variant="ghost" className="ide-ctx-item"
        onClick={() => { onCopyPath(target.path); onClose(); }}
      >
        <span className="ide-ctx-label">
          <Icon name="copy" />
          <span>复制相对路径</span>
        </span>
      </ActionButton>
      {onOpenNative && !target.directory && (
        <ActionButton
          role="menuitem" size="xs" variant="ghost" className="ide-ctx-item"
          onClick={() => { onOpenNative(target.path, 'open'); onClose(); }}
        >
          <span className="ide-ctx-label">
            <Icon name="file" />
            <span>用系统应用打开</span>
          </span>
        </ActionButton>
      )}
      {onOpenNative && (
        <ActionButton
          role="menuitem" size="xs" variant="ghost" className="ide-ctx-item"
          onClick={() => { onOpenNative(target.path, 'reveal'); onClose(); }}
        >
          <span className="ide-ctx-label">
            <Icon name="folderOpen" />
            <span>在文件夹中显示</span>
          </span>
        </ActionButton>
      )}
      <div className="ide-ctx-sep" role="separator" />
      <ActionButton
        role="menuitem" size="xs" variant="ghost" className="ide-ctx-item is-danger"
        disabled={!canMutate}
        onClick={() => onDelete(target)}
      >
        <span className="ide-ctx-label">
          <Icon name="trash" />
          <span>删除</span>
        </span>
      </ActionButton>
    </div>
  );
}
