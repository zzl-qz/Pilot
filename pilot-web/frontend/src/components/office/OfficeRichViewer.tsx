import { useCallback, useEffect, useState } from 'react';
import { createOfficeBufferCache, MAX_OFFICE_FILE_BYTES } from '../../lib/office/ooxml-zip.js';
import type { UniversalStructuredPreview } from '../../types/api.js';
import { StructuredDocumentView } from '../files/StructuredDocumentView.jsx';
import StructuredOfficeViewer from '../inspector/StructuredOfficePreview.jsx';
import { ActionButton } from '../ui/ActionButton.js';
import { EmptyState } from '../ui/EmptyState.js';
import { DocxRichViewer } from './DocxRichViewer.js';
import { PptxRichViewer } from './PptxRichViewer.js';
import { XlsxRichViewer } from './XlsxRichViewer.js';
import './office-rich-preview.css';

export type RichOfficeKind = 'docx' | 'xlsx' | 'pptx';

const bufferCache = createOfficeBufferCache();

function isZipMagic(buf: ArrayBuffer): boolean {
  if (buf.byteLength < 4) return false;
  const view = new Uint8Array(buf, 0, 4);
  return view[0] === 0x50 && view[1] === 0x4b && (view[2] === 0x03 || view[2] === 0x05 || view[2] === 0x07);
}

function isLegacyOle2Magic(buf: ArrayBuffer): boolean {
  if (buf.byteLength < 4) return false;
  const view = new Uint8Array(buf, 0, 4);
  return view[0] === 0xd0 && view[1] === 0xcf && view[2] === 0x11 && view[3] === 0xe0;
}

async function readBoundedResponseBuffer(res: Response, signal: AbortSignal): Promise<ArrayBuffer> {
  const lenHeader = Number(res.headers.get('content-length') ?? '0');
  if (Number.isFinite(lenHeader) && lenHeader > MAX_OFFICE_FILE_BYTES) {
    throw new Error('文档体积超过 30 MB 浏览器原样渲染上限');
  }
  if (!res.body || typeof res.body.getReader !== 'function') {
    const arr = await res.arrayBuffer();
    if (arr.byteLength > MAX_OFFICE_FILE_BYTES) {
      throw new Error('文档体积超过 30 MB 浏览器原样渲染上限');
    }
    return arr;
  }

  const reader = res.body.getReader();
  const chunks: Uint8Array[] = [];
  let total = 0;
  try {
    while (true) {
      if (signal.aborted) {
        await reader.cancel().catch(() => undefined);
        throw new Error('已取消加载');
      }
      const { done, value } = await reader.read();
      if (done) break;
      if (!value) continue;
      total += value.byteLength;
      if (total > MAX_OFFICE_FILE_BYTES) {
        await reader.cancel().catch(() => undefined);
        throw new Error('文档体积超过 30 MB 浏览器原样渲染上限');
      }
      chunks.push(value);
    }
  } finally {
    reader.releaseLock();
  }

  const merged = new Uint8Array(total);
  let offset = 0;
  for (const chunk of chunks) {
    merged.set(chunk, offset);
    offset += chunk.byteLength;
  }
  return merged.buffer;
}

interface OfficeRichViewerProps {
  kind: RichOfficeKind;
  rawUrl?: string;
  cacheKey?: string;
  fileName?: string;
  structured?: UniversalStructuredPreview | null;
  fallbackText?: string;
}

/**
 * 统一跨平台高保真 Office 预览器：
 * - 零 LibreOffice / 零系统外部进程依赖，Windows / macOS / Linux 渲染完全一致；
 * - 直接拉取 OOXML 原始二进制在浏览器端原样还原排版、主题色、合并单元格、内嵌图片与矢量版式；
 * - 绑定 URL/版本指纹、AbortController 与字节受限 LRU 缓存，消除快速切换文件时的跨文档竞态与内存膨胀；
 * - 遇到旧版二进制 .xls、加密文档或损坏包时，自动给出明确说明并无缝回退到结构化文本视图。
 */
function buildBufferCacheKey(rawUrl?: string, cacheKey?: string): string {
  if (!rawUrl) return '';
  return cacheKey ? `${rawUrl}#${cacheKey}` : rawUrl;
}

