import { DropdownMenu } from '@astryxdesign/core/DropdownMenu';
import type { UniversalFileResponse } from '../types/api.js';
import type * as S from '../types/server.js';
import { errorInfo } from '../lib/errors.js';
import { supportsAnchoredLayers } from '../lib/theme.js';
import { verificationNeedsAttention, verificationStatusDetail, verificationStatusLabel, verificationStatusTone, reverifyPrompt, shortFingerprint } from '../lib/verification/products.js';
import { useCallback, useEffect, useRef, useState } from 'react';
import { api } from '../api.js';
import { useStore } from '../store.js';
import { Icon } from './Icon.jsx';
import { MarkdownBody } from './MarkdownBody.jsx';
import { SandboxFrame } from './SandboxFrame.jsx';
import { StructuredDocumentView, isStructuredDocumentFormat } from './files/StructuredDocumentView.jsx';
import { PdfPreview } from './files/PdfPreview.js';
import { OfficePreview, resolveRichOfficeKind } from './office/OfficePreview.js';
import { formatDateTime } from '../lib/date-format.js';
import { ActionButton } from './ui/ActionButton.js';
import { ArtifactCommentsSection, WorkPlanApprovalBar } from './ArtifactCommentsSection.js';
import {
  findPendingPlanApproval,
  inferSelectionAnchor,
  locateCommentInPreview,
  parseCommentLineNumber,
  scrollAndHighlightCommentTarget
} from '../lib/artifact-comments.js';
import { EmptyState } from './ui/EmptyState.js';
import { IconActionButton } from './ui/IconActionButton.js';
import { PanelHeader } from './ui/PanelHeader.js';
import { StatusPill, type StatusPillTone } from './ui/StatusPill.js';
import './work-products.css';

const STATUS: Record<string, string> = {
  PENDING: '待审核', APPROVED: '已接受', REJECTED: '已拒绝', REVERTED: '已撤回',
  CONFLICT: '版本冲突', APPROVING: '正在接受', REVERTING: '正在撤回'
};

function mapVerdictTone(tone: string): StatusPillTone {
  if (tone === 'ok') return 'ok';
  if (tone === 'stale') return 'warn';
  return 'neutral';
}

function artifactKindLabel(kind: string | null | undefined): string {
  if (kind === 'implementation_plan') return '实施计划';
  if (kind === 'walkthrough') return '走查文档';
  if (kind === 'task_list') return '任务清单';
  return '';
}

function VerificationBadge({ status }: { status: string | null | undefined }) {
  const rawTone = verificationStatusTone(status);
  return (
    <StatusPill size="sm" tone={mapVerdictTone(rawTone)} data-tone={rawTone} className="work-verdict">
      {verificationStatusLabel(status)}
    </StatusPill>
  );
}

const dateText = (value: string | null | undefined) => formatDateTime(value);

function sourceHref(value: string) {
  try {
    const url = new URL(value);
    return ['http:', 'https:'].includes(url.protocol) && !url.username && !url.password ? url.href : null;
  } catch {
    return null;
  }
}

/** 无工作区落盘路径的成果按虚拟预览文件注入，置空 sha256 并显式标记 virtual，避免 PreviewPanel 触发磁盘接口 404。 */
export function buildVirtualProductPreviewData(
  product: Pick<S.WorkProductServiceProduct, 'filename' | 'bytes'>,
  preview: Pick<S.WorkProductServicePreview, 'text' | 'truncated' | 'format'>
): UniversalFileResponse & { virtual: true } {
  const isHtml = Boolean(preview.format === 'html' || /\.(html?|xhtml)$/i.test(product.filename));
  const isSvg = Boolean(preview.format === 'svg' || /\.svg$/i.test(product.filename));
  return {
    path: product.filename,
    size: product.bytes || preview.text.length,
    binary: false,
    truncated: Boolean(preview.truncated),
    content: preview.text,
    kind: 'text',
    mimeType: isSvg ? 'image/svg+xml' : isHtml ? 'text/html' : 'text/markdown',
    structured: null,
    sha256: '',
    virtual: true
  };
}

