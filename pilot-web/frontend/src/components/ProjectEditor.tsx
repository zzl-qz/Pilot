import { useEffect, useRef, useState } from 'react';
import { Button } from '@astryxdesign/core/Button';
import { IconButton } from '@astryxdesign/core/IconButton';
import { TextInput } from '@astryxdesign/core/TextInput';
import { Modal } from './Modal.jsx';
import { Icon, FileIcon } from './Icon.jsx';
import { ActionButton } from './ui/ActionButton.js';
import { useStore } from '../store.js';
import { api } from '../api.js';
import { errorInfo } from '../lib/errors.js';
import { MarkdownBody } from './MarkdownBody.jsx';
import { appendProjectFolders, folderPaths, MAX_PROJECT_FOLDERS, validateProjectFolders } from '../lib/project/folders.js';
import type { ApiResults } from '../types/api.js';
import type * as S from '../types/server.js';
import './project-editor.css';

/* ---------- 项目编辑 ---------- */

type ProjectPermissionPreset = '' | 'READ_ONLY' | 'ASK' | 'AUTO_EDIT' | 'AUTO';

interface ProjectSecurityFields {
  permissionMode?: string | null;
  sandboxEnabled?: boolean | null;
  sandboxMode?: string | null;
}

interface ProjectPatchPayload {
  name: string;
  permissionMode: string | null;
  sandboxEnabled: boolean | null;
  sandboxMode: string | null;
  updateSecurityPreset: boolean;
}

interface ProjectCreatePayload {
  name: string;
  folders?: string[];
  agents?: string;
  permissionMode?: string | null;
  sandboxEnabled?: boolean | null;
  sandboxMode?: string | null;
}

const PROJECT_PERMISSION_PRESETS: readonly { value: ProjectPermissionPreset; label: string; hint: string }[] = [
  { value: '', label: '继承全局', hint: '跟随全局设置中的默认权限档位。' },
  { value: 'READ_ONLY', label: '只读', hint: '仅允许读取与检索，拒绝修改文件与执行命令。' },
  { value: 'ASK', label: '逐次询问', hint: '修改文件与执行命令均需逐次人工批准。' },
  { value: 'AUTO_EDIT', label: '自动改文件', hint: '工作区内编辑文件自动生效，执行命令仍需人工确认。' },
  { value: 'AUTO', label: '全自动', hint: '常规改动与命令自动放行；沙箱外不可逆操作仍强制人工确认。' }
];

const PROJECT_SANDBOX_PRESETS: readonly { value: string | null; label: string; hint: string }[] = [
  { value: null, label: '继承全局', hint: '跟随全局设置中的命令沙箱模式。' },
  { value: 'READ_ONLY', label: '只读', hint: '本项目命令只能读，工作区与缓存都不可写。' },
  { value: 'WORKSPACE_WRITE', label: '工作区可写（默认）', hint: '本项目命令可写工作区、构建缓存与私有临时目录。' },
  { value: 'DANGER_FULL_ACCESS', label: '完全访问', hint: '本项目命令不套 OS 沙箱，直接在本机执行。' }
];

function normalizeProjectSandboxMode(mode: unknown, legacyEnabled?: unknown): string | null {
  if (typeof mode === 'string' && mode.trim()) {
    const upper = mode.trim().toUpperCase();
    if (upper === 'READ_ONLY' || upper === 'WORKSPACE_WRITE' || upper === 'DANGER_FULL_ACCESS') return upper;
  }
  if (typeof legacyEnabled === 'boolean') return legacyEnabled ? 'WORKSPACE_WRITE' : 'DANGER_FULL_ACCESS';
  return null;
}

function normalizePermissionPreset(raw: unknown): ProjectPermissionPreset {
  if (typeof raw !== 'string') return '';
  const upper = raw.trim().toUpperCase();
  if (upper === 'READ_ONLY' || upper === 'ASK' || upper === 'AUTO_EDIT' || upper === 'AUTO') return upper;
  return '';
}

