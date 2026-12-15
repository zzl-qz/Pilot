import type { MemoryEntry, MemoryOverview, MemoryScope, MemoryTypeName } from "../../types/api.js";
import { useCallback, useEffect, useRef, useState } from "react";
import { TextInput } from "@astryxdesign/core/TextInput";
import { api } from "../../api.js";
import { errorInfo } from "../../lib/errors.js";
import { useStore } from "../../store.js";
import { ActionButton } from "../ui/ActionButton.js";
import { SelectField } from "../ui/SelectField.js";
import { SkeletonLines } from "../ui/Skeleton.js";

export const MEMORY_TYPE_LABELS: Record<MemoryTypeName, string> = {
  feedback: '协作偏好',
  project: '项目规范',
  user: '个人习惯',
  reference: '参考资料'
};

export function memoryTypeLabel(type: string): string {
  return (MEMORY_TYPE_LABELS as Record<string, string>)[type] || type;
}

const TYPE_OPTIONS: ReadonlyArray<{ value: MemoryTypeName; label: string }> = [
  { value: 'feedback', label: MEMORY_TYPE_LABELS.feedback },
  { value: 'project', label: MEMORY_TYPE_LABELS.project },
  { value: 'user', label: MEMORY_TYPE_LABELS.user },
  { value: 'reference', label: MEMORY_TYPE_LABELS.reference }
];

interface EditorState {
  editingSlug: string | null;
  scope: MemoryScope;
  type: MemoryTypeName;
  title: string;
  note: string;
  why: string;
}

function emptyEditor(scope: MemoryScope = 'project'): EditorState {
  return { editingSlug: null, scope, type: 'feedback', title: '', note: '', why: '' };
}

function splitNoteAndWhy(body: string): { note: string; why: string } {
  const marker = '\n\nWhy: ';
  const at = body.lastIndexOf(marker);
  if (at < 0) {
    return { note: body, why: '' };
  }
  return { note: body.slice(0, at), why: body.slice(at + marker.length).trim() };
}

