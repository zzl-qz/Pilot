import { useEffect, useState } from 'react';
import { api } from '../../api.js';
import { statusKind } from '../../lib/changes.js';
import { normalizePath } from '../../lib/diff.js';
import { errorInfo } from '../../lib/errors.js';
import type { SessionFilesControllerEntry } from '../../types/server.js';
import { FileIcon, Icon } from '../Icon.js';
import { statusLetter } from '../inspector/diff-format.js';
import { ActionButton } from '../ui/index.js';

type TreeEntry = SessionFilesControllerEntry & { type?: string };

interface DirectoryState {
  entries: TreeEntry[];
  status: 'loading' | 'ready' | 'error';
  error?: string;
  truncated?: boolean;
}

interface IdeTreeBranchProps {
  sessionId: string | null;
  workspace: string;
  dirPath: string;
  depth: number;
  revision: number;
  activeTabPath: string | null;
  gitStatuses: Map<string, string>;
  dirtyDirs: Set<string>;
  onOpenFile: (path: string) => void;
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

/** 工作区懒加载折叠目录树分支，带 Git 文件/目录修改标记。 */
export function IdeTreeBranch({
  sessionId,
  workspace,
  dirPath,
  depth,
  revision,
  activeTabPath,
  gitStatuses,
  dirtyDirs,
  onOpenFile
}: IdeTreeBranchProps) {
  const data = useIdeDirectory(sessionId, workspace, dirPath, true, revision);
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
        <IdeTreeNode
          key={entry.path}
          entry={entry}
          depth={depth}
          sessionId={sessionId}
          workspace={workspace}
          revision={revision}
          activeTabPath={activeTabPath}
          gitStatuses={gitStatuses}
          dirtyDirs={dirtyDirs}
          onOpenFile={onOpenFile}
        />
      ))}
      {data.truncated && (
        <div className="ide-tree-note" style={{ paddingLeft: `${12 + depth * 14}px` }}>部分条目已省略，可使用顶部搜索定位</div>
      )}
    </div>
  );
}

interface TreeNodeProps {
  entry: TreeEntry;
  depth: number;
  sessionId: string | null;
  workspace: string;
  revision: number;
  activeTabPath: string | null;
  gitStatuses: Map<string, string>;
  dirtyDirs: Set<string>;
  onOpenFile: (path: string) => void;
}

function IdeTreeNode({
  entry,
  depth,
  sessionId,
  workspace,
  revision,
  activeTabPath,
  gitStatuses,
  dirtyDirs,
  onOpenFile
}: TreeNodeProps) {
  const [expanded, setExpanded] = useState(false);
  const directory = isDirEntry(entry);
  const cleanPath = normalizePath(entry.path);
  const isActive = !directory && activeTabPath === cleanPath;
  const gitStatus = gitStatuses.get(cleanPath) || '';
  const hasDirChanges = directory && dirtyDirs.has(cleanPath);
  const badgeLetter = gitStatus ? statusLetter(gitStatus) : '';
  const badgeKind = gitStatus ? statusKind(gitStatus) : '';

  return (
    <div className="ide-tree-node">
      <ActionButton
        role="treeitem"
        variant="ghost"
        size="xs"
        aria-expanded={directory ? expanded : undefined}
        aria-selected={isActive}
        title={cleanPath}
        className={`ide-tree-row${isActive ? ' is-active' : ''}`}
        style={{ paddingLeft: `${8 + depth * 14}px` }}
        onClick={() => {
          if (directory) setExpanded((prev) => !prev);
          else onOpenFile(cleanPath);
        }}
      >
        <span className={`ide-tree-caret${directory ? '' : ' is-leaf'}${expanded ? ' is-open' : ''}`} aria-hidden="true">
          {directory && <Icon name="chevron" />}
        </span>
        <FileIcon name={entry.name} directory={directory} open={expanded} />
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
        <IdeTreeBranch
          sessionId={sessionId}
          workspace={workspace}
          dirPath={entry.path}
          depth={depth + 1}
          revision={revision}
          activeTabPath={activeTabPath}
          gitStatuses={gitStatuses}
          dirtyDirs={dirtyDirs}
          onOpenFile={onOpenFile}
        />
      )}
    </div>
  );
}