export default function WorkProductsPanel() {
  const session = useStore((s) => s.sessionId);
  return session
    ? <SessionProducts key={session} session={session} />
    : (
      <div className="work-products">
        <EmptyState borderless title="尚无任务成果" description="开始一个任务后，可在这里查看交付文件与待审核的技能。" />
      </div>
    );
}

function draftTone(status: string): StatusPillTone {
  if (status === 'APPROVED') return 'ok';
  if (status === 'CONFLICT') return 'warn';
  return 'neutral';
}

function SessionProducts({ session }: { session: string }) {
  const running = useStore((s) => s.running);
  const panel = useRef<HTMLElement>(null), lastSelection = useRef<string | null>(null);
  const [products, setProducts] = useState<S.WorkProductServiceProduct[]>([]), [drafts, setDrafts] = useState<S.SkillDraftServiceDraft[]>([]);
  const [selected, setSelected] = useState<{ kind: 'product' | 'draft'; id: string } | null>(null), [loading, setLoading] = useState(true);
  const [section, setSection] = useState<'products' | 'drafts'>('products');
  const [moreOpen, setMoreOpen] = useState(false);
  const [error, setError] = useState(''), [revision, setRevision] = useState(0);
  const anchored = supportsAnchoredLayers();

  useEffect(() => {
    if (drafts.length === 0 && section === 'drafts') setSection('products');
  }, [drafts.length, section]);

  useEffect(() => {
    if (selected) {
      lastSelection.current = `${selected.kind}:${selected.id}`;
      panel.current?.querySelector<HTMLElement>('article h2')?.focus();
    } else if (lastSelection.current) {
      Array.from(panel.current?.querySelectorAll<HTMLElement>('[data-work-key]') || [])
        .find((button) => button.dataset.workKey === lastSelection.current)?.focus();
    }
  }, [selected]);

  useEffect(() => {
    const controller = new AbortController();
    setLoading(true);
    setError('');
    Promise.allSettled([api.workProducts(session, controller.signal), api.skillDrafts(session, controller.signal)])
      .then(([files, skills]) => {
        if (controller.signal.aborted) return;
        if (files.status === 'fulfilled') setProducts(files.value || []);
        if (skills.status === 'fulfilled') setDrafts(skills.value || []);
        const failures = [files, skills].filter((item) => item.status === 'rejected').map((item) => errorInfo(item.reason).message || '加载失败');
        setError(failures.join('；'));
        setLoading(false);
      });
    return () => controller.abort();
  }, [session, revision, running]);

  useEffect(() => {
    if (!running) return;
    const timer = setInterval(() => setRevision((v) => v + 1), 8000);
    return () => clearInterval(timer);
  }, [running]);

  const refresh = () => setRevision((v) => v + 1);
  const product = selected?.kind === 'product' ? products.find((item) => item.id === selected.id) : null;
  const draft = selected?.kind === 'draft' ? drafts.find((item) => item.id === selected.id) : null;
  const pendingDrafts = drafts.filter((d) => d.status === 'PENDING').length;

  const openCompletionDoc = () => {
    const url = new URL(`/api/sessions/${encodeURIComponent(session)}/completion/markdown`, window.location.href);
    window.location.assign(url.href);
  };

  const generateWalkthrough = async () => {
    try {
      const created = await api.generateWalkthrough(session);
      refresh();
      if (created?.id) setSelected({ kind: 'product', id: created.id });
      useStore.getState().showNotice('已生成最新走查文档');
    } catch (err) {
      setError(errorInfo(err).message || '生成走查文档失败');
    }
  };

  const exportCapsule = () => {
    const anchor = document.createElement('a');
    anchor.href = `/api/sessions/${encodeURIComponent(session)}/capsule`;
    anchor.download = `capsule-${session}.json`;
    anchor.style.display = 'none';
    document.body.append(anchor);
    anchor.click();
    anchor.remove();
  };

  return (
    <section ref={panel} className="work-products" aria-label="任务成果">
      <PanelHeader
        compact
        headingAs="div"
        className="work-toolbar"
        title={
          selected
            ? <ActionButton size="sm" variant="ghost" label="返回成果列表" onClick={() => setSelected(null)} />
            : <span>{products.length} 份成果{drafts.length > 0 ? ` · ${pendingDrafts} 项待审核` : ''}</span>
        }
        actions={
          <div className="work-toolbar-actions">
            <IconActionButton size="sm" variant="ghost" label="刷新成果" disabled={loading} icon={<Icon name="refresh" />} onClick={refresh} />
            <div className="work-more-menu" data-workbench-menu-open={moreOpen || undefined}>
              <DropdownMenu
                aria-label="更多成果操作"
                menuWidth={184}
                placement="below"
                alignment="end"
                presentation={anchored ? 'popover' : 'bottom-sheet'}
                isMenuOpen={moreOpen}
                onOpenChange={setMoreOpen}
                renderTrigger={(props) => <IconActionButton {...props} size="sm" variant="ghost" label="更多操作" icon={<Icon name="more" />} />}
                items={[
                  { id: 'walkthrough', label: '生成走查文档', icon: <Icon name="note" />, onClick: () => { void generateWalkthrough(); } },
                  { id: 'completion', label: '查看完成凭证', icon: <Icon name="note" />, onClick: openCompletionDoc },
                  { id: 'capsule', label: '导出任务胶囊', icon: <Icon name="inbox" />, onClick: exportCapsule }
                ]}
              />
            </div>
          </div>
        }
      />
      {error && <p className="work-error" role="alert">加载失败：{error}。可刷新重试。</p>}
      {loading && !products.length && !drafts.length && <p role="status">正在读取成果…</p>}
      {product && <ProductDetail key={product.id} session={session} product={product} />}
      {!product && draft && (
        <DraftDetail
          key={draft.id}
          session={session}
          draft={draft}
          onChange={(updated) => setDrafts((items) => items.map((item) => item.id === updated.id ? updated : item))}
          onRefresh={refresh}
        />
      )}
      {!product && !draft && (
        <>
          {drafts.length > 0 && (
            <div className="work-seg-group" role="tablist" aria-label="成果与草稿分类">
              <ActionButton role="tab" aria-selected={section === 'products'} size="xs" variant="subtle" className={`work-seg-btn${section === 'products' ? ' is-active' : ''}`} label={`交付文件 (${products.length})`} onClick={() => setSection('products')} />
              <ActionButton role="tab" aria-selected={section === 'drafts'} size="xs" variant="subtle" className={`work-seg-btn${section === 'drafts' ? ' is-active' : ''}`} label={`技能草稿 (${drafts.length})`} onClick={() => setSection('drafts')} />
            </div>
          )}
          {(section === 'products' || drafts.length === 0) && (
            <>
              {!products.length && !loading && !error && (
                <div className="work-empty">
                  <EmptyState borderless title="暂无交付文件" description="还没有交付文件。可以让 Pilot 调研一个问题，或把资料整理成报告、表格，完成后会出现在这里。" />
                </div>
              )}
              <ul className="work-list">
                {products.map((item) => (
                  <li key={item.id}>
                    <ActionButton variant="ghost" className="work-list-btn" data-work-key={`product:${item.id}`} label={`${item.title} ${item.filename}`.trim()} onClick={() => setSelected({ kind: 'product', id: item.id })}>
                      <strong>
                        <span>{item.title}</span>
                        {artifactKindLabel(item.kind) && <StatusPill size="sm" tone="info">{artifactKindLabel(item.kind)}</StatusPill>}
                        <VerificationBadge status={item.verification?.status} />
                      </strong>
                      <span>{item.summary || item.filename}</span>
                      <small>{item.filename} · {Math.max(1, Math.round(item.bytes / 1024))} KB · {dateText(item.createdAt)}</small>
                    </ActionButton>
                  </li>
                ))}
              </ul>
            </>
          )}
          {drafts.length > 0 && section === 'drafts' && (
            <>
              <p className="work-hint">先核对步骤与依据，接受后才会加入当前项目的技能。</p>
              <ul className="work-list">
                {drafts.map((item) => (
                  <li key={item.id}>
                    <ActionButton variant="ghost" className="work-list-btn" data-work-key={`draft:${item.id}`} label={`${item.name} ${STATUS[item.status] || item.status}`.trim()} onClick={() => setSelected({ kind: 'draft', id: item.id })}>
                      <strong>
                        {item.name}
                        <StatusPill size="sm" tone={draftTone(item.status)} className="work-state">{STATUS[item.status] || item.status}</StatusPill>
                      </strong>
                      <span>{item.description}</span>
                    </ActionButton>
                  </li>
                ))}
              </ul>
            </>
          )}
        </>
      )}
    </section>
  );
}

