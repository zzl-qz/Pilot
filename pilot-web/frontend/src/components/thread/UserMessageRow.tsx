import type { UserRow } from '../../types/thread.js';
import type { MessageAttachment } from '../../types/runtime.js';
import React, { useEffect, useRef, useState } from 'react';
import { Dialog } from '@astryxdesign/core/Dialog';
import { Spinner } from '@astryxdesign/core/Spinner';
import { useStore } from '../../store.js';
import { api, apiFetch } from '../../api.js';
import { writeClipboard } from '../../lib/clipboard.js';
import { errorInfo } from '../../lib/errors.js';
import { fetchMessageDraft } from '../../lib/queue.js';
import { messagePeek } from '../../lib/side-chat.js';
import { formatTime } from '../../thread-utils.js';
import { splitAttachmentMarkers, attachmentUrl, isImageAttachment, fileBadge, formatBytes } from '../../lib/attachments/attachments.js';
import { resolveMessageSlashCommand } from '../../lib/message-slash-command.js';
import type { QuickCommand } from '../../types/input.js';
import { StructuredDocumentView, isStructuredDocumentFormat } from '../files/StructuredDocumentView.jsx';
import { OfficePreview, resolveRichOfficeKind } from '../office/OfficePreview.js';
import { Icon } from '../Icon.jsx';
import { ActionButton, IconActionButton } from '../ui/index.js';

const PdfAttachmentPreview = React.lazy(() => import('../PdfAttachmentPreview.jsx'));

export function UserMessage({ row }: { row: UserRow }) {
  const text = row.text || '';
  const quickCommands = useStore((state) => state.quickCommands);
  const [open, setOpen] = useState(false);
  const articleRef = useRef<HTMLElement | null>(null);
  const [previewFile, setPreviewFile] = useState<MessageAttachment | null>(null);
  const parts = splitAttachmentMarkers(text);
  const peek = messagePeek(parts.body || text);
  const attachments = row.attachments || [];
  const images = attachments.filter(isImageAttachment);
  const files = [...(parts.files || []), ...attachments.filter((item) => !isImageAttachment(item))];
  const canPeek = peek.collapsed && !images.length && !files.length;
  // 展开长消息后点页面别处就收回去，和 Antigravity 一样不用再找收起按钮。
  useEffect(() => {
    if (!open) return;
    const onPointerDown = (event: PointerEvent) => {
      const target = event.target;
      if (target instanceof Node && articleRef.current?.contains(target)) return;
      setOpen(false);
    };
    document.addEventListener('pointerdown', onPointerDown);
    return () => document.removeEventListener('pointerdown', onPointerDown);
  }, [open]);
  const actions = row.steered ? null : (
    <div className="msg-actions">
      <IconActionButton
        className="message-action msg-copy-btn"
        size="sm"
        variant="ghost"
        label="复制消息"
        icon={<Icon name="copy" />}
        onClick={() => void copyUserMessage(parts.body || text)}
      />
      <IconActionButton
        className="message-action msg-edit-btn"
        size="sm"
        variant="ghost"
        label="编辑并重新发送"
        icon={<Icon name="edit" />}
        onClick={() => void beginEdit(row)}
      />
      {row.sequence != null && (
        <IconActionButton
          className="message-action msg-edit-btn"
          size="sm"
          variant="ghost"
          label="回退或另开分支"
          icon={<Icon name="branch" />}
          onClick={() => useStore.getState().openCheckpoint(row.sequence!)}
        />
      )}
    </div>
  );
  if (canPeek && !open) {
    return (
      <article ref={articleRef} className="msg msg-user" tabIndex={-1} data-row-key={row.key} data-nav-key={row.key} data-sequence={row.sequence ?? undefined}>
        <ActionButton
          variant="subtle"
          size="md"
          className="msg-peek"
          aria-expanded={false}
          title="展开这条消息"
          label={`展开消息：${peek.preview}`}
          onClick={() => setOpen(true)}
        >
          <span className="msg-peek-inner">
            <span className="msg-peek-grip" aria-hidden="true">
              <svg width="14" height="14" viewBox="0 0 16 16" aria-hidden="true"><path d="M3 6.5h10M3 9.5h10" stroke="currentColor" strokeWidth="1.4" strokeLinecap="round" /></svg>
            </span>
            <span className="msg-peek-text"><MessageSlashText text={peek.preview} commands={quickCommands} /></span>
          </span>
        </ActionButton>
        {actions}
        <MessageTime at={row.at} />
      </article>
    );
  }
  return (
    <>
      <article ref={articleRef} className="msg msg-user" tabIndex={-1} data-row-key={row.key} data-nav-key={row.key} data-sequence={row.sequence ?? undefined}>
        {images.length > 0 && (
          <div className={`msg-user-media bubble-images${images.length === 1 ? ' is-single' : ' is-multi'}`}>
            {images.map((image, index) => (
              <ImageThumb key={`${index}-${image.url || image.path || image.name || 'img'}`} image={image} onPreview={setPreviewFile} />
            ))}
          </div>
        )}
        {(parts.body || files.length > 0) && (
          <div className="bubble">
            <div className="bubble-flow">{renderMessageBody(parts.body, files, setPreviewFile, quickCommands)}</div>
          </div>
        )}
        {canPeek && (
          <ActionButton variant="ghost" size="xs" className="msg-peek-fold" label="收起" onClick={() => setOpen(false)} />
        )}
        {actions}
        <MessageTime at={row.at} />
      </article>
      {previewFile && <AttachmentPreview file={previewFile} onClose={() => setPreviewFile(null)} />}
    </>
  );
}