export function ProjectEditor() {
  const editor = useStore(state => state.ui.projectEditor);
  const project = useStore(state => state.projects.find(item => item.id === state.ui.projectEditor?.id));
  const projectSecurity = project as (typeof project & ProjectSecurityFields) | undefined;
  const [name, setName] = useState(editor?.name ?? project?.name ?? '');
  const [folders, setFolders] = useState((editor?.folders ?? project?.folders ?? []).join('\n'));
  const [permissionMode, setPermissionMode] = useState<ProjectPermissionPreset>(() =>
    normalizePermissionPreset(projectSecurity?.permissionMode)
  );
  const [sandboxMode, setSandboxMode] = useState<string | null>(() =>
    normalizeProjectSandboxMode(projectSecurity?.sandboxMode, projectSecurity?.sandboxEnabled)
  );
  const [constraints, setConstraints] = useState('');
  const [agentsLocked, setAgentsLocked] = useState(false);
  const [agentsMaxChars, setAgentsMaxChars] = useState<number>();
  const [agentsReady, setAgentsReady] = useState(!editor?.id);
  const [editingAgents, setEditingAgents] = useState(!editor?.id);
  const [busy, setBusy] = useState('');
  const [error, setError] = useState('');
  const [browserOpen, setBrowserOpen] = useState(false);
  const [notice, setNotice] = useState('');
  const mounted = useRef(true);
  useEffect(() => { mounted.current = true; return () => { mounted.current = false; }; }, []);
  useEffect(() => {
    setPermissionMode(normalizePermissionPreset(projectSecurity?.permissionMode));
    setSandboxMode(normalizeProjectSandboxMode(projectSecurity?.sandboxMode, projectSecurity?.sandboxEnabled));
  }, [project?.id, projectSecurity?.permissionMode, projectSecurity?.sandboxMode, projectSecurity?.sandboxEnabled]);
  const paths = folderPaths(folders);
  const close = () => useStore.getState().setUi({ projectEditor: null });

  useEffect(() => {
    if (!editor?.id) {
      return;
    }
    let cancel = false;
    setAgentsReady(false);
    api.readProjectAgents(editor.id).then(file => {
      if (cancel) return;
      const text = file?.text || '';
      setConstraints(text);
      setAgentsLocked(Boolean(file?.truncated));
      setAgentsMaxChars(file?.maxChars);
      setEditingAgents(!text.trim());
      setAgentsReady(true);
    }).catch(failure => {
      if (cancel) return;
      setError(errorInfo(failure).message || '读不到 AGENTS.md。');
    });
    return () => { cancel = true; };
  }, [editor?.id]);

  function addFolders(selected: string[]) {
    try {
      setFolders(appendProjectFolders(folders, selected));
      setError('');
    } catch (failure) {
      setError(errorInfo(failure).message || '无法添加所选目录。');
    }
  }

  async function chooseFolders() {
    if (busy) return;
    setError('');
    const desktop = window.pilotDesktop;
    if (!desktop?.selectDirectories) {
      setBrowserOpen(true);
      return;
    }
    setBusy('pick');
    try {
      const result = await desktop.selectDirectories();
      if (!mounted.current) return;
      if (!result.ok) {
        setNotice(result.message || '系统目录选择暂不可用，请改用下方的服务端目录浏览。');
        setBrowserOpen(true);
      } else if (!result.canceled) {
        if (!Array.isArray(result.paths)) throw new Error('目录选择器返回了无效结果，请重试。');
        if (result.paths.length) addFolders(result.paths);
      }
    } catch (failure) {
      if (!mounted.current) return;
      setNotice(`${errorInfo(failure).message || '无法打开系统目录选择器。'} 请改用下方的服务端目录浏览。`);
      setBrowserOpen(true);
    } finally {
      if (mounted.current) setBusy('');
    }
  }

  async function update(kind: 'save' | 'delete') {
    if (busy) return;
    setBusy(kind);
    setError('');
    try {
      const list = kind === 'delete' ? [] : validateProjectFolders(folders);
      if (kind === 'delete' && editor?.id) {
        await api.deleteProject(editor.id);
      } else if (editor?.id) {
        await (api.renameProject as (id: string, body: ProjectPatchPayload) => Promise<unknown>)(editor.id, {
          name,
          permissionMode: permissionMode || null,
          sandboxMode,
          sandboxEnabled: sandboxMode === null ? null : sandboxMode !== 'DANGER_FULL_ACCESS',
          updateSecurityPreset: true
        });
        // 先写回打开时读到的那份文件，再改文件夹列表，避免顺序一变就写进另一个目录。
        if (agentsReady && !agentsLocked) {
          await api.saveProjectAgents(editor.id, constraints);
        }
        await api.saveProjectFolders(editor.id, list);
      } else {
        await (api.createProject as (body: ProjectCreatePayload) => Promise<unknown>)({
          name,
          folders: list,
          agents: constraints,
          permissionMode: permissionMode || null,
          sandboxMode,
          sandboxEnabled: sandboxMode === null ? null : sandboxMode !== 'DANGER_FULL_ACCESS'
        });
      }
      await useStore.getState().loadProjects();
      if (useStore.getState().ui.projectEditor === editor) close();
    } catch (failure) {
      setError(errorInfo(failure).message || '无法更新项目，请重试。');
    } finally {
      setBusy('');
    }
  }

  const footer = <>
        {editor?.id && <ActionButton id="project-delete" variant="danger" className="pilot-danger" label="删除项目"
          loading={busy === 'delete'} loadingLabel="删除中"
          disabled={Boolean(busy)} onClick={() => useStore.getState().askConfirm({
            title: '删除项目',
            message: `确定删除项目「${project?.name || name}」吗？`,
            confirmText: '删除',
            danger: true,
            onConfirm: () => update('delete')
          })} />}
        <ActionButton id="project-save" onClick={() => update('save')} variant="primary" label="保存"
          loading={busy === 'save'} loadingLabel="保存中"
          disabled={Boolean(busy) || !name.trim() || !paths.length || (Boolean(editor?.id) && !agentsReady)} />
  </>;

  return <Modal id="project-modal" title={editor?.id ? '编辑项目' : '新建项目'} onClose={close} dismissible={!busy} purpose="form" footer={footer}>
    <form className="pilot-form" onSubmit={event => {
      event.preventDefault();
      if (name.trim()) void update('save');
    }} onKeyDown={event => {
      if (event.key === 'Enter' && (event.nativeEvent.isComposing || event.keyCode === 229)) event.preventDefault();
    }}>
      <TextInput id="project-name" label="项目名称" width="100%" size="lg" value={name} isDisabled={Boolean(busy)} onChange={setName} />
      <div className="project-constraints">
        <div className="agents-head">
          <span id="project-constraints-label">AGENTS.md</span>
          {agentsReady && !agentsLocked && constraints.trim() && (
            <Button type="button" variant="ghost" label={editingAgents ? '看渲染' : '编辑'}
              isDisabled={Boolean(busy)} onClick={() => setEditingAgents(value => !value)} />
          )}
        </div>
        {editingAgents || !constraints.trim() ? (
          <textarea id="project-constraints" aria-labelledby="project-constraints-label" value={constraints}
            readOnly={agentsLocked} maxLength={agentsMaxChars}
            disabled={Boolean(busy) || (Boolean(editor?.id) && !agentsReady)}
            placeholder={'用平时说话的方式写，保存后会在文件夹根目录创建 AGENTS.md。\n\n# 必须遵守\n- 金额计算必须调用 Money.round'}
            onChange={event => setConstraints(event.target.value)} />
        ) : (
          <div className="agents-preview" aria-labelledby="project-constraints-label">
            <MarkdownBody text={constraints} />
          </div>
        )}
        <p className="project-folder-help">只认第一个文件夹根目录的 AGENTS.md。这里没有这份文件就不算有约定。写好后保存，会自动创建。</p>
        {agentsLocked && <p className="pilot-inline-status" role="status">这份文件超过模型读取上限（{agentsMaxChars} 字）。这里只预览前缀，请在仓库里编辑。</p>}
      </div>
      <section className="project-folders-section" aria-labelledby="project-folders-label">
        <div className="project-folders-heading">
          <span id="project-folders-label">绑定文件夹 <span className="project-folder-count">{paths.length} / {MAX_PROJECT_FOLDERS}</span></span>
          <Button id="project-choose-folders" label={busy === 'pick' ? '正在选择…' : '添加文件夹'}
            isDisabled={Boolean(busy)} onClick={chooseFolders} />
        </div>
        <p className="project-folder-help">可绑定多个目录，对话按工作区路径归组到项目。</p>
        {paths.length ? <ul className="project-folder-list" aria-label="已选文件夹">
          {paths.map(path => <li key={path}>
            <FileIcon directory />
            <span className="project-selected-path" title={path}>{path}</span>
            <IconButton label={`移除 ${path}`} icon={<Icon name="close" />} variant="ghost" isDisabled={Boolean(busy)}
              onClick={() => setFolders(paths.filter(item => item !== path).join('\n'))} />
          </li>)}
        </ul> : <p className="project-no-folders">尚未添加文件夹，点「添加文件夹」选一个或多个目录。</p>}
        {notice && <p className="pilot-inline-status" role="status">{notice}</p>}
        {browserOpen && <ProjectDirectoryBrowser disabled={Boolean(busy)} selected={paths} onAdd={addFolders}
          onClose={() => setBrowserOpen(false)} />}
      </section>
      <section className="project-folders-section project-security-preset" aria-labelledby="project-security-preset-label">
        <div className="project-folders-heading">
          <span id="project-security-preset-label">安全预设</span>
        </div>
        <p className="project-folder-help">为每个项目独立设置默认权限档位与 OS 沙箱开关，避免受信任仓库与临时打开的目录共用同一档位。</p>
        <div style={{ display: 'grid', gap: 'var(--space-1)' }}>
          <span id="project-permission-mode-label" className="project-folder-help">默认权限档位</span>
          <div
            id="project-permission-mode-group"
            role="group"
            aria-labelledby="project-permission-mode-label"
            style={{ display: 'flex', flexWrap: 'wrap', gap: 'var(--space-1)' }}
          >
            {PROJECT_PERMISSION_PRESETS.map(option => {
              const active = permissionMode === option.value;
              return (
                <ActionButton
                  key={option.value || 'inherit'}
                  type="button"
                  size="sm"
                  variant={active ? 'primary' : 'secondary'}
                  label={option.label}
                  title={option.hint}
                  aria-pressed={active}
                  disabled={Boolean(busy)}
                  onClick={() => setPermissionMode(option.value)}
                />
              );
            })}
          </div>
          <p className="project-folder-help">
            {PROJECT_PERMISSION_PRESETS.find(item => item.value === permissionMode)?.hint}
          </p>
        </div>
        <div style={{ display: 'grid', gap: 'var(--space-1)' }}>
          <span id="project-sandbox-enabled-label" className="project-folder-help">命令沙箱</span>
          <div
            id="project-sandbox-enabled-group"
            role="group"
            aria-labelledby="project-sandbox-enabled-label"
            style={{ display: 'flex', flexWrap: 'wrap', gap: 'var(--space-1)' }}
          >
            {PROJECT_SANDBOX_PRESETS.map(option => {
              const active = sandboxMode === option.value;
              return (
                <ActionButton
                  key={option.value === null ? 'inherit' : String(option.value)}
                  type="button"
                  size="sm"
                  variant={active ? 'primary' : 'secondary'}
                  label={option.label}
                  title={option.hint}
                  aria-pressed={active}
                  disabled={Boolean(busy)}
                  onClick={() => setSandboxMode(option.value)}
                />
              );
            })}
          </div>
          <p className="project-folder-help">
            {PROJECT_SANDBOX_PRESETS.find(item => item.value === sandboxMode)?.hint}
          </p>
        </div>
      </section>
      {error && <p className="pilot-inline-status" role="alert">{error}</p>}

    </form>
  </Modal>;
}

