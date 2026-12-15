import { useCallback, useEffect, useMemo, useState } from 'react';
import { api } from '../../api.js';
import { resolveMarkdownRelativePath } from '../../lib/content/gfm-html.js';
import { useIdeStore, type IdeTab } from '../../lib/ide/ide-store.js';
import { useStore } from '../../store.js';
import { MarkdownBody } from '../MarkdownBody.jsx';
import { SandboxFrame, detectSandboxSourceIssue } from '../SandboxFrame.js';
import { NotebookViewer } from '../files/NotebookViewer.js';
import { StructuredDocumentView } from '../files/StructuredDocumentView.jsx';
import { PdfPreview } from '../files/PdfPreview.js';
import { OfficePreview } from '../office/OfficePreview.js';
import { ImageFileViewer, MediaFileViewer } from '../inspector/UniversalPreview.jsx';
import { ActionButton, EmptyState } from '../ui/index.js';
import { IdeFontViewer, IdeHexViewer, IdeJsonTreeViewer, IdeLargeFileViewer } from './IdeBinaryAndDataViewers.js';
import { ensureSvgXmlns, extractSvgMeta, type IdeFileDescriptor } from './ide-file-types.js';

function SvgLivePreview({
  content,
  path,
  onSwitchToCode,
  onMetaText
}: {
  content: string;
  path: string;
  onSwitchToCode: () => void;
  onMetaText?: (text: string) => void;
}) {
  const issue = useMemo(() => detectSandboxSourceIssue(content, true), [content]);
  const svgMeta = useMemo(() => extractSvgMeta(content), [content]);
  const [blobUrl, setBlobUrl] = useState<string | null>(null);

  useEffect(() => {
    if (issue || !content.trim() || typeof URL === 'undefined' || typeof Blob === 'undefined') {
      setBlobUrl(null);
      return;
    }
    const normalized = ensureSvgXmlns(content);
    const url = URL.createObjectURL(new Blob([normalized], { type: 'image/svg+xml;charset=utf-8' }));
    setBlobUrl(url);
    return () => { URL.revokeObjectURL(url); };
  }, [content, issue]);

  const badge = svgMeta.viewBox
    ? `viewBox ${svgMeta.viewBox}`
    : (svgMeta.width && svgMeta.height ? `${svgMeta.width} × ${svgMeta.height}` : undefined);

  if (issue) {
    return (
      <div className="ide-viewer-col">
        <div className="ide-editor-banner" role="alert">
          <span>{issue}</span>
          <ActionButton size="xs" variant="secondary" label="切到源码排查" onClick={onSwitchToCode} />
        </div>
        <div className="ide-viewer-empty">
          <EmptyState borderless title="SVG 暂无法渲染" description="修复 XML 闭合或语法问题后将自动实时预览。" />
        </div>
      </div>
    );
  }

  if (!blobUrl) {
    return (
      <div className="ide-viewer-empty">
        <EmptyState borderless title="SVG 内容为空" description="在左侧输入 <svg> 源码即可实时预览图形。" />
      </div>
    );
  }

  return (
    <ImageFileViewer
      url={blobUrl}
      name={path}
      extraBadge={badge}
      onMetaChange={(m) => onMetaText?.(`${m.width} × ${m.height} · ${m.zoomPercent}%${badge ? ` · ${badge}` : ''}`)}
    />
  );
}

function HtmlLivePreview({ content, path }: { content: string; path: string }) {
  const [viewport, setViewport] = useState<'fluid' | 'mobile'>('fluid');
  const openFullscreen = () => {
    if (!content) return;
    useStore.getState().setUi({
      sandboxModal: { source: content, title: path || 'HTML 预览', fileName: path || 'preview.html', centerSvg: false }
    });
  };
  return (
    <div className="ide-viewer-col">
      <div className="ide-preview-subbar">
        <span className="ide-subbar-meta">沙箱安全预览（禁止外链访问）</span>
        <div className="ide-subbar-actions">
          <ActionButton size="xs" variant={viewport === 'fluid' ? 'secondary' : 'ghost'} active={viewport === 'fluid'} label="自适应" onClick={() => setViewport('fluid')} />
          <ActionButton size="xs" variant={viewport === 'mobile' ? 'secondary' : 'ghost'} active={viewport === 'mobile'} label="360px" onClick={() => setViewport('mobile')} />
          <ActionButton size="xs" variant="ghost" label="全屏预览" disabled={!content} onClick={openFullscreen} />
        </div>
      </div>
      <div className={`ide-html-stage${viewport === 'mobile' ? ' is-mobile' : ''}`}>
        <div className="ide-html-frame">
          <SandboxFrame source={content} title={path} fileName={path} mode="fill" showToolbar={false} />
        </div>
      </div>
    </div>
  );
}