function MessageTime({ at }: { at?: number }) {
  const label = formatTime(at);
  if (!label) return null;
  return (
    <time className="msg-time tabular-nums" dateTime={new Date(Number(at)).toISOString()} title={new Date(Number(at)).toLocaleString('zh-CN')}>
      {label}
    </time>
  );
}

async function copyUserMessage(content: string) {
  const clean = String(content || '').trim();
  if (!clean) {
    useStore.getState().showNotice('这条消息没有可复制的文字。');
    return;
  }
  const ok = await writeClipboard(clean);
  useStore.getState().showNotice(ok ? '已复制消息内容' : '复制失败，请手动选中文本复制。');
}

async function beginEdit(row: UserRow, forceReplace = false) {
  const state = useStore.getState();
  if (state.running) {
    state.showNotice('当前任务正在运行，请先停止后再编辑历史消息。', {
      label: '停止当前任务',
      onAction: () => void useStore.getState().cancelRun()
    });
    return;
  }
  const composerApi = state.composerApi;
  if (!composerApi) return;
  if (!forceReplace && (composerApi.getText().trim() || composerApi.attachmentIds?.().length)) {
    state.showNotice('输入框还有未发送的草稿，可先处理或直接替换为这条历史消息。', {
      label: '覆盖并编辑',
      onAction: () => { void beginEdit(row, true); }
    });
    composerApi.focus();
    return;
  }
  const sessionId = state.sessionId;
  const epoch = state.sessionEpoch;
  const spoken = splitAttachmentMarkers(row.text || '');
  const hasMedia = Boolean(row.attachments?.length || spoken.files.length);
  let draftText = spoken.body;
  let draftFiles: import('../../types/input.js').DraftAttachment[] = [];
  let failedNames: string[] = [];
  if (hasMedia && sessionId) {
    try {
      const fetched = await fetchMessageDraft(
        sessionId,
        { text: row.text, attachments: row.attachments },
        { allowPartial: true, idPrefix: 'edit' }
      );
      draftText = fetched.text;
      draftFiles = fetched.files;
      failedNames = fetched.failedNames;
    } catch (error) {
      useStore.getState().showNotice('读取原消息附件失败：' + errorInfo(error).message);
      return;
    }
    const latest = useStore.getState();
    if (latest.sessionId !== sessionId || latest.sessionEpoch !== epoch) return;
  }
  const activeComposer = useStore.getState().composerApi;
  if (!activeComposer) return;
  if (activeComposer.hydrateMessageDraft) {
    activeComposer.hydrateMessageDraft({ text: draftText, attachments: draftFiles, merge: false });
  } else {
    activeComposer.setText(draftText);
    if (draftFiles.length) activeComposer.insertAttachments?.(draftFiles);
    activeComposer.focus();
  }
  useStore.setState((draft) => { draft._editTarget = row.sequence ?? null; });
  if (failedNames.length > 0) {
    useStore.getState().showNotice(`已加载原消息，但有 ${failedNames.length} 个旧附件未能读取：${failedNames.join('、')}`);
  } else if (draftFiles.length > 0) {
    useStore.getState().showNotice(`已将原消息与 ${draftFiles.length} 个附件放回输入框，改完后发送将重新执行。`);
  }
}

function renderMessageBody(
  body: string,
  files: MessageAttachment[] = [],
  onPreview?: (file: MessageAttachment) => void,
  commands: readonly QuickCommand[] = []
) {
  return (
    <>
      {body && <MessageSlashText text={body} commands={commands} />}
      {files.map((file, index) => <FileCard key={index} file={file} onPreview={onPreview} />)}
    </>
  );
}

