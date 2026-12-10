import type * as S from '../../types/server.js';
import type { ApiResults } from '../../types/api.js';
import { useEffect, useRef, useState } from 'react';
import { TextInput } from '@astryxdesign/core/TextInput';
import { errorInfo } from '../../lib/errors.js';
import { api } from '../../api.js';
import { useStore } from '../../store.js';
import { Modal } from '../Modal.jsx';
import { Icon, FileIcon } from '../Icon.jsx';
import { ActionButton } from '../ui/ActionButton.js';
import { EmptyState } from '../ui/EmptyState.js';

export function WorkspacePicker() {
  const picker = useStore((state) => state.ui.picker);
  const workspace = useStore((state) => state.workspace);
  const sessionId = useStore((state) => state.sessionId);
  const [roots, setRoots] = useState<(S.WorkspaceServiceRootEntry & { name?: string })[]>([]);
  const [path, setPath] = useState(workspace || '');
  const [directory, setDirectory] = useState<ApiResults['workspaceBrowse'] | null>(null);
  const [error, setError] = useState('');
  const [busy, setBusy] = useState(true);
  const [selecting, setSelecting] = useState(false);
  const [openingNative, setOpeningNative] = useState<'terminal' | 'ide' | null>(null);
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

  const openNativeDirectory = async (mode: 'terminal' | 'ide') => {
    const targetDir = directory?.path || '';
    if (!targetDir || openingNative) return;
    setOpeningNative(mode);
    try {
      const res = await api.openFileNative(sessionId, targetDir, '.', mode);
      useStore.getState().showNotice(
        res?.ok ? res.message : [res?.message, res?.alternative].filter(Boolean).join(' ') || '打开外部应用失败'
      );
    } catch (failure) {
      useStore.getState().showNotice(errorInfo(failure).message || '打开外部应用失败');
    } finally {
      setOpeningNative(null);
    }
  };

  const entries = directory?.directories || directory?.entries || [];
  return (
    <Modal
      id="picker"
      title={picker?.title || '选择工作区'}
      onClose={close}
      dismissible={!selecting}
      footer={
        <>
          <span id="picker-selected">{directory?.path || '选择一个文件夹'}</span>
          <ActionButton
            id="picker-open-terminal"
            size="sm"
            variant="ghost"
            label={openingNative === 'terminal' ? '正在打开…' : '终端'}
            title="在系统终端中打开当前浏览的目录"
            disabled={!directory?.path || busy || selecting || Boolean(openingNative)}
            onClick={() => { void openNativeDirectory('terminal'); }}
          />
          <ActionButton
            id="picker-open-ide"
            size="sm"
            variant="ghost"
            label={openingNative === 'ide' ? '正在打开…' : 'IDE'}
            title="在外部 IDE 中打开当前浏览的目录"
            disabled={!directory?.path || busy || selecting || Boolean(openingNative)}
            onClick={() => { void openNativeDirectory('ide'); }}
          />
          <ActionButton
            id="picker-confirm"
            label={selecting ? '正在选择…' : '选择此文件夹'}
            variant="primary"
            disabled={!canPick}
            onClick={selectDirectory}
          />
        </>
      }
    >
      {!!roots.length && (
        <div className="picker-roots" role="group" aria-label="常用文件夹">
          {roots.map((root) => (
            <ActionButton
              key={root.path}
              size="sm"
              variant="secondary"
              label={root.label || root.name || root.path}
              disabled={busy || selecting}
              onClick={() => void browse(root.path)}
            />
          ))}
        </div>
      )}
      <form
        className="picker-toolbar"
        onSubmit={(event) => {
          event.preventDefault();
          if (!busy && !selecting) void browse(path);
        }}
        onKeyDown={(event) => {
          if (event.key === 'Enter' && (event.nativeEvent.isComposing || event.keyCode === 229)) event.preventDefault();
        }}
      >
        <TextInput
          id="picker-path"
          label="工作区路径"
          size="lg"
          width="100%"
          value={path}
          hasSpellCheck={false}
          autoComplete="off"
          isDisabled={busy || selecting}
          onChange={setPath}
        />
        <ActionButton
          id="picker-up"
          variant="secondary"
          label="上一级"
          disabled={busy || selecting || !directory?.parent}
          onClick={() => void browse(directory?.parent || '')}
        />
        <ActionButton id="picker-go" variant="secondary" label="前往" type="submit" disabled={busy || selecting} />
      </form>
      {busy && <p className="picker-status" role="status">正在读取文件夹…</p>}
      {error && (
        <div className="picker-status">
          <p ref={errorRef} id="picker-error" className="pilot-inline-status" role="alert">{error}</p>
          {retry && <ActionButton size="sm" variant="secondary" label="重试读取文件夹" onClick={retry} />}
        </div>
      )}
      <ul id="picker-list" className="picker-list" aria-label="文件夹" aria-busy={busy}>
        {entries.map((entry) => (
          <li key={entry.path}>
            <ActionButton
              variant="ghost"
              className="picker-item"
              label={entry.name || entry.path}
              disabled={busy || selecting}
              onClick={() => void browse(entry.path)}
            >
              <FileIcon directory />
              <span>{entry.name || entry.path}</span>
              <Icon name="chevron" />
            </ActionButton>
          </li>
        ))}
        {!busy && !error && !entries.length && directory && (
          <li className="panel-empty">
            <EmptyState
              borderless
              title="没有子目录"
              description="这个文件夹没有子目录，可以直接选择。"
            />
          </li>
        )}
      </ul>
    </Modal>
  );
}
