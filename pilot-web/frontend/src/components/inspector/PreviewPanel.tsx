import { statusLetter } from './diff-format.js';
import type { ChangeFile } from '../../types/core.js';
import { useCallback, useEffect, useLayoutEffect, useMemo, useRef, useState } from 'react';
import { DropdownMenu } from '@astryxdesign/core/DropdownMenu';
import { ApiError, api } from '../../api.js';
import { useStore } from '../../store.js';
import { formatBytes } from '../../lib/attachments/attachments.js';
import { writeClipboard } from '../../lib/clipboard.js';
import { detectCodeLanguage, tokenizeCodeLines } from '../../lib/code-highlight.js';
import { sortChangeFiles, splitPath, statusKind } from '../../lib/changes.js';
import { errorInfo } from '../../lib/errors.js';
import { shortcut } from '../../lib/interaction.js';
import { supportsAnchoredLayers } from '../../lib/theme.js';
import { MarkdownBody } from '../MarkdownBody.jsx';
import { SandboxFrame } from '../SandboxFrame.jsx';
import { StructuredDocumentView } from '../files/StructuredDocumentView.jsx';
import { ActionButton } from '../ui/ActionButton.js';
import { EmptyState } from '../ui/EmptyState.js';
import { IconActionButton } from '../ui/IconActionButton.js';
import { StatusPill } from '../ui/StatusPill.js';
import { ImageFileViewer, MediaFileViewer, previewRawUrl } from './UniversalPreview.jsx';
import { OfficePreview, PdfPreview } from './PreviewMedia.jsx';
import './inspector.css';

/* ---------- 通用文件预览与轻编辑面板 ---------- */

const KIND_LABELS: Record<string, string> = {
  image: '图片', pdf: 'PDF', audio: '音频', video: '视频',
  docx: 'Word', xlsx: 'Excel', pptx: 'PPT', archive: '压缩包'
};