/** 消息里保留输入框同款的斜杠技能/指令芯片，后续文字照常显示。 */
function MessageSlashText({ text, commands }: { text: string; commands: readonly QuickCommand[] }) {
  const lead = resolveMessageSlashCommand(text, commands);
  if (!lead) return <span>{text}</span>;
  return (
    <>
      <span
        className={`msg-slash-chip is-${lead.kind}`}
        title={lead.summary ? `${lead.command} · ${lead.summary}` : lead.command}
      >
        <span className="chip-cmd">{lead.command}</span>
        {lead.label && <span className="chip-name">{lead.label}</span>}
      </span>
      {lead.rest && <span>{lead.rest}</span>}
    </>
  );
}

function ImageThumb({ image, onPreview }: { image: MessageAttachment; onPreview?: (image: MessageAttachment) => void }) {
  const sessionId = useStore((state) => state.sessionId);
  const [broken, setBroken] = useState(false);
  const name = image.name || '图片';
  if (broken) {
    return <span className="bubble-image is-broken" role="img" aria-label={`${name} 加载失败`}>图片加载失败</span>;
  }
  return (
    <span className="bubble-image">
      <ActionButton
        variant="ghost"
        size="sm"
        className="bubble-image-action"
        title={`${name}（点击查看大图）`}
        aria-label={`预览图片 ${name}`}
        onClick={(event) => {
          event.currentTarget.focus({ preventScroll: true });
          onPreview?.(image);
        }}
      >
        <img src={attachmentUrl(sessionId, image)} alt={name} loading="lazy" onError={() => setBroken(true)} />
      </ActionButton>
    </span>
  );
}

function FileCard({ file, onPreview }: { file: MessageAttachment; onPreview?: (file: MessageAttachment) => void }) {
  const sessionId = useStore((state) => state.sessionId);
  const url = attachmentUrl(sessionId, file);
  const badge = fileBadge(file.name, file.mimeType);
  if (!url) {
    return (
      <span className="file-card" title={file.name}>
        <span className={`file-card-badge ft-${badge.tone}`}>{badge.label}</span>
        <span className="file-card-name">{file.name || file.id}</span>
        <span className="file-card-meta">附件</span>
      </span>
    );
  }
  return (
    <span className="file-card" title={file.name || file.id}>
      <span className={`file-card-badge ft-${badge.tone}`}>{badge.label}</span>
      <span className="file-card-name">{file.name || file.id}</span>
      <span className="file-card-meta tabular-nums">{formatBytes(file.size)}</span>
      <ActionButton
        variant="ghost"
        size="xs"
        className="file-card-action"
        aria-label={`预览附件 ${file.name || file.id}`}
        title="预览附件"
        onClick={(event) => {
          event.currentTarget.focus({ preventScroll: true });
          onPreview?.(file);
        }}
      >
        查看
      </ActionButton>
      <a className="file-card-action" href={url} title="下载附件" aria-label={`下载附件 ${file.name || file.id}`} download={file.name || undefined}>下载</a>
    </span>
  );
}