function renderPreviewBody(
  session: string,
  product: S.WorkProductServiceProduct,
  preview: S.WorkProductServicePreview,
  flags: { isImage: boolean; isHtml: boolean; isSvg: boolean }
) {
  if (flags.isImage) {
    return (
      <img
        className="work-preview-image"
        src={`/api/sessions/${encodeURIComponent(session)}/products/${encodeURIComponent(product.id)}/raw`}
        alt={product.title || product.filename}
        loading="lazy"
      />
    );
  }
  const rawUrl = `/api/sessions/${encodeURIComponent(session)}/products/${encodeURIComponent(product.id)}/download`;
  const officeKind = resolveRichOfficeKind(product.filename);
  if (officeKind) {
    return <OfficePreview kind={officeKind} rawUrl={rawUrl} fileName={product.filename} fallbackText={preview.text} embedded />;
  }
  if (/\.pdf$/i.test(product.filename)) return <PdfPreview url={rawUrl} name={product.filename} />;
  if (preview.format === 'markdown') return <MarkdownBody text={preview.text} />;
  if (!preview.text) return null;
  if (flags.isHtml || flags.isSvg) {
    const title = product.title || product.filename;
    return (
      <SandboxFrame
        source={preview.text}
        title={title}
        fileName={product.filename}
        mode="inline"
        centerSvg={flags.isSvg}
        onFullscreen={() => useStore.getState().setUi({ sandboxModal: { source: preview.text, title, fileName: product.filename, centerSvg: flags.isSvg } })}
      />
    );
  }
  if (isStructuredDocumentFormat(product.filename)) return <StructuredDocumentView text={preview.text} filename={product.filename} />;
  return <pre>{preview.text}</pre>;
}