export function MemorySettings() {
  const workspace = useStore(state => state.workspace);
  const [overview, setOverview] = useState<MemoryOverview | null>(null);
  const [loading, setLoading] = useState(true);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const [notice, setNotice] = useState('');
  const [editor, setEditor] = useState<EditorState | null>(null);
  const [editorFocusSeq, setEditorFocusSeq] = useState(0);
  const sequence = useRef(0);
  const editorFormRef = useRef<HTMLFormElement>(null);

  useEffect(() => {
    if (!editor || editorFocusSeq === 0) return;
    const raf = requestAnimationFrame(() => {
      const form = editorFormRef.current;
      if (!form) return;
      form.scrollIntoView?.({ behavior: 'smooth', block: 'nearest' });
      const primary = form.querySelector<HTMLElement>('#memory-editor-title')
        ?? form.querySelector<HTMLElement>('input:not([disabled]):not([aria-disabled="true"]), textarea:not([disabled])');
      primary?.focus({ preventScroll: true });
    });
    return () => cancelAnimationFrame(raf);
  }, [editor, editorFocusSeq]);

  const load = useCallback(async () => {
    const request = ++sequence.current;
    setLoading(true);
    setError('');
    try {
      const data = await api.memoryOverview(workspace || undefined);
      if (request === sequence.current) {
        setOverview(data);
        useStore.setState({ pendingMemoryDrafts: Array.isArray(data?.drafts) ? data.drafts.length : 0 });
      }
    } catch (failure) {
      if (request === sequence.current) {
        setError(errorInfo(failure).message || '读取记忆列表失败。');
      }
    } finally {
      if (request === sequence.current) {
        setLoading(false);
      }
    }
  }, [workspace]);

  useEffect(() => {
    void load();
    return () => { sequence.current++; };
  }, [load]);

  async function runAction(task: () => Promise<string | void>, successMessage: string) {
    if (busy) {
      return;
    }
    setBusy(true);
    setError('');
    setNotice('');
    try {
      const customMessage = await task();
      await load();
      setNotice(typeof customMessage === 'string' && customMessage ? customMessage : successMessage);
    } catch (failure) {
      setError(errorInfo(failure).message || '操作失败，请重试。');
    } finally {
      setBusy(false);
    }
  }

  async function submitEditor(event: React.FormEvent) {
    event.preventDefault();
    if (!editor || busy) {
      return;
    }
    const targetWorkspace = overview?.workspace || workspace || undefined;
    const payload = {
      workspace: targetWorkspace,
      scope: editor.scope,
      type: editor.type,
      title: editor.title.trim(),
      note: editor.note,
      why: editor.why.trim()
    };
    await runAction(async () => {
      if (editor.editingSlug) {
        await api.memoryUpdateEntry(editor.editingSlug, payload);
      } else {
        await api.memoryCreateEntry(payload);
      }
      setEditor(null);
    }, editor.editingSlug ? '记忆条目已更新并重建索引。' : '记忆条目已保存并重建索引。');
  }

  function startEdit(entry: MemoryEntry) {
    const parts = splitNoteAndWhy(entry.body || '');
    setError('');
    setNotice('');
    setEditor({
      editingSlug: entry.slug,
      scope: entry.scope,
      type: entry.type || 'feedback',
      title: entry.title || '',
      note: parts.note,
      why: parts.why
    });
    setEditorFocusSeq(n => n + 1);
  }

  function confirmDelete(entry: MemoryEntry) {
    useStore.getState().askConfirm({
      title: '删除记忆',
      message: `确定删除「${entry.title || entry.slug}」吗？删除后将从索引移除。`,
      confirmText: '删除',
      danger: true,
      onConfirm: () => {
        void runAction(
          () => api.memoryDeleteEntry(entry.slug, entry.scope, overview?.workspace || workspace || undefined).then(() => {}),
          '记忆条目已删除。'
        );
      }
    });
  }

  const activeWorkspace = overview?.workspace || workspace || undefined;
  let submitLabel = editor?.editingSlug ? '保存修改' : '保存记忆';
  if (busy) {
    submitLabel = '保存中…';
  }

  return <>
    <section className="settings-group">
      <div className="settings-group-heading settings-inline-actions">
        <div>
          <h3>外置记忆概览</h3>
          <p>候选区与正式记忆保存在 Pilot 数据目录，不会改动目标代码仓库；同仓库的多个 worktree 共享同一份项目记忆。</p>
        </div>
        <div className="settings-inline-actions">
          <ActionButton size="sm" variant="primary" label={editor ? '收起表单' : '新增记忆'} disabled={busy || loading}
            onClick={() => {
              if (editor) {
                setEditor(null);
              } else {
                setEditor(emptyEditor('project'));
                setEditorFocusSeq(n => n + 1);
              }
            }} />
        </div>
      </div>
      {overview && <p className="settings-status">
        项目根：{overview.projectRoot}（项目标识 <code>{overview.projectKey}</code>）· 数据目录：<code>{overview.storagePath}</code>
      </p>}
      <p className="settings-status">记忆仅作为线索参考；涉及代码路径或配置时，模型仍会先查证最新源码。</p>
      {loading && <SkeletonLines lines={3} compact label="正在读取记忆…" />}
      {error && <div className="settings-inline-actions">
        <p className="settings-status" role="alert">{error}</p>
        <ActionButton size="sm" variant="ghost" label="重试" onClick={() => void load()} />
      </div>}
      {notice && <p className="settings-status" role="status">{notice}</p>}

      {editor && <form ref={editorFormRef} className="mcp-add-form" onSubmit={submitEditor} onKeyDown={event => {
        if (event.key === 'Enter' && (event.nativeEvent.isComposing || event.keyCode === 229)) event.preventDefault();
      }}>
        <div className="settings-field-grid">
          <SelectField label="作用域" size="lg" value={editor.scope} disabled={Boolean(editor.editingSlug) || busy}
            onChange={event => setEditor(current => current && ({ ...current, scope: event.target.value as MemoryScope }))}>
            <option value="project">当前项目</option>
            <option value="user">个人全局</option>
          </SelectField>
          <SelectField label="类型" size="lg" value={editor.type} disabled={busy}
            onChange={event => setEditor(current => current && ({ ...current, type: event.target.value as MemoryTypeName }))}>
            {TYPE_OPTIONS.map(option => <option key={option.value} value={option.value}>{option.label}</option>)}
          </SelectField>
        </div>
        <TextInput id="memory-editor-title" label="标题（可选，80 字以内）" width="100%" value={editor.title} isDisabled={busy}
          onChange={title => setEditor(current => current && ({ ...current, title }))} />
        <label className="settings-native-field">记忆内容（必填）
          <textarea className="memory-textarea" required value={editor.note} disabled={busy}
            placeholder="例如：集成测试必须连接真实 SQLite，禁止用内存假库绕过迁移校验；时间请写绝对日期 YYYY-MM-DD"
            onChange={event => setEditor(current => current && ({ ...current, note: event.target.value }))} />
        </label>
        <TextInput label="适用原因（可选）" width="100%" value={editor.why} isDisabled={busy}
          onChange={why => setEditor(current => current && ({ ...current, why }))} />
        <div className="settings-form-actions">
          <ActionButton type="button" variant="ghost" label="取消" disabled={busy} onClick={() => setEditor(null)} />
          <ActionButton type="submit" variant="primary" label={submitLabel} loading={busy}
            disabled={!editor.note.trim()} />
        </div>
      </form>}
    </section>

    <section className="settings-group">
      <div className="settings-group-heading">
        <h3>待审候选区（{overview?.drafts.length ?? 0}）</h3>
        <p>对话中自动沉淀的候选条目不会立即生效，只有你点「采纳」后才会进入后续会话。</p>
      </div>
      {!loading && overview && overview.drafts.length === 0 && (
        <p className="panel-empty">暂无待审候选记忆。</p>
      )}
      {overview && overview.drafts.length > 0 && <ul className="mcp-server-list">
        {overview.drafts.map(draft => <li key={draft.id} className="mcp-server-item">
          <div className="mcp-server-head">
            <span className="mcp-server-name">{draft.title || draft.id}</span>
            <span className="mcp-source-tag">{memoryTypeLabel(draft.type)}</span>
            {draft.date && <span className="mcp-source-tag">{draft.date}</span>}
            <div className="mcp-server-actions">
              <ActionButton size="sm" variant="ghost" label="采纳到项目" disabled={busy}
                onClick={() => void runAction(
                  () => api.memoryApproveDraft(draft.id, { workspace: activeWorkspace, scope: 'project' }).then(() => {}),
                  '已采纳到项目记忆。'
                )} />
              <ActionButton size="sm" variant="ghost" label="采纳到全局" disabled={busy}
                onClick={() => void runAction(
                  () => api.memoryApproveDraft(draft.id, { workspace: activeWorkspace, scope: 'user' }).then(() => {}),
                  '已采纳到个人全局记忆。'
                )} />
              <ActionButton size="sm" variant="danger" className="settings-danger" label="丢弃" disabled={busy}
                onClick={() => void runAction(
                  () => api.memoryDiscardDraft(draft.id, activeWorkspace).then(() => {}),
                  '已丢弃该候选条目。'
                )} />
            </div>
          </div>
          <p className="memory-body-preview">{draft.note}</p>
          {draft.why && <p className="cap-reason">适用原因：{draft.why}</p>}
        </li>)}
      </ul>}
    </section>

    <EntryListSection title="当前项目记忆" description="只对该 Git 仓库（含 worktree）或当前目录生效，启动时注入索引。"
      entries={overview?.projectEntries || []} loading={loading} busy={busy} onEdit={startEdit} onDelete={confirmDelete} />

    <EntryListSection title="个人全局记忆" description="跨所有项目生效（个人习惯、协作偏好等）。"
      entries={overview?.userEntries || []} loading={loading} busy={busy} onEdit={startEdit} onDelete={confirmDelete} />
  </>;
}

