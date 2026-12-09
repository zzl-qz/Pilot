import { useEffect, useMemo, useState } from 'react';
import { api } from '../../api.js';
import { formatBytes } from '../../lib/attachments/attachments.js';
import { statusKind } from '../../lib/changes.js';
import { samePath } from '../../lib/project/sessions.js';
import { extractFileMeta } from '../../lib/tool-meta.js';
import { useStore } from '../../store.js';
import type { ChangeFile } from '../../types/core.js';
import type * as S from '../../types/generated/server.generated.js';
import type { ResultRow, ToolRow } from '../../types/thread.js';
import { ActionButton } from '../ui/ActionButton.js';
import { StatusPill, type StatusPillTone } from '../ui/StatusPill.js';
import { ProcessKindIcon } from './ProcessKindIcon.js';

const RICH_DELIVERABLE_EXT_RE = /\.(html?|xhtml|svg|pdf|docx|xlsx|pptx)$/i;
const WRITE_TOOL_NAMES = new Set(['write_file', 'create_file', 'edit_file', 'apply_patch', 'office']);

export interface TurnArtifactItem {
  key: string;
  productId?: string;
  title: string;
  path: string;
  filename: string;
  mediaType?: string;
  bytes?: number;
  kindLabel: string;
  statusLabel: string;
  statusTone: StatusPillTone;
  source: 'publish' | 'changed' | 'tool';
  running?: boolean;
}