function ProductDetail({ session, product }: { session: string; product: S.WorkProductServiceProduct }) {
  const [preview, setPreview] = useState<S.WorkProductServicePreview | null>(null), [error, setError] = useState('');
  const [downloading, setDownloading] = useState(false), [retry, setRetry] = useState(0);
  const [pendingQuote, setPendingQuote] = useState(''), [pendingAnchor, setPendingAnchor] = useState('');
  const [previewExpanded, setPreviewExpanded] = useState(false);
  const alive = useRef(true), downloadAbort = useRef<AbortController | null>(null);
  const previewRef = useRef<HTMLDivElement>(null), locateTimer = useRef<ReturnType<typeof setTimeout> | null>(null);
  const locatedEl = useRef<HTMLElement | null>(null);
  const isPlanProduct = product.kind === 'implementation_plan' || product.kind === 'plan';
  const pendingPlanCallId = useStore((state) => findPendingPlanApproval(state, session)?.callId ?? null);
  const pendingPlanBusy = useStore((state) => findPendingPlanApproval(state, session)?.busy ?? false);

  useEffect(() => {
    alive.current = true;
    return () => {
      alive.current = false;
      downloadAbort.current?.abort();
      if (locateTimer.current) clearTimeout(locateTimer.current);
    };
  }, []);

  const capturePreviewSelection = useCallback(() => {
    const container = previewRef.current;
    if (!container || typeof window === 'undefined') return;
    const selection = window.getSelection();
    if (!selection || selection.rangeCount === 0 || selection.isCollapsed) return;
    const anchorInPreview = Boolean(selection.anchorNode && container.contains(selection.anchorNode));
    const focusInPreview = Boolean(selection.focusNode && container.contains(selection.focusNode));
    if (!anchorInPreview && !focusInPreview) return;
    const text = selection.toString().replace(/\s+/g, ' ').trim().slice(0, 300);
    if (!text) return;
    setPendingQuote(text);
    const inferred = inferSelectionAnchor(container, selection);
    if (inferred) setPendingAnchor(inferred);
  }, []);

  useEffect(() => {
    if (typeof document === 'undefined') return;
    document.addEventListener('selectionchange', capturePreviewSelection);
    return () => document.removeEventListener('selectionchange', capturePreviewSelection);
  }, [capturePreviewSelection]);

  useEffect(() => {
    setPendingQuote('');
    setPendingAnchor('');
    setPreviewExpanded(false);
  }, [product.id]);

  useEffect(() => {
    const controller = new AbortController();
    setPreview(null);
    setError('');
    api.productPreview(session, product.id, controller.signal)
      .then((value) => { if (!controller.signal.aborted) setPreview(value); })
      .catch((e) => { if (!controller.signal.aborted) setError(errorInfo(e).message || '操作失败'); });
    return () => controller.abort();
  }, [session, product.id, retry]);

  const download = async () => {
    setDownloading(true);
    setError('');
    downloadAbort.current = new AbortController();
    try {
      const blob = await api.downloadProduct(session, product.id, downloadAbort.current.signal);
      if (!alive.current) return;
      const url = URL.createObjectURL(blob), anchor = document.createElement('a');
      anchor.href = url;
      anchor.download = product.filename;
      document.body.append(anchor);
      anchor.click();
      anchor.remove();
      setTimeout(() => URL.revokeObjectURL(url), 60000);
    } catch (e) {
      if (alive.current) setError(errorInfo(e).message || '操作失败');
    } finally {
      if (alive.current) setDownloading(false);
    }
  };

  /** 专项文件审阅只从具体成果进入，不在全局导航占一个平级入口。 */
  const openInWorkbench = () => {
    useStore.getState().setUi({ inspectorOpen: true, inspectorTab: 'files', workbenchFileId: null });
  };

  const isHtmlProduct = Boolean(preview?.format === 'html' || /\.(html?|xhtml)$/i.test(product.filename));
  const isSvgProduct = Boolean(preview?.format === 'svg' || /\.svg$/i.test(product.filename));
  const isImageProduct = Boolean(preview?.format === 'image' || /\.(png|jpe?g|webp)$/i.test(product.filename));
  const isMarkdownProduct = Boolean(preview?.format === 'markdown' || /\.(md|markdown|mdx)$/i.test(product.filename));
  const isOfficeProduct = Boolean(resolveRichOfficeKind(product.filename));
  const canOpenPreviewCanvas = Boolean(product.sourcePath || ((isHtmlProduct || isSvgProduct || isMarkdownProduct) && preview?.text));
  const isLongPreview = Boolean(!isImageProduct && !isHtmlProduct && !isSvgProduct && !isOfficeProduct && (preview?.text?.length || 0) > 1200);

  const openInPreviewCanvas = () => {
    const sourcePath = String(product.sourcePath || '').trim();
    if (sourcePath) { void useStore.getState().openPreview(sourcePath); return; }
    if (!preview?.text) return;
    useStore.setState((draftState) => {
      draftState._previewRequest = (draftState._previewRequest || 0) + 1;
      draftState._previewLoading = false;
      draftState._previewLine = null;
      draftState.ui.previewPath = product.filename;
      draftState.ui.previewEdit = false;
      draftState.ui.inspectorTab = 'preview';
      draftState.ui.inspectorOpen = true;
      draftState.ui.reviewExpanded = false;
      draftState._previewData = buildVirtualProductPreviewData(product, preview);
    });
  };

  const handleLocateComment = useCallback((comment: { anchor: string; quote: string; body: string }) => {
    const container = previewRef.current;
    const match = locateCommentInPreview(container, comment);
    if (match) {
      setPreviewExpanded(true);
      locatedEl.current = scrollAndHighlightCommentTarget(
        match,
        locatedEl.current,
        () => { if (locateTimer.current) clearTimeout(locateTimer.current); },
        (clearHighlight) => {
          locateTimer.current = setTimeout(() => {
            clearHighlight();
            if (locatedEl.current === match.element) locatedEl.current = null;
          }, 2400);
        }
      );
      useStore.getState().showNotice(match.line ? `已定位到第 ${match.line} 行附近` : '已定位到对应原文段落');
      return;
    }
    const sourcePath = String(product.sourcePath || '').trim();
    if (sourcePath) {
      void useStore.getState().openPreview(sourcePath, parseCommentLineNumber(comment.anchor));
      return;
    }
    const reduced = typeof window !== 'undefined' && window.matchMedia?.('(prefers-reduced-motion: reduce)').matches;
    container?.scrollIntoView({ behavior: reduced ? 'auto' : 'smooth', block: 'start' });
    useStore.getState().showNotice('当前预览中未找到精确匹配段落，已定位至文档顶部');
  }, [product.sourcePath]);

  return (
    <article className="work-detail">
      <h2 tabIndex={-1}>{product.title}</h2>
      <p>{product.summary}</p>
      {isPlanProduct && pendingPlanCallId && (
        <WorkPlanApprovalBar
          session={session}
          productId={product.id}
          pendingPlanCallId={pendingPlanCallId}
          pendingPlanBusy={pendingPlanBusy}
          expanded={previewExpanded}
          onToggleExpand={isLongPreview ? () => setPreviewExpanded((open) => !open) : undefined}
        />
      )}
      <VerificationBlock verification={product.verification} />
      <div className="work-toolbar">
        <small>{product.filename} · {dateText(product.createdAt)}</small>
        <div className="work-toolbar-actions">
          {isLongPreview && (
            <ActionButton size="sm" variant="ghost" label={previewExpanded ? '收起全文' : '展开全文'} onClick={() => setPreviewExpanded((open) => !open)} />
          )}
          {canOpenPreviewCanvas && (
            <ActionButton size="sm" variant="secondary" label="在预览画布打开" onClick={openInPreviewCanvas} />
          )}
          <ActionButton size="sm" variant="ghost" label="审阅工作区文件" onClick={openInWorkbench} />
          <ActionButton size="sm" variant="secondary" label={downloading ? '正在下载…' : '下载文件'} disabled={downloading} onClick={download} />
        </div>
      </div>
      {error && (
        <div role="alert" className="work-error">
          {error}
          <ActionButton size="sm" variant="ghost" label="重试预览" onClick={() => setRetry((v) => v + 1)} />
        </div>
      )}
      {!preview && !error && <p role="status">正在读取预览…</p>}
      {preview && (
        <>
          <p className="work-hint">{preview.notice}{preview.truncated ? ' 预览已截断，完整内容请下载。' : ''}</p>
          <div
            ref={previewRef}
            className={`work-preview${isLongPreview && !previewExpanded ? ' is-clamped' : ''}`}
            onMouseUp={capturePreviewSelection}
          >
            {renderPreviewBody(session, product, preview, { isImage: isImageProduct, isHtml: isHtmlProduct, isSvg: isSvgProduct })}
          </div>
        </>
      )}
      <ArtifactCommentsSection
        session={session}
        productId={product.id}
        productMeta={product}
        pendingQuote={pendingQuote}
        pendingAnchor={pendingAnchor}
        onClearPendingQuote={() => { setPendingQuote(''); setPendingAnchor(''); }}
        onLocateComment={handleLocateComment}
        pendingPlanCallId={pendingPlanCallId}
      />
      <h3>引用来源</h3>
      {product.sources?.length ? (
        <ul className="work-sources">
          {product.sources.map((source) => (
            <li key={source.url}>
              {sourceHref(source.url) ? <a href={sourceHref(source.url) || undefined} target="_blank" rel="noreferrer">{source.url}</a> : <span>{source.url}</span>}
              <small>{source.observedRead ? '有工具读取记录' : '未记录工具读取'}</small>
            </li>
          ))}
        </ul>
      ) : <p className="work-hint">此成果未附外部引用。</p>}
    </article>
  );
}