function EntryListSection({ title, description, entries, loading, busy, onEdit, onDelete }: {
  title: string;
  description: string;
  entries: MemoryEntry[];
  loading: boolean;
  busy: boolean;
  onEdit: (entry: MemoryEntry) => void;
  onDelete: (entry: MemoryEntry) => void;
}) {
  return <section className="settings-group">
    <div className="settings-group-heading">
      <h3>{title}（{entries.length}）</h3>
      <p>{description}</p>
    </div>
    {!loading && entries.length === 0 && <p className="panel-empty">暂无条目。</p>}
    {entries.length > 0 && <ul className="mcp-server-list">
      {entries.map(entry => {
        const parts = splitNoteAndWhy(entry.body || '');
        return <li key={`${entry.scope}:${entry.slug}`} className="mcp-server-item">
          <div className="mcp-server-head">
            <span className="mcp-server-name">{entry.title || entry.slug}</span>
            <span className="mcp-source-tag">{memoryTypeLabel(entry.type)}</span>
            {entry.updated && <span className="mcp-source-tag">{entry.updated}</span>}
            <div className="mcp-server-actions">
              <ActionButton size="sm" variant="ghost" label="编辑" disabled={busy} onClick={() => onEdit(entry)} />
              <ActionButton size="sm" variant="danger" className="settings-danger" label="删除" disabled={busy}
                onClick={() => onDelete(entry)} />
            </div>
          </div>
          <p className="memory-body-preview">{parts.note}</p>
          {parts.why && <p className="cap-reason">适用原因：{parts.why}</p>}
        </li>;
      })}
    </ul>}
  </section>;
}
