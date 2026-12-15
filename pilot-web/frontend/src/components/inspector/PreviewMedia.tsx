import { lazy, Suspense } from 'react';
import type { UniversalStructuredPreview } from '../../types/api.js';
import type { RichOfficeKind } from '../office/OfficeRichViewer.js';

const PdfTextAnnotator = lazy(() =>
  import('../files/PdfTextAnnotator.js').then((m) => ({ default: m.PdfTextAnnotator }))
);
const StructuredOfficeViewer = lazy(() => import('./StructuredOfficePreview.jsx'));
const OfficeRichViewer = lazy(() => import('../office/OfficeRichViewer.js'));

export function resolveRichOfficeKind(fileName?: string, structuredKind?: string): RichOfficeKind | null {
  if (structuredKind === 'docx' || structuredKind === 'xlsx' || structuredKind === 'pptx') {
    return structuredKind;
  }
  const ext = (fileName || '').split('.').pop()?.toLowerCase() ?? '';
  if (ext === 'docx') return 'docx';
  if (ext === 'xlsx' || ext === 'xls') return 'xlsx';
  if (ext === 'pptx') return 'pptx';
  return null;
}

export function PdfPreview({ url, name }: { url: string; name: string }) {
  return (
    <div className="upv-pdf-wrap">
      <Suspense fallback={<p className="panel-empty">正在初始化 PDF 批注阅读器…</p>}>
        <PdfTextAnnotator url={url} filePath={name} />
      </Suspense>
    </div>
  );
}

export interface OfficePreviewProps {
  structured?: UniversalStructuredPreview | null;
  rawUrl?: string;
  fileName?: string;
  kind?: string;
  fallbackText?: string;
  embedded?: boolean;
}

export function OfficePreview({
  structured,
  rawUrl,
  fileName,
  kind,
  fallbackText,
  embedded = false,
}: OfficePreviewProps) {
  const richKind = resolveRichOfficeKind(fileName, kind || structured?.kind);
  if (richKind && rawUrl) {
    return (
      <div className={embedded ? 'office-rich-embedded' : 'upv-pdf-wrap'}>
        <Suspense fallback={<p className="panel-empty">正在初始化高保真文档渲染引擎…</p>}>
          <OfficeRichViewer
            kind={richKind}
            rawUrl={rawUrl}
            fileName={fileName}
            structured={structured}
            fallbackText={fallbackText}
          />
        </Suspense>
      </div>
    );
  }
  if (!structured) {
    return <p className="panel-empty">暂无可展示的文档预览内容。</p>;
  }
  return (
    <Suspense fallback={<p className="panel-empty">正在加载文档预览…</p>}>
      <StructuredOfficeViewer structured={structured} />
    </Suspense>
  );
}