export function PreviewPanel() {
  const sessionId = useStore((state) => state.sessionId);
  const workspace = useStore((state) => state.workspace);
  const path = useStore((state) => state.ui.previewPath);
  const wantEdit = useStore((state) => Boolean(state.ui.previewEdit));
  const data = useStore((state) => state._previewData);
  const loading = useStore((state) => state._previewLoading);
  const line = useStore((state) => state._previewLine);
  const request = useStore((state) => state._previewRequest);
  const report = useStore((state) => state.changeReport);
  const [wrap, setWrap] = useState(false);
  const [opening, setOpening] = useState(false);
  const [editing, setEditing] = useState(false);
  const [draft, setDraft] = useState('');
  const [saving, setSaving] = useState(false);
  const [saveError, setSaveError] = useState('');
  const [conflict, setConflict] = useState(false);
  const [htmlView, setHtmlView] = useState<'preview' | 'source'>('preview');
  const [moreOpen, setMoreOpen] = useState(false);
  const anchored = supportsAnchoredLayers();

  const changed = useMemo(() => sortChangeFiles<ChangeFile>(Array.isArray(report?.files) ? report.files : []).slice(0, 12), [report]);
  const activePath = data?.path || path;
  const kind = data?.kind || (data?.binary ? 'binary' : 'text');
  const isMarkdown = kind === 'text' && /\.(md|markdown|mdx)$/i.test(activePath || '');
  const isTabular = kind === 'text' && /\.(csv|tsv)$/i.test(activePath || '');
  const isHtml = kind === 'text' && /\.(html?|xhtml)$/i.test(activePath || '');
  const codeLang = useMemo(() => (kind === 'text' && !isMarkdown && !isTabular ? detectCodeLanguage(activePath || '') : null), [kind, isMarkdown, isTabular, activePath]);
  const content = data?.content || '';
  const canEdit = Boolean(data && kind === 'text' && !data.binary && !data.truncated && activePath && (sessionId || workspace));
  const dirty = editing && draft !== content;
  const lines = useMemo(() => (content ? content.split(/\r\n|\r|\n/) : []), [content]);
  const highlightLang = lines.length <= 2500 ? codeLang : null;
  const tokenizedLines = useMemo(() => (highlightLang ? tokenizeCodeLines(lines, highlightLang) : null), [lines, highlightLang]);
  const target = line && line <= lines.length ? line : null;
  const source = useRef<HTMLPreElement>(null);
  const highlighted = useRef<HTMLSpanElement>(null);

  // 切换文件或刷新预览时退出编辑态；带行号跳转的 HTML 默认先落源码定位。
  useEffect(() => {
    setEditing(false);
    setSaveError('');
    setConflict(false);
    setHtmlView(line ? 'source' : 'preview');
  }, [activePath, request, line]);

  // 支持从变更面板一键跳入编辑：文件加载完成后进入编辑并清除一次性标记。
  useEffect(() => {
    if (wantEdit && canEdit && !loading) {
      setDraft(content);
      setSaveError('');
      setConflict(false);
      setEditing(true);
      useStore.getState().setUi({ previewEdit: false });
    }
  }, [wantEdit, canEdit, loading, content]);

  useLayoutEffect(() => {
    const row = highlighted.current;
    const pane = source.current;
    if (!row || !pane) return;
    const rowOffset = row.getBoundingClientRect().top - pane.getBoundingClientRect().top;
    pane.scrollTop += rowOffset - pane.clientHeight / 3;
  }, [loading, request, target, wrap]);

  const rawUrl = activePath && (sessionId || workspace) ? previewRawUrl(sessionId, workspace, activePath, false) : '';
  const downloadUrl = activePath && (sessionId || workspace) ? previewRawUrl(sessionId, workspace, activePath, true) : '';

  const triggerDownload = () => {
    if (!downloadUrl) return;
    const anchor = document.createElement('a');
    anchor.href = downloadUrl;
    anchor.download = splitPath(activePath || '').name || 'download';
    document.body.append(anchor);
    anchor.click();
    anchor.remove();
  };

  const copy = async () => {
    const textToCopy = editing ? draft : content;
    if (!textToCopy) return;
    try {
      if (!await writeClipboard(textToCopy)) throw new Error('clipboard unavailable');
      useStore.getState().showNotice('已复制文件内容');
    } catch {
      useStore.getState().showNotice('复制失败，请手动选择内容');
    }
  };

  const openNative = async (mode: 'open' | 'reveal') => {
    if (!activePath || opening || (!sessionId && !workspace)) return;
    setOpening(true);
    try {
      const result = await api.openFileNative(sessionId, workspace, activePath, mode);
      if (!result) useStore.getState().showNotice('服务端未返回打开结果');
      else useStore.getState().showNotice(result.ok ? result.message : [result.message, result.alternative].filter(Boolean).join(' '));
    } catch (failure) {
      useStore.getState().showNotice(errorInfo(failure).message || '调用系统应用失败');
    } finally {
      setOpening(false);
    }
  };

  const startEdit = () => {
    if (!canEdit) return;
    setDraft(content);
    setSaveError('');
    setConflict(false);
    setEditing(true);
  };

  const cancelEdit = () => {
    setEditing(false);
    setDraft(content);
    setSaveError('');
    setConflict(false);
  };

  const saveEdit = useCallback(async () => {
    if (!canEdit || !activePath || saving) return;
    setSaving(true);
    setSaveError('');
    setConflict(false);
    try {
      const res = await api.saveFile(sessionId, workspace, activePath, draft, data?.sha256);
      if (!res) throw new Error('服务端未返回保存结果');
      useStore.setState((state) => {
        if (state._previewData && state._previewData.path === activePath) {
          state._previewData = { ...state._previewData, content: draft, size: res.size, sha256: res.sha256 };
        }
      });
      setEditing(false);
      useStore.getState().showNotice(`已保存 ${activePath}`);
      if (sessionId) void useStore.getState().loadChanges();
    } catch (failure) {
      const isConflict = failure instanceof ApiError && failure.status === 409;
      setConflict(isConflict);
      setSaveError(errorInfo(failure).message || '保存失败，请稍后重试');
    } finally {
      setSaving(false);
    }
  }, [canEdit, activePath, saving, sessionId, workspace, draft, data?.sha256]);

  function renderCodeLines(withSourceClass: boolean) {
    const preClass = `preview-body${wrap ? '' : ' is-nowrap'}${withSourceClass ? ' preview-source' : ''}`;
    return (
      <pre ref={source} id="preview-body" className={preClass}>
        {lines.map((text, index) => {
          const number = index + 1;
          const selected = number === target;
          const tokens = tokenizedLines ? tokenizedLines[index] : null;
          return (
            <span key={number} ref={selected ? highlighted : undefined} data-line={number}
              aria-current={selected ? 'location' : undefined} className="preview-source-line">
              {tokens
                ? tokens.map((tok, i) => tok.kind === 'plain' ? tok.text : <span key={i} className={`tok-${tok.kind}`}>{tok.text}</span>)
                : (text || '\u200b')}
              {tokens && !text ? '\u200b' : null}
            </span>
          );
        })}
        {data?.truncated && '\n…（内容过长，已截断）'}
      </pre>
    );
  }

  function renderContent() {
    if (!data || loading) return null;
    if (editing && canEdit) {
      return (
        <div className="preview-editor-wrap">
          {saveError && (
            <div className="preview-editor-alert" role="alert">
              <span>{saveError}</span>
              {conflict && (
                <ActionButton
                  size="sm"
                  variant="ghost"
                  label="重新加载最新"
                  onClick={() => {
                    setEditing(false);
                    setConflict(false);
                    setSaveError('');
                    void useStore.getState().openPreview(activePath);
                  }}
                />
              )}
            </div>
          )}
          <textarea
            id="preview-editor"
            className={`preview-editor${wrap ? '' : ' is-nowrap'}`}
            aria-label={`编辑 ${activePath}`}
            spellCheck={false}
            disabled={saving}
            value={draft}
            onChange={(event) => setDraft(event.target.value)}
            onKeyDown={(event) => {
              if (event.nativeEvent?.isComposing || event.keyCode === 229) return;
              if ((event.metaKey || event.ctrlKey) && event.key.toLowerCase() === 's') {
                event.preventDefault();
                void saveEdit();
              } else if (event.key === 'Escape' && !dirty) {
                event.preventDefault();
                cancelEdit();
              }
            }}
          />
        </div>
      );
    }
    if (kind === 'image' && rawUrl) return <ImageFileViewer url={rawUrl} name={activePath} />;
    if (kind === 'pdf' && rawUrl) return <PdfPreview url={rawUrl} name={activePath} />;
    if ((kind === 'audio' || kind === 'video') && rawUrl) return <MediaFileViewer kind={kind} url={rawUrl} mimeType={data.mimeType} />;
    if ((kind === 'docx' || kind === 'xlsx' || kind === 'pptx' || kind === 'archive') && data.structured) return <OfficePreview structured={data.structured} />;
    if (data.binary || kind === 'binary') {
      return (
        <div className="upv-binary-card">
          <EmptyState
            borderless
            title="通用二进制文件"
            description={`该文件为通用二进制格式（${formatBytes(data.size, '0 B')}），可直接交给本机默认软件打开或下载查看。`}
          />
          <div className="upv-binary-actions">
            <ActionButton size="sm" variant="secondary" label="系统默认应用打开" disabled={opening} onClick={() => void openNative('open')} />
            <ActionButton size="sm" variant="ghost" label="在文件夹中显示" disabled={opening} onClick={() => void openNative('reveal')} />
            {downloadUrl && <a className="btn" href={downloadUrl} download>下载文件</a>}
          </div>
        </div>
      );
    }
    if (isHtml && content && htmlView === 'preview') {
      const fileName = splitPath(activePath).name || 'preview.html';
      return (
        <SandboxFrame
          source={content}
          title={fileName}
          fileName={fileName}
          mode="fill"
          showToolbar={false}
          onShowSource={() => setHtmlView('source')}
        />
      );
    }
    if (line && content) return renderCodeLines(true);
    const text = data.truncated ? `${content}\n\n…（内容过长，已截断）` : (content || '（空文件）');
    if (isMarkdown) return <div className="bubble preview-markdown"><MarkdownBody text={text} /></div>;
    if (isTabular) return <StructuredDocumentView text={content} filename={activePath} />;
    if (content) return renderCodeLines(false);
    return <pre id="preview-body" className={`preview-body${wrap ? '' : ' is-nowrap'}`}>{text}</pre>;
  }

  const canRichPreview = Boolean(data && (!data.binary || kind !== 'binary'));
  return (
    <div id="panel-preview" className={`panel${canRichPreview ? ' has-content' : ''}`}>
      <div className="panel-toolbar">
        <input
          id="preview-path"
          className="preview-path"
          value={path}
          placeholder="文件路径"
          aria-label="预览文件路径"
          onChange={(event) => useStore.getState().setUi({ previewPath: event.target.value })}
          onKeyDown={(event) => {
            if (event.nativeEvent?.isComposing || event.keyCode === 229) return;
            if (event.key === 'Enter') {
              event.preventDefault();
              useStore.getState().openPreview(path);
            }
          }}
        />
        <ActionButton id="preview-refresh" size="xs" variant="secondary" label="打开" disabled={!path.trim()} onClick={() => useStore.getState().openPreview(path)} />
        {canEdit && !editing && (
          <ActionButton id="preview-edit" size="xs" variant="ghost" label="编辑" title="直接微调当前文本文件" onClick={startEdit} />
        )}
        {editing && (
          <>
            <ActionButton
              id="preview-save"
              size="xs"
              variant="primary"
              label={saving ? '保存中…' : '保存'}
              title={`保存修改 (${shortcut('S')})`}
              isLoading={saving}
              disabled={saving || !dirty}
              onClick={() => void saveEdit()}
            />
            <ActionButton size="xs" variant="ghost" label="取消" disabled={saving} onClick={cancelEdit} />
          </>
        )}
        {isHtml && content && !editing && (
          <>
            <ActionButton
              size="xs"
              variant={htmlView === 'preview' ? 'secondary' : 'ghost'}
              label={htmlView === 'preview' ? '查看源码' : '交互视图'}
              title="切换安全沙箱交互预览与 HTML 源码"
              onClick={() => setHtmlView((current) => (current === 'preview' ? 'source' : 'preview'))}
            />
            <ActionButton
              size="xs"
              variant="ghost"
              label="全屏"
              title="在全屏弹层中预览当前 HTML"
              onClick={() => {
                const fileName = splitPath(activePath).name || 'preview.html';
                useStore.getState().setUi({ sandboxModal: { source: content, title: fileName, fileName } });
              }}
            />
          </>
        )}
        {kind === 'text' && (!isHtml || htmlView === 'source' || editing) && (
          <ActionButton
            size="xs"
            variant={wrap ? 'secondary' : 'ghost'}
            className={`preview-wrap${wrap ? ' is-on' : ''}`}
            label="换行"
            title="长行是否自动换行"
            aria-pressed={wrap}
            onClick={() => setWrap((value) => !value)}
          />
        )}
        {kind === 'text' && (
          <ActionButton size="xs" variant="ghost" label="复制" disabled={!content && !draft} onClick={copy} />
        )}
        {activePath && !editing && (
          <div className="preview-more-menu" data-workbench-menu-open={moreOpen || undefined}>
            <DropdownMenu
              placement="below"
              alignment="end"
              menuWidth={168}
              presentation={anchored ? 'popover' : 'bottom-sheet'}
              isMenuOpen={moreOpen}
              onOpenChange={setMoreOpen}
              renderTrigger={(props) => (
                <IconActionButton
                  {...props}
                  size="xs"
                  variant="ghost"
                  label="更多预览操作"
                  title="系统打开、定位或下载"
                  disabled={opening}
                  icon={(
                    <svg viewBox="0 0 16 16" aria-hidden="true">
                      <circle cx="3.5" cy="8" r="1.2" fill="currentColor" />
                      <circle cx="8" cy="8" r="1.2" fill="currentColor" />
                      <circle cx="12.5" cy="8" r="1.2" fill="currentColor" />
                    </svg>
                  )}
                />
              )}
              items={[
                { id: 'open-native', label: '用系统默认应用打开', isDisabled: opening, onClick: () => void openNative('open') },
                { id: 'reveal-native', label: '在文件夹中显示', isDisabled: opening, onClick: () => void openNative('reveal') },
                ...(downloadUrl ? [{ id: 'download-file', label: '下载原文件', onClick: triggerDownload }] : [])
              ]}
            />
          </div>
        )}
      </div>
      {data && (
        <div className="preview-meta">
          <span className="preview-meta-path" title={activePath}>{activePath}</span>
          {kind === 'text' && <span className="preview-meta-item">{lines.length} 行</span>}
          <span className="preview-meta-item">{formatBytes(data.size, '0 B')}</span>
          {KIND_LABELS[kind] && <StatusPill size="sm" className="preview-meta-tag">{KIND_LABELS[kind]}</StatusPill>}
          {codeLang && !isHtml && <StatusPill size="sm" mono className="preview-meta-tag">{codeLang.toUpperCase()}</StatusPill>}
          {isHtml && <StatusPill size="sm" tone="info" className="preview-meta-tag">HTML 沙箱</StatusPill>}
          {isMarkdown && <StatusPill size="sm" className="preview-meta-tag">Markdown</StatusPill>}
          {editing && <StatusPill size="sm" tone={dirty ? 'warn' : 'info'} className="preview-meta-tag">{dirty ? '编辑中 · 未保存' : '编辑模式'}</StatusPill>}
          {data.truncated && <StatusPill size="sm" tone="warn" className="preview-meta-tag">已截断</StatusPill>}
          {line && kind === 'text' && !editing && (
            <StatusPill size="sm" mono tone={target ? 'info' : 'warn'} className="preview-meta-tag">
              {target ? `第 ${target} 行` : `第 ${line} 行不在预览范围内`}
            </StatusPill>
          )}
        </div>
      )}
      {loading && <p className="panel-empty">读取中…</p>}
      {renderContent()}
      {!loading && !data && (
        <div className="preview-empty">
          <EmptyState
            borderless
            title="选择文件预览"
            description="支持直接预览代码、Markdown、图片、PDF、音视频、Word/Excel/PPT 与压缩包；选一个文件或输入路径即可查看。"
          />
          {changed.length > 0 && (
            <ul className="preview-suggest">
              {changed.map((file) => (
                <li key={file.path}>
                  <ActionButton
                    variant="ghost"
                    size="sm"
                    className="preview-suggest-btn"
                    label={file.path}
                    title={file.path}
                    onClick={() => useStore.getState().openPreview(file.path)}
                  >
                    <span className={`change-status is-${statusKind(file.status)}`}>{statusLetter(file.status)}</span>
                    <span className="preview-suggest-name">{splitPath(file.path).name}</span>
                    <span className="preview-suggest-dir">{splitPath(file.path).dir}</span>
                  </ActionButton>
                </li>
              ))}
            </ul>
          )}
        </div>
      )}
    </div>
  );
}
