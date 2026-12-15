import { useCallback, useEffect, useState } from 'react';
import { MAX_OFFICE_FILE_BYTES } from '../../lib/office/ooxml-zip.js';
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

const MAX_CACHED_BUFFERS = 6;
const bufferCache = new Map<string, ArrayBuffer>();

function getCachedBuffer(url: string): ArrayBuffer | undefined {
  const hit = bufferCache.get(url);
  if (!hit) return undefined;
  bufferCache.delete(url);
  bufferCache.set(url, hit);
  return hit;
}

function setCachedBuffer(url: string, data: ArrayBuffer) {
  if (bufferCache.has(url)) bufferCache.delete(url);
  bufferCache.set(url, data);
  while (bufferCache.size > MAX_CACHED_BUFFERS) {
    const oldest = bufferCache.keys().next().value;
    if (oldest !== undefined) bufferCache.delete(oldest);
  }
}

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

export function detectRichOfficeKind(
  fileName?: string,
  structuredKind?: string,
): RichOfficeKind | null {
  if (structuredKind === 'docx' || structuredKind === 'xlsx' || structuredKind === 'pptx') {
    return structuredKind;
  }
  const ext = (fileName || '').split('.').pop()?.toLowerCase() ?? '';
  if (ext === 'docx') return 'docx';
  if (ext === 'xlsx' || ext === 'xls') return 'xlsx';
  if (ext === 'pptx') return 'pptx';
  return null;
}

interface OfficeRichViewerProps {
  kind: RichOfficeKind;
  rawUrl?: string;
  fileName?: string;
  structured?: UniversalStructuredPreview | null;
  fallbackText?: string;
}

/**
 * 统一跨平台高保真 Office 预览器：
 * - 零 LibreOffice / 零系统外部进程依赖，Windows / macOS / Linux 渲染完全一致；
 * - 直接拉取 OOXML 原始二进制在浏览器端原样还原排版、主题色、合并单元格、内嵌图片与矢量版式；
 * - 遇到旧版二进制 .xls、加密文档或损坏包时，自动给出明确说明并无缝回退到结构化文本视图。
 */
export default function OfficeRichViewer({
  kind,
  rawUrl,
  fileName,
  structured,
  fallbackText,
}: OfficeRichViewerProps) {
  const [mode, setMode] = useState<'rich' | 'plain'>('rich');
  const [buffer, setBuffer] = useState<ArrayBuffer | null>(() => (rawUrl ? getCachedBuffer(rawUrl) ?? null : null));
  const [loading, setLoading] = useState(Boolean(rawUrl && !buffer));
  const [degradeReason, setDegradeReason] = useState('');

  const hasFallback = Boolean(structured || (fallbackText && fallbackText.trim()));

  useEffect(() => {
    setMode('rich');
    setDegradeReason('');
    if (!rawUrl) {
      setBuffer(null);
      setLoading(false);
      setDegradeReason('当前预览对象未提供原始二进制文件地址，已切换为结构化视图。');
      return;
    }
    const cached = getCachedBuffer(rawUrl);
    if (cached) {
      setBuffer(cached);
      setLoading(false);
      return;
    }

    const controller = new AbortController();
    setLoading(true);
    setBuffer(null);
    void (async () => {
      try {
        const res = await fetch(rawUrl, { signal: controller.signal, credentials: 'same-origin' });
        if (!res.ok) {
          throw new Error(`拉取原始文档失败（HTTP ${res.status}）`);
        }
        const lenHeader = Number(res.headers.get('content-length') ?? '0');
        if (lenHeader > MAX_OFFICE_FILE_BYTES) {
          throw new Error('文档体积超过 30 MB 浏览器原样渲染上限');
        }
        const arr = await res.arrayBuffer();
        if (controller.signal.aborted) return;
        if (arr.byteLength > MAX_OFFICE_FILE_BYTES) {
          throw new Error('文档体积超过 30 MB 浏览器原样渲染上限');
        }
        if (isLegacyOle2Magic(arr)) {
          throw new Error('检测到旧版二进制 Office（OLE2/.xls）或受密码保护文档，浏览器仅对 OOXML 原样渲染');
        }
        if (!isZipMagic(arr)) {
          throw new Error('文件内容不是有效的 OOXML 压缩包格式');
        }
        setCachedBuffer(rawUrl, arr);
        setBuffer(arr);
        setLoading(false);
      } catch (err) {
        if (controller.signal.aborted) return;
        const msg = err instanceof Error ? err.message : '加载原始 Office 文件失败';
        setDegradeReason(msg);
        setLoading(false);
      }
    })();

    return () => {
      controller.abort();
    };
  }, [rawUrl]);

  const handleRenderError = useCallback((msg: string) => {
    setDegradeReason(msg);
  }, []);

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
          {buffer && !degradeReason && (
            <ActionButton size="xs" variant="secondary" label="切回原样排版" onClick={() => setMode('rich')} />
          )}
        </div>
        {renderFallback()}
      </div>
    );
  }

  if (loading) {
    return <p className="panel-empty">正在加载原始文档用于高保真渲染…</p>;
  }

  if (degradeReason || !buffer) {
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
      {kind === 'docx' && <DocxRichViewer data={buffer} fileName={fileName} onRenderError={handleRenderError} />}
      {kind === 'xlsx' && (
        <XlsxRichViewer
          data={buffer}
          fallbackSheets={structured?.sheets ?? undefined}
          onRenderError={handleRenderError}
        />
      )}
      {kind === 'pptx' && <PptxRichViewer data={buffer} onRenderError={handleRenderError} />}
    </div>
  );
}