/** 浏览的是 Pilot 服务的目录。浏览器不伪造本地绝对路径，也不上传整个目录。 */
function ProjectDirectoryBrowser({ disabled, selected, onAdd, onClose }: {
  disabled: boolean; selected: string[]; onAdd: (paths: string[]) => void; onClose: () => void;
}) {
  const workspace = useStore(state => state.workspace);
  const [roots, setRoots] = useState<S.WorkspaceServiceRootEntry[]>([]);
  const [directory, setDirectory] = useState<ApiResults['workspaceBrowse'] | null>(null);
  const [path, setPath] = useState(workspace || '');
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const version = useRef(0);

  async function browse(target: string) {
    const request = ++version.current;
    setBusy(true);
    setError('');
    setDirectory(null);
    setPath(target);
    try {
      const result = await api.workspaceBrowse(target);
      if (request !== version.current) return;
      if (!result || typeof result.path !== 'string') throw new Error('服务端返回空目录信息，请重试。');
      setDirectory(result);
      setPath(result.path);
    } catch (failure) {
      if (request === version.current) setError(errorInfo(failure).message || '无法读取该目录。');
    } finally {
      if (request === version.current) setBusy(false);
    }
  }

  useEffect(() => {
    const request = ++version.current;
    setBusy(true);
    api.workspaceRoots().then(result => {
      if (request !== version.current) return;
      const entries = Array.isArray(result) ? result : [];
      setRoots(entries);
      return browse(workspace || entries[0]?.path || '');
    }).catch(failure => {
      if (request !== version.current) return;
      setError(errorInfo(failure).message || '无法读取目录入口，可填写路径后重试。');
      setBusy(false);
    });
    return () => { version.current++; };
  }, []);

  const unavailable = disabled || busy;
  function added(target: string) { return folderPaths([...selected, target].join('\n')).length === selected.length; }
  return <section className="project-folder-browser" aria-label="浏览服务端文件夹">
    <div className="project-folders-heading">
      <strong>浏览服务端文件夹</strong><Button label="收起目录浏览" variant="ghost" onClick={onClose} />
    </div>
    <p className="project-folder-help">这里显示 Pilot 服务所在电脑的目录，可逐个添加多个文件夹。</p>
    {!!roots.length && <div className="picker-roots" role="group" aria-label="目录入口">
      {roots.map(root => <Button key={root.path} label={root.label || root.path} isDisabled={unavailable} onClick={() => browse(root.path)} />)}
    </div>}
    <div className="project-folder-location">
      <TextInput id="project-browse-path" label="服务端目录路径" width="100%" value={path} hasSpellCheck={false}
        isDisabled={unavailable} onChange={setPath} onKeyDown={event => {
          if (event.key === 'Enter') {
            event.preventDefault(); event.stopPropagation();
            if (!event.nativeEvent.isComposing && event.keyCode !== 229 && !unavailable) void browse(path);
          }
        }} />
      <div className="project-folder-actions">
        <Button label="上一级" isDisabled={unavailable || !directory?.parent} onClick={() => browse(directory?.parent || '')} />
        <Button label="前往" isDisabled={unavailable} onClick={() => browse(path)} />
      </div>
    </div>
    {busy && <p role="status">正在读取文件夹…</p>}
    {error && <p className="pilot-inline-status" role="alert">{error} <Button label="重试读取目录" onClick={() => browse(path)} /></p>}
    {directory && <>
      <Button id="project-add-current" label={added(directory.path) ? '当前文件夹已添加' : '添加当前文件夹'}
        isDisabled={unavailable || path !== directory.path || added(directory.path)} onClick={() => onAdd([directory.path])} />
      <ul className="project-browser-list" aria-label="服务端子目录" aria-busy={busy}>
        {(directory.directories || directory.entries || []).map(entry => <li key={entry.path}>
          <ActionButton
            variant="ghost"
            size="sm"
            className="picker-item"
            label={entry.name || entry.path}
            disabled={unavailable}
            onClick={() => browse(entry.path)}
          >
            <FileIcon directory /><span className="project-browser-item-name">{entry.name || entry.path}</span>
          </ActionButton>
          <IconButton label={added(entry.path) ? `已添加 ${entry.name || entry.path}` : `添加 ${entry.name || entry.path}`}
            icon={<Icon name={added(entry.path) ? 'check' : 'plus'} />} variant="ghost" isDisabled={unavailable || added(entry.path)}
            onClick={() => onAdd([entry.path])} />
        </li>)}
        {!(directory.directories || directory.entries || []).length && <li className="project-folder-help">没有子目录，可添加当前文件夹。</li>}
      </ul>
    </>}
  </section>;
}