function MarkdownLivePreview({
  content,
  path,
  sessionId,
  workspace,
  isMermaid = false
}: {
  content: string;
  path: string;
  sessionId: string | null;
  workspace: string;
  isMermaid?: boolean;
}) {
  const resolveImageUrl = useCallback((rawSrc: string) => {
    const resolved = resolveMarkdownRelativePath(path, rawSrc);
    if (!resolved || (!sessionId && !workspace)) return null;
    return api.fileRawUrl(sessionId, workspace, resolved);
  }, [path, sessionId, workspace]);

  const resolveLinkFile = useCallback((rawHref: string) => resolveMarkdownRelativePath(path, rawHref), [path]);
  const openFile = useCallback((resolvedPath: string) => {
    void useIdeStore.getState().openFile(sessionId, workspace, resolvedPath);
  }, [sessionId, workspace]);

  const stats = useMemo(() => {
    const raw = String(content || '');
    const lines = raw ? raw.split(/\r?\n/).length : 0;
    const headings = (raw.match(/^#{1,6}\s+/gm) || []).length;
    const chars = raw.replace(/\s+/g, '').length;
    return { lines, headings, chars };
  }, [content]);

  const renderedText = isMermaid ? `\`\`\`mermaid\n${content}\n\`\`\`` : content;

  return (
    <div className="ide-viewer-col">
      {!isMermaid && (
        <div className="ide-preview-subbar">
          <span className="ide-subbar-meta">
            {stats.headings} 个标题 · {stats.lines} 行 · {stats.chars} 字符
          </span>
        </div>
      )}
      <div className="ide-md-scroll ide-md-preview">
        {renderedText.trim()
          ? <MarkdownBody text={renderedText} resolveImageUrl={resolveImageUrl} resolveLinkFile={resolveLinkFile} openFile={openFile} />
          : <EmptyState borderless title="文档内容为空" description="输入 Markdown 文本即可实时渲染。" />}
      </div>
    </div>
  );
}

export interface IdeFilePreviewPaneProps {
  tab: IdeTab;
  descriptor: IdeFileDescriptor;
  sessionId: string | null;
  workspace: string;
  onSendToChat?: (prompt: string) => void | Promise<void>;
  onOpenNative: (mode: 'open' | 'reveal') => void;
  onDownload: () => void;
  onMetaText?: (text: string) => void;
}

/** IDE 中央编辑器统一富预览面板：覆盖 Markdown、SVG、HTML、表格、Notebook、JSON、图片、PDF、音视频、Office、SQLite、字体、大文本与十六进制。 */
export function IdeFilePreviewPane({
  tab,
  descriptor,
  sessionId,
  workspace,
  onSendToChat,
  onOpenNative,
  onDownload,
  onMetaText
}: IdeFilePreviewPaneProps) {
  const canFetchRaw = Boolean(sessionId || workspace);
  const revSuffix = tab.loadRevision ? `&rev=${tab.loadRevision}` : '';
  const rawUrl = canFetchRaw ? `${api.fileRawUrl(sessionId, workspace, tab.path, false)}${revSuffix}` : '';
  const head4kUrl = canFetchRaw ? `${api.fileRawUrl(sessionId, workspace, tab.path, false, 4096)}${revSuffix}` : '';
  const head64kUrl = canFetchRaw ? `${api.fileRawUrl(sessionId, workspace, tab.path, false, 65536)}${revSuffix}` : '';

  if (descriptor.kind === 'text' && tab.truncated && !tab.content) {
    return (
      <IdeLargeFileViewer
        headUrl={head64kUrl}
        path={tab.path}
        size={tab.size}
        onOpenNative={() => onOpenNative('open')}
        onReveal={() => onOpenNative('reveal')}
        onDownload={onDownload}
      />
    );
  }

  switch (descriptor.category) {
    case 'markdown':
      return <MarkdownLivePreview content={tab.content} path={tab.path} sessionId={sessionId} workspace={workspace} />;
    case 'mermaid':
      return <MarkdownLivePreview content={tab.content} path={tab.path} sessionId={sessionId} workspace={workspace} isMermaid />;
    case 'svg':
      return (
        <SvgLivePreview
          content={tab.content}
          path={tab.path}
          onSwitchToCode={() => useIdeStore.getState().setTabViewMode(tab.path, 'code')}
          onMetaText={onMetaText}
        />
      );
    case 'html':
      return <HtmlLivePreview content={tab.content} path={tab.path} />;
    case 'tabular': {
      const rows = tab.content ? tab.content.trim().split(/\r?\n/).length : 0;
      return (
        <div className="ide-viewer-col">
          <div className="ide-preview-subbar">
            <span className="ide-subbar-meta">{descriptor.typeLabel} · {rows} 行（只读渲染）</span>
          </div>
          <div className="ide-tabular-scroll">
            <StructuredDocumentView text={tab.content} filename={tab.path} />
          </div>
        </div>
      );
    }
    case 'notebook':
      return (
        <div className="ide-notebook-scroll">
          <NotebookViewer
            content={tab.content}
            filePath={tab.path}
            onSendAnnotation={onSendToChat ? (p) => { void onSendToChat(p); } : undefined}
          />
        </div>
      );
    case 'json':
      return <IdeJsonTreeViewer content={tab.content} path={tab.path} />;
    case 'image':
      return rawUrl ? (
        <ImageFileViewer
          url={rawUrl}
          name={tab.path}
          onMetaChange={(m) => onMetaText?.(`${m.width} × ${m.height} · ${m.zoomPercent}%`)}
          onOpenNative={() => onOpenNative('open')}
          onDownload={onDownload}
        />
      ) : <div className="ide-viewer-empty"><EmptyState borderless title="无法获取图片地址" /></div>;
    case 'pdf':
      return rawUrl
        ? <PdfPreview url={rawUrl} name={tab.path} />
        : <div className="ide-viewer-empty"><EmptyState borderless title="无法获取 PDF 地址" /></div>;
    case 'audio':
    case 'video':
      return rawUrl ? (
        <MediaFileViewer
          kind={descriptor.category}
          url={rawUrl}
          mimeType={tab.mimeType}
          onMetaChange={(m) => {
            const parts: string[] = [];
            if (m.width && m.height) parts.push(`${m.width} × ${m.height}`);
            if (m.duration && Number.isFinite(m.duration)) {
              const sec = Math.round(m.duration);
              parts.push(`${Math.floor(sec / 60)}:${String(sec % 60).padStart(2, '0')}`);
            }
            if (parts.length > 0) onMetaText?.(parts.join(' · '));
          }}
        />
      ) : <div className="ide-viewer-empty"><EmptyState borderless title="无法获取媒体地址" /></div>;
    case 'office':
    case 'sqlite':
    case 'archive':
      return tab.structured || (descriptor.category === 'office' && rawUrl) ? (
        <OfficePreview
          structured={tab.structured}
          rawUrl={descriptor.category === 'office' ? rawUrl || undefined : undefined}
          fileName={tab.path}
        />
      ) : (
        <div className="ide-viewer-empty">
          <EmptyState
            borderless
            title={`未能生成 ${descriptor.typeLabel} 预览`}
            description="可尝试重新加载或使用本机默认应用打开。"
            action={(
              <div className="ide-empty-actions">
                <ActionButton size="xs" variant="secondary" label="重新加载" onClick={() => { void useIdeStore.getState().openFile(sessionId, workspace, tab.path, { reload: true }); }} />
                <ActionButton size="xs" variant="secondary" label="系统打开" onClick={() => onOpenNative('open')} />
                <ActionButton size="xs" variant="ghost" label="下载" onClick={onDownload} />
              </div>
            )}
          />
        </div>
      );
    case 'font':
      return (
        <IdeFontViewer
          url={rawUrl}
          name={tab.title}
          onOpenNative={() => onOpenNative('open')}
          onDownload={onDownload}
        />
      );
    case 'binary':
    default:
      return (
        <IdeHexViewer
          headUrl={head4kUrl}
          path={tab.path}
          size={tab.size}
          onOpenNative={() => onOpenNative('open')}
          onReveal={() => onOpenNative('reveal')}
          onDownload={onDownload}
        />
      );
  }
}