/** 成果详情里的验证结论：先给结论，再给依据，最后才是可核对的指纹。 */
function VerificationBlock({ verification }: { verification: S.WorkProductServiceValidationSnapshot | null | undefined }) {
  const fingerprint = shortFingerprint(verification?.candidateHash);
  const stale = verificationNeedsAttention(verification?.status);
  return (
    <section className="work-verification" data-tone={verificationStatusTone(verification?.status)} aria-label="验证结论">
      <p><VerificationBadge status={verification?.status} />{verificationStatusDetail(verification)}</p>
      {verification?.recordedAt && verification.recordedAt !== '1970-01-01T00:00:00Z' && <small>证据记录于 {dateText(verification.recordedAt)}</small>}
      {fingerprint && <small>产物指纹 {fingerprint}（与任务详情核对是否同一份）</small>}
      {stale && (
        <ActionButton
          size="sm"
          variant="secondary"
          className="work-reverify"
          label="重新验证"
          onClick={() => void useStore.getState().submitInput(reverifyPrompt(verification?.reason))}
        />
      )}
    </section>
  );
}

function DraftDetail({ session, draft, onChange, onRefresh }: { session: string; draft: S.SkillDraftServiceDraft; onChange: (updated: S.SkillDraftServiceDraft) => void; onRefresh: () => void }) {
  const [busy, setBusy] = useState(false), [error, setError] = useState('');
  const alive = useRef(true);
  useEffect(() => { alive.current = true; return () => { alive.current = false; }; }, []);

  const decide = async (action: string) => {
    setBusy(true);
    setError('');
    try {
      const updated = await api.decideSkill(session, draft.id, action, draft.version);
      if (!updated) throw new Error('服务端返回空审核结果，请刷新后重试');
      if (alive.current) onChange(updated);
    } catch (e) {
      if (alive.current) { setError(errorInfo(e).message || '操作失败'); onRefresh(); }
    } finally {
      if (alive.current) setBusy(false);
    }
  };

  return (
    <article className="work-detail">
      <h2 tabIndex={-1}>{draft.name}</h2>
      <p>{draft.description}</p>
      <p className="work-hint">{STATUS[draft.status] || draft.status} · 当前项目</p>
      <h3>经验依据</h3>
      <p className="work-evidence">{draft.evidence}</p>
      <h3>技能步骤</h3>
      <div className="work-preview"><MarkdownBody text={draft.body} /></div>
      {draft.previousContent != null && <details><summary>查看接受前的版本</summary><pre>{draft.previousContent}</pre></details>}
      {error && <p className="work-error" role="alert">{error}</p>}
      <div className="work-actions">
        {draft.status === 'PENDING' && <ActionButton size="sm" variant="primary" label="接受技能" disabled={busy} onClick={() => void decide('approve')} />}
        {['PENDING', 'CONFLICT'].includes(draft.status) && <ActionButton size="sm" variant="ghost" label="拒绝草稿" disabled={busy} onClick={() => void decide('reject')} />}
        {draft.status === 'APPROVED' && (
          <ActionButton size="sm" variant="danger" label="撤回此版本" disabled={busy} onClick={() => useStore.getState().askConfirm({ title: '撤回技能版本？', message: '已有技能将恢复为接受前的内容。如果之后另有修改，撤回会停止。', confirmText: '确认撤回', onConfirm: () => decide('revert') })} />
        )}
        {busy && <span role="status">正在保存审核结果…</span>}
      </div>
    </article>
  );
}