export default function OfficeRichViewer({
  kind,
  rawUrl,
  cacheKey,
  fileName,
  structured,
  fallbackText,
}: OfficeRichViewerProps) {
  const effectiveKey = buildBufferCacheKey(rawUrl, cacheKey);
  const [mode, setMode] = useState<'rich' | 'plain'>('rich');
  const [loaded, setLoaded] = useState<{ key: string; data: ArrayBuffer } | null>(() => {
    if (!effectiveKey) return null;
    const hit = bufferCache.get(effectiveKey);
    return hit ? { key: effectiveKey, data: hit } : null;
  });
  const [loading, setLoading] = useState(Boolean(effectiveKey && loaded?.key !== effectiveKey));
  const [degradeState, setDegradeState] = useState<{ key: string; reason: string } | null>(null);

  const hasFallback = Boolean(structured || (fallbackText && fallbackText.trim()));

  useEffect(() => {
    setMode('rich');
    setDegradeState(null);
    if (!rawUrl || !effectiveKey) {
      setLoaded(null);
      setLoading(false);
      setDegradeState({ key: '', reason: '当前预览对象未提供原始二进制文件地址，已切换为结构化视图。' });
      return;
    }
    const cached = bufferCache.get(effectiveKey);
    if (cached) {
      setLoaded({ key: effectiveKey, data: cached });
      setLoading(false);
      return;
    }

    const controller = new AbortController();
    setLoading(true);
    setLoaded(null);
    void (async () => {
      try {
        const res = await fetch(rawUrl, { signal: controller.signal, credentials: 'same-origin' });
        if (!res.ok) {
          throw new Error(`拉取原始文档失败（HTTP ${res.status}）`);
        }
        const arr = await readBoundedResponseBuffer(res, controller.signal);
        if (controller.signal.aborted) return;
        if (isLegacyOle2Magic(arr)) {
          throw new Error('检测到旧版二进制 Office（OLE2/.xls）或受密码保护文档，浏览器仅对 OOXML 原样渲染');
        }
        if (!isZipMagic(arr)) {
          throw new Error('文件内容不是有效的 OOXML 压缩包格式');
        }
        bufferCache.set(effectiveKey, arr);
        setLoaded({ key: effectiveKey, data: arr });
        setLoading(false);
      } catch (err) {
        if (controller.signal.aborted) return;
        const msg = err instanceof Error ? err.message : '加载原始 Office 文件失败';
        setDegradeState({ key: effectiveKey, reason: msg });
        setLoading(false);
      }
    })();

    return () => {
      controller.abort();
    };
  }, [rawUrl, effectiveKey]);

  const handleRenderError = useCallback(
    (msg: string) => {
      setDegradeState({ key: effectiveKey, reason: msg });
    },
    [effectiveKey],
  );

  const activeBuffer = loaded && loaded.key === effectiveKey ? loaded.data : null;
  const degradeReason = degradeState && degradeState.key === effectiveKey ? degradeState.reason : '';
  const isWaitingForCurrent = loading || (Boolean(effectiveKey) && !activeBuffer && !degradeReason);

  const renderFallback = () => {
    if (structured) return <StructuredOfficeViewer structured={structured} />;
    if (fallbackText && fallbackText.trim()) {
      return <StructuredDocumentView text={fallbackText} filename={fileName} />;
    }
    return (
      <div className="panel-empty">
        <EmptyState borderless title="无法预览该 Office 文档" description={degradeReason || '请点击「系统打开」或「下载」查看。'} />
      </div>
    );
  };

  if (mode === 'plain' && hasFallback) {
    return (
      <div className="office-rich-root">
        <div className="office-rich-banner">
          <span>当前为纯文本结构视图（便于快速复制纯文本）。</span>
          {activeBuffer && !degradeReason && (
            <ActionButton size="xs" variant="secondary" label="切回原样排版" onClick={() => setMode('rich')} />
          )}
        </div>
        {renderFallback()}
      </div>
    );
  }

  if (isWaitingForCurrent) {
    return <p className="panel-empty">正在加载原始文档用于高保真渲染…</p>;
  }

  if (degradeReason || !activeBuffer) {
    return (
      <div className="office-rich-root">
        {degradeReason && (
          <div className="office-rich-banner" role="status">
            <span>{`已自动回退到结构化视图：${degradeReason}`}</span>
          </div>
        )}
        {renderFallback()}
      </div>
    );
  }

  return (
    <div className="office-rich-root">
      {hasFallback && (
        <div className="office-rich-banner">
          <span>高保真原样排版（零外部依赖 · Windows / macOS / Linux 一致）</span>
          <ActionButton size="xs" variant="ghost" label="纯文本结构" onClick={() => setMode('plain')} />
        </div>
      )}
      {kind === 'docx' && (
        <DocxRichViewer key={effectiveKey} data={activeBuffer} fileName={fileName} onRenderError={handleRenderError} />
      )}
      {kind === 'xlsx' && (
        <XlsxRichViewer
          key={effectiveKey}
          data={activeBuffer}
          fallbackSheets={structured?.sheets ?? undefined}
          onRenderError={handleRenderError}
        />
      )}
      {kind === 'pptx' && <PptxRichViewer key={effectiveKey} data={activeBuffer} onRenderError={handleRenderError} />}
    </div>
  );
}