function AttachmentPreview({ file, onClose }: { file: MessageAttachment; onClose: () => void }) {
  const sessionId = useStore((state) => state.sessionId);
  const [text, setText] = useState('');
  const [blobUrl, setBlobUrl] = useState('');
  const [officeFallback, setOfficeFallback] = useState(false);
  const [pdfData, setPdfData] = useState<ArrayBuffer | null>(null);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState('');
  const supportsDialog = typeof HTMLDialogElement !== 'undefined'
    && typeof HTMLDialogElement.prototype?.showModal === 'function';
  const previousFocusRef = useRef<HTMLElement | null>(
    typeof document !== 'undefined' && document.activeElement instanceof HTMLElement ? document.activeElement : null
  );
  useEffect(() => {
    if (supportsDialog) return;
    const prev = previousFocusRef.current;
    return () => {
      if (prev && prev.isConnected) prev.focus({ preventScroll: true });
    };
  }, [supportsDialog]);
  const name = file.name || '附件';
  const ext = name.split('.').pop()?.toLowerCase() || '';
  const officeKind = resolveRichOfficeKind(name);
  const textual = ['txt', 'md', 'json', 'csv', 'xml', 'yaml', 'yml', 'log', 'js', 'ts', 'tsx', 'css', 'html', 'svg', 'java', 'py', 'sh', 'sql'].includes(ext);
  const image = isImageAttachment(file);
  const url = attachmentUrl(sessionId, file);
  const directOffice = Boolean(officeKind && url);

  useEffect(() => {
    let alive = true;
    let currentUrl = '';
    const controller = new AbortController();
    setLoading(!directOffice);
    setError('');
    setText('');
    setBlobUrl('');
    setPdfData(null);
    setOfficeFallback(false);
    if (directOffice) {
      // 富预览直接拉取附件原始二进制；纯文本只在降级时兜底，取不到也不影响主路径。
      if (sessionId) {
        const storedName = String(file.path || '').split(/[\\/]/).pop() || '';
        if (storedName) {
          void api.attachmentPreviewText(sessionId, storedName, controller.signal)
            .then((result) => { if (alive && result?.text) setText(result.text); })
            .catch(() => {
              if (alive && !controller.signal.aborted) setText('');
            });
        }
      }
      return () => { alive = false; controller.abort(); };
    }
    void (async () => {
      try {
        if (officeKind && sessionId) {
          const storedName = String(file.path || '').split(/[\\/]/).pop() || '';
          const result = await api.attachmentPreviewText(sessionId, storedName, controller.signal);
          if (!result || !alive) throw new Error('附件内容为空或无法读取');
          setOfficeFallback(true);
          setText(result.text || '（没有可读文本内容）');
        } else if (image || ext === 'pdf' || textual) {
          const response = await apiFetch(url, { signal: controller.signal });
          if (!response.ok) throw new Error(`读取附件失败（HTTP ${response.status}）`);
          const blob = await response.blob();
          if (!alive) return;
          if (ext === 'pdf') setPdfData(await blob.arrayBuffer());
          else if (image) { currentUrl = URL.createObjectURL(blob); setBlobUrl(currentUrl); }
          else setText((await blob.text()).slice(0, 250000));
        } else {
          setError('此格式暂不支持应用内预览，请下载后使用本机应用打开。');
        }
      } catch (failure) {
        if (alive && !controller.signal.aborted) setError(errorInfo(failure).message || '预览失败，请下载附件后重试。');
      } finally { if (alive) setLoading(false); }
    })();
    return () => { alive = false; controller.abort(); if (currentUrl) URL.revokeObjectURL(currentUrl); };
  }, [file, sessionId, url, ext, officeKind, directOffice, textual, image]);

  const renderPreviewContent = () => {
    if (directOffice && officeKind) {
      return <OfficePreview kind={officeKind} rawUrl={url} fileName={name} fallbackText={text} embedded />;
    }
    if (loading) return <p role="status"><Spinner size="sm" shade="subtle" aria-hidden="true" />正在读取附件…</p>;
    if (error) return <p role="alert">{error}</p>;
    if (blobUrl && image) return <img src={blobUrl} alt={name} />;
    if (pdfData) {
      return (
        <React.Suspense fallback={<p role="status">正在加载 PDF 阅读器…</p>}>
          <PdfAttachmentPreview data={pdfData} name={name} />
        </React.Suspense>
      );
    }
    if (isStructuredDocumentFormat(name)) return <StructuredDocumentView text={text} filename={name} />;
    return <pre tabIndex={0}>{text}</pre>;
  };

  const preview = (
    <section
      className="attachment-preview conversation-attachment-preview"
      onKeyDown={(event) => {
        if (event.key !== 'Escape' || event.nativeEvent.isComposing || event.keyCode === 229) return;
        event.stopPropagation();
        if (!supportsDialog) {
          event.preventDefault();
          onClose();
        }
      }}
    >
      <header>
        <strong title={name}>{name}</strong>
        <div>
          {url && <a className="btn" href={url} download={name}>下载</a>}
          <IconActionButton variant="ghost" size="sm" label="关闭预览" icon={<Icon name="close" />} onClick={onClose} />
        </div>
      </header>
      <div className={`attachment-preview-content${pdfData ? ' is-pdf' : ''}${directOffice ? ' is-office' : ''}`} aria-busy={!directOffice && loading}>
        {renderPreviewContent()}
      </div>
      {!directOffice && officeKind && officeFallback && <footer role="status">这里只展示可提取文本，不还原 Office 版式；完整文件可用右上角下载。</footer>}
    </section>
  );
  if (!supportsDialog) {
    return (
      <div
        className="conversation-attachment-dialog is-inline-fallback"
        role="region"
        aria-label={`附件预览：${name}`}
        onKeyDown={(event) => {
          if (event.key !== 'Escape' || event.nativeEvent.isComposing || event.keyCode === 229) return;
          event.preventDefault();
          event.stopPropagation();
          onClose();
        }}
      >
        {preview}
      </div>
    );
  }
  return (
    <Dialog
      isOpen
      padding={0}
      width="min(1000px, calc(100vw - 24px))"
      maxHeight="calc(100dvh - 24px)"
      aria-label={`附件预览：${name}`}
      className="conversation-attachment-dialog"
      onOpenChange={(isOpen) => { if (!isOpen) onClose(); }}
    >
      {preview}
    </Dialog>
  );
}