export function normalizeArtifactPath(raw: unknown): string {
  const normalized = String(raw || '').trim().replace(/\\/g, '/').replace(/^\.\//, '');
  if (!normalized || normalized === '.') return '';
  return normalized.replace(/\/{2,}/g, '/');
}

export function isRichDeliverablePath(rawPath: unknown): boolean {
  const clean = normalizeArtifactPath(rawPath);
  return Boolean(clean && RICH_DELIVERABLE_EXT_RE.test(clean));
}

export function isSvgArtifactPath(path: string, mediaType?: string): boolean {
  return /\.svg$/i.test(path) || String(mediaType || '').toLowerCase().includes('svg');
}

export function isHtmlArtifactPath(path: string, mediaType?: string): boolean {
  return /\.(html?|xhtml)$/i.test(path) || String(mediaType || '').toLowerCase().includes('html');
}

export function canFullscreenArtifact(item: Pick<TurnArtifactItem, 'path' | 'filename' | 'mediaType'>): boolean {
  const ref = item.path || item.filename;
  return isHtmlArtifactPath(ref, item.mediaType) || isSvgArtifactPath(ref, item.mediaType);
}

export function resolveArtifactKindLabel(path: string, filename: string, mediaType?: string): string {
  const ref = (path || filename || '').toLowerCase();
  const mime = String(mediaType || '').toLowerCase();
  if (/\.html?$/.test(ref) || /\.xhtml$/.test(ref) || mime.includes('html')) return 'HTML';
  if (/\.svg$/.test(ref) || mime.includes('svg')) return 'SVG';
  if (/\.pdf$/.test(ref) || mime.includes('pdf')) return 'PDF';
  if (/\.docx$/.test(ref) || mime.includes('wordprocessingml')) return 'DOCX';
  if (/\.xlsx$/.test(ref) || mime.includes('spreadsheetml')) return 'XLSX';
  if (/\.pptx$/.test(ref) || mime.includes('presentationml')) return 'PPTX';
  const dot = ref.lastIndexOf('.');
  if (dot >= 0 && dot < ref.length - 1) return ref.slice(dot + 1).toUpperCase().slice(0, 8);
  return 'FILE';
}

export function formatArtifactBytes(bytes: unknown): string {
  const n = typeof bytes === 'number' ? bytes : Number(bytes);
  if (!Number.isFinite(n) || n <= 0) return '';
  return formatBytes(n, '');
}

function readJsonRecord(raw: unknown): Record<string, unknown> | null {
  const text = String(raw || '').trim();
  if (!text || (!text.startsWith('{') && !text.startsWith('['))) return null;
  try {
    const parsed = JSON.parse(text);
    return parsed && typeof parsed === 'object' && !Array.isArray(parsed)
      ? (parsed as Record<string, unknown>)
      : null;
  } catch {
    return null;
  }
}

function extractJsonStringField(raw: string, field: string): string {
  const escaped = field.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
  const match = raw.match(new RegExp(`"${escaped}"\\s*:\\s*"((?:\\\\.|[^"\\\\])*)"`));
  if (!match) return '';
  try {
    return JSON.parse(`"${match[1]}"`) as string;
  } catch {
    return match[1];
  }
}

function extractJsonNumberField(raw: string, field: string): number | undefined {
  const escaped = field.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
  const match = raw.match(new RegExp(`"${escaped}"\\s*:\\s*(\\d+)`));
  if (!match) return undefined;
  const n = Number(match[1]);
  return Number.isFinite(n) ? n : undefined;
}

function extractKeyValueField(args: string, field: string): string {
  const escaped = field.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
  const quoted = args.match(new RegExp(`(?:^|[\\s,{])${escaped}\\s*[:=]\\s*["']([^"'\\n]+)["']`));
  if (quoted?.[1]) return quoted[1].trim();
  const bare = args.match(new RegExp(`(?:^|[\\s,{])${escaped}\\s*[:=]\\s*([^\\s,}]+)`));
  return bare?.[1] ? bare[1].trim() : '';
}

function extractToolPathArg(args: string): string {
  const record = readJsonRecord(args);
  if (record) {
    for (const key of ['path', 'sourcePath', 'filePath', 'targetPath', 'file', 'output', 'outputPath']) {
      if (typeof record[key] === 'string' && record[key].trim()) {
        return normalizeArtifactPath(record[key]);
      }
    }
  }
  for (const key of ['path', 'sourcePath', 'filePath', 'targetPath', 'file', 'output']) {
    const value = extractKeyValueField(args, key);
    if (value) return normalizeArtifactPath(value);
  }
  return '';
}

function basenameOf(rawPath: string): string {
  const clean = normalizeArtifactPath(rawPath);
  if (!clean) return '';
  const idx = clean.lastIndexOf('/');
  return idx >= 0 ? clean.slice(idx + 1) : clean;
}

function resolveStatusBadge(toolStatus: string, verificationStatus: string): { label: string; tone: StatusPillTone; running: boolean } {
  const status = String(toolStatus || '').toLowerCase();
  if (status === 'running' || status === 'pending' || status === 'queued') {
    return { label: '生成中', tone: 'warn', running: true };
  }
  const verify = String(verificationStatus || '').toLowerCase();
  if (verify === 'verified') {
    return { label: '已验证', tone: 'ok', running: false };
  }
  if (verify === 'failed' || verify === 'rejected') {
    return { label: '待核验', tone: 'warn', running: false };
  }
  return { label: '已保存', tone: 'ok', running: false };
}

export function parsePublishArtifactTool(
  tool: Pick<ToolRow, 'callId' | 'name' | 'args' | 'status' | 'body' | 'meta'>,
  products: readonly S.WorkProductServiceProduct[] = []
): TurnArtifactItem | null {
  const toolStatus = String(tool.status || '').toLowerCase();
  if (toolStatus === 'error' || toolStatus === 'failed' || toolStatus === 'cancelled') return null;

  const body = String(tool.body || '').trim();
  const args = String(tool.args || '').trim();
  const bodyJson = readJsonRecord(body);
  const argsJson = readJsonRecord(args);

  const verificationObj = bodyJson?.verification && typeof bodyJson.verification === 'object'
    ? (bodyJson.verification as Record<string, unknown>)
    : null;

  const productId = String(bodyJson?.id ?? extractJsonStringField(body, 'id') ?? '').trim();
  const matchedProduct = products.find((p) => {
    if (productId && p.id === productId) return true;
    const rawPath = normalizeArtifactPath(bodyJson?.path ?? bodyJson?.sourcePath ?? extractToolPathArg(args));
    return Boolean(rawPath && (samePath(p.sourcePath, rawPath) || samePath(p.filename, rawPath)));
  });

  const parsedPath = normalizeArtifactPath(
    bodyJson?.path
    ?? bodyJson?.sourcePath
    ?? matchedProduct?.sourcePath
    ?? extractJsonStringField(body, 'path')
    ?? extractJsonStringField(body, 'sourcePath')
    ?? extractToolPathArg(args)
    ?? matchedProduct?.filename
    ?? ''
  );

  const filename = String(
    bodyJson?.filename
    ?? matchedProduct?.filename
    ?? extractJsonStringField(body, 'filename')
    ?? basenameOf(parsedPath)
  ).trim();

  const mediaType = String(
    bodyJson?.mediaType
    ?? matchedProduct?.mediaType
    ?? extractJsonStringField(body, 'mediaType')
    ?? ''
  ).trim();

  const bytes = (typeof bodyJson?.bytes === 'number' ? bodyJson.bytes : undefined)
    ?? (typeof matchedProduct?.bytes === 'number' ? matchedProduct.bytes : undefined)
    ?? extractJsonNumberField(body, 'bytes');

  const rawTitle = String(
    bodyJson?.title
    ?? matchedProduct?.title
    ?? extractJsonStringField(body, 'title')
    ?? argsJson?.title
    ?? extractKeyValueField(args, 'title')
    ?? ''
  ).trim();

  const verificationStatus = String(
    verificationObj?.status
    ?? bodyJson?.verificationStatus
    ?? matchedProduct?.verification?.status
    ?? ''
  ).trim();

  const path = parsedPath || normalizeArtifactPath(filename);
  const title = rawTitle || basenameOf(path) || filename || '交付成果';
  if (!path && !productId && !rawTitle) return null;

  const badge = resolveStatusBadge(tool.status, verificationStatus);
  return {
    key: path ? `path:${path.toLowerCase()}` : productId ? `product:${productId}` : `call:${tool.callId || title}`,
    productId: productId || matchedProduct?.id,
    title,
    path,
    filename: filename || basenameOf(path) || title,
    mediaType: mediaType || undefined,
    bytes,
    kindLabel: resolveArtifactKindLabel(path, filename, mediaType),
    statusLabel: badge.label,
    statusTone: badge.tone,
    source: 'publish',
    running: badge.running
  };
}

export function collectTurnArtifacts(options: {
  tools?: readonly ToolRow[] | null;
  changedFiles?: readonly ChangeFile[] | null;
  products?: readonly S.WorkProductServiceProduct[] | null;
}): TurnArtifactItem[] {
  const tools = Array.isArray(options.tools) ? options.tools : [];
  const changedFiles = Array.isArray(options.changedFiles) ? options.changedFiles : [];
  const products = Array.isArray(options.products) ? options.products : [];

  const byKey = new Map<string, TurnArtifactItem>();
  const upsert = (item: TurnArtifactItem) => {
    const existing = byKey.get(item.key);
    if (!existing) {
      byKey.set(item.key, item);
      return;
    }
    if (item.source === 'publish' && existing.source !== 'publish') {
      byKey.set(item.key, {
        ...existing,
        ...item,
        bytes: item.bytes ?? existing.bytes,
        mediaType: item.mediaType ?? existing.mediaType
      });
      return;
    }
    byKey.set(item.key, {
      ...existing,
      productId: existing.productId || item.productId,
      title: existing.title || item.title,
      bytes: existing.bytes ?? item.bytes,
      mediaType: existing.mediaType ?? item.mediaType,
      filename: existing.filename || item.filename,
      running: existing.running ?? item.running
    });
  };

  for (const tool of tools) {
    const name = String(tool?.name || '').trim().toLowerCase();
    if (!name) continue;
    if (name === 'publish_artifact') {
      const parsed = parsePublishArtifactTool(tool, products);
      if (parsed) upsert(parsed);
      continue;
    }
    const status = String(tool.status || '').toLowerCase();
    if (status === 'error' || status === 'failed' || status === 'cancelled') continue;
    if (!WRITE_TOOL_NAMES.has(name)) continue;
    const path = extractToolPathArg(String(tool.args || ''));
    if (!isRichDeliverablePath(path)) continue;
    const filename = basenameOf(path);
    const matchedProduct = products.find((p) => samePath(p.sourcePath, path) || samePath(p.filename, path));
    const badge = status === 'running' || status === 'pending'
      ? { label: '生成中', tone: 'warn' as StatusPillTone, running: true }
      : { label: '新生成', tone: 'info' as StatusPillTone, running: false };
    upsert({
      key: `path:${path.toLowerCase()}`,
      productId: matchedProduct?.id,
      title: matchedProduct?.title || filename,
      path,
      filename,
      mediaType: matchedProduct?.mediaType,
      bytes: matchedProduct?.bytes,
      kindLabel: resolveArtifactKindLabel(path, filename, matchedProduct?.mediaType),
      statusLabel: badge.label,
      statusTone: badge.tone,
      source: 'tool',
      running: badge.running
    });
  }

  for (const file of changedFiles) {
    const rawPath = normalizeArtifactPath(file?.path);
    if (!isRichDeliverablePath(rawPath)) continue;
    const changeKind = statusKind(file?.status);
    if (changeKind === 'deleted') continue;
    const filename = basenameOf(rawPath);
    const matchedProduct = products.find((p) => samePath(p.sourcePath, rawPath) || samePath(p.filename, rawPath));
    upsert({
      key: `path:${rawPath.toLowerCase()}`,
      productId: matchedProduct?.id,
      title: matchedProduct?.title || filename,
      path: rawPath,
      filename,
      mediaType: matchedProduct?.mediaType,
      bytes: matchedProduct?.bytes,
      kindLabel: resolveArtifactKindLabel(rawPath, filename, matchedProduct?.mediaType),
      statusLabel: matchedProduct?.verification?.status === 'verified'
        ? '已验证'
        : changeKind === 'added'
          ? '新生成'
          : '已更新',
      statusTone: changeKind === 'added' || matchedProduct ? 'ok' : 'info',
      source: 'changed',
      running: false
    });
  }

  return Array.from(byKey.values());
}

const sessionProductsCache = new Map<string, S.WorkProductServiceProduct[]>();
const sessionProductsInflight = new Map<string, Promise<S.WorkProductServiceProduct[]>>();

function useSessionWorkProducts(sessionId: string | null | undefined, cacheRevision: number): S.WorkProductServiceProduct[] {
  const cacheKey = sessionId ? `${sessionId}:${cacheRevision}` : '';
  const [products, setProducts] = useState<S.WorkProductServiceProduct[]>(() =>
    (sessionId && (sessionProductsCache.get(cacheKey) || sessionProductsCache.get(sessionId))) || []
  );

  useEffect(() => {
    if (!sessionId || cacheRevision <= 0) return;
    const cached = sessionProductsCache.get(cacheKey);
    if (cached) {
      setProducts(cached);
      return;
    }
    let cancelled = false;
    let pending = sessionProductsInflight.get(cacheKey);
    if (!pending) {
      pending = api.workProducts(sessionId)
        .then((items) => {
          const list = Array.isArray(items) ? items : [];
          sessionProductsCache.set(cacheKey, list);
          sessionProductsCache.set(sessionId, list);
          return list;
        })
        .catch(() => [])
        .finally(() => {
          sessionProductsInflight.delete(cacheKey);
        });
      sessionProductsInflight.set(cacheKey, pending);
    }
    void pending.then((items) => {
      if (!cancelled && items.length > 0) setProducts(items);
    });
    return () => {
      cancelled = true;
    };
  }, [sessionId, cacheKey, cacheRevision]);

  return products;
}

export function InlineArtifactCard({ item }: { item: TurnArtifactItem }) {
  const previewing = useStore((s) => Boolean(
    item.path
    && s.ui.inspectorOpen
    && s.ui.inspectorTab === 'preview'
    && samePath(s.ui.previewPath, item.path)
  ));
  const [openingFullscreen, setOpeningFullscreen] = useState(false);

  const metaIconKind = useMemo(
    () => extractFileMeta(item.path || item.filename || 'artifact.html').kind,
    [item.path, item.filename]
  );
  const bytesText = formatArtifactBytes(item.bytes);
  const fixedMeta = bytesText ? `· ${item.kindLabel} · ${bytesText}` : `· ${item.kindLabel}`;
  const displayPath = item.path || item.filename;
  const fullscreenAllowed = Boolean(item.path && canFullscreenArtifact(item));

  const openInPreview = () => {
    const state = useStore.getState();
    if (item.path) {
      void state.openPreview(item.path);
      return;
    }
    state.setUi({ inspectorOpen: true, inspectorTab: 'products', reviewExpanded: false });
  };

  const openFullscreen = async () => {
    if (!item.path || openingFullscreen) return;
    setOpeningFullscreen(true);
    try {
      const state = useStore.getState();
      const cachedPreview = state._previewData;
      let source = cachedPreview && samePath(state.ui.previewPath, item.path) && !cachedPreview.binary && !cachedPreview.truncated
        ? String(cachedPreview.content || '')
        : '';
      let mimeType = cachedPreview?.mimeType || item.mediaType || '';
      if (!source) {
        const res = state.sessionId
          ? await api.file(state.sessionId, item.path)
          : state.workspace
            ? await api.workspaceFile(state.workspace, item.path)
            : null;
        if (!res || res.binary || !res.content) {
          void state.openPreview(item.path);
          return;
        }
        source = res.content;
        mimeType = res.mimeType || mimeType;
      }
      state.setUi({
        sandboxModal: {
          source,
          title: item.title,
          fileName: item.filename || item.path,
          centerSvg: isSvgArtifactPath(item.path, mimeType)
        }
      });
    } catch {
      void useStore.getState().openPreview(item.path);
    } finally {
      setOpeningFullscreen(false);
    }
  };

  return (
    <article
      className={`artifact-card${previewing ? ' is-previewing' : ''}`}
      data-artifact-path={displayPath}
      data-artifact-kind={item.kindLabel}
      aria-label={`交付成果 ${item.title}`}
    >
      <span className="artifact-icon" aria-hidden="true">
        <ProcessKindIcon kind={metaIconKind} />
      </span>
      <div className="artifact-body">
        <div className="artifact-title-row">
          <span className="artifact-title" title={item.title}>{item.title}</span>
          <StatusPill tone={item.statusTone} size="sm" pulse={item.running} className="artifact-badge">
            {item.statusLabel}
          </StatusPill>
        </div>
        <div className="artifact-sub-row">
          <span className="artifact-path" title={displayPath}>{displayPath}</span>
          <span className="artifact-meta-fixed">{fixedMeta}</span>
        </div>
      </div>
      <div className="artifact-actions">
        <ActionButton
          size="xs"
          variant={previewing ? 'primary' : 'secondary'}
          className="artifact-preview-btn"
          label={previewing ? '预览中' : '预览'}
          title={previewing ? '已在右侧预览画布中打开' : `在预览画布打开 ${displayPath}`}
          onClick={openInPreview}
        />
        {fullscreenAllowed && (
          <ActionButton
            size="xs"
            variant="ghost"
            className="artifact-fullscreen-btn"
            label={openingFullscreen ? '打开中…' : '全屏'}
            disabled={openingFullscreen}
            title={`全屏交互预览 ${item.title}`}
            onClick={() => { void openFullscreen(); }}
          />
        )}
      </div>
    </article>
  );
}

export function TurnArtifactList({
  tools,
  runIds,
  changedFiles: directChangedFiles
}: {
  tools?: readonly ToolRow[] | null;
  runIds?: readonly string[] | null;
  changedFiles?: readonly ChangeFile[] | null;
}) {
  const sessionId = useStore((s) => s.sessionId);
  const matchedResult = useStore((s) => {
    if (!runIds || runIds.length === 0) return null;
    const rows = s.thread.rows;
    for (let i = rows.length - 1; i >= 0; i -= 1) {
      const row = rows[i];
      if (row.type !== 'result') continue;
      if (row.runIds.some((id) => runIds.includes(id))) return row as ResultRow;
    }
    return null;
  });

  const finishedPublishCount = useMemo(() => {
    let count = 0;
    for (const tool of tools || []) {
      if (String(tool?.name || '').toLowerCase() === 'publish_artifact') {
        const status = String(tool.status || '').toLowerCase();
        if (status !== 'running' && status !== 'pending' && status !== 'queued') count += 1;
      }
    }
    return count;
  }, [tools]);

  const products = useSessionWorkProducts(sessionId, finishedPublishCount);
  const changedFiles = directChangedFiles ?? matchedResult?.changedFiles;

  const artifacts = useMemo(
    () => collectTurnArtifacts({ tools, changedFiles, products }),
    [tools, changedFiles, products]
  );

  if (artifacts.length === 0) return null;
  return (
    <div className="turn-artifacts" role="region" aria-label="本轮交付成果">
      {artifacts.map((item) => (
        <InlineArtifactCard key={item.key} item={item} />
      ))}
    </div>
  );
}
