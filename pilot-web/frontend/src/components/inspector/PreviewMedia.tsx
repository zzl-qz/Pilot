import { lazy, Suspense } from 'react';
import type { UniversalStructuredPreview } from '../../types/api.js';

const PdfTextAnnotator = lazy(() =>
  import('../files/PdfTextAnnotator.js').then((m) => ({ default: m.PdfTextAnnotator }))
);
const StructuredOfficeViewer = lazy(() => import('./StructuredOfficePreview.jsx'));

export function PdfPreview({ url, name }: { url: string; name: string }) {
  return (
    <div className="upv-pdf-wrap">
      <Suspense fallback={<p className="panel-empty">正在初始化 PDF 批注阅读器…</p>}>
        <PdfTextAnnotator url={url} filePath={name} />
      </Suspense>
    </div>
  );
}

export function OfficePreview({ structured }: { structured: UniversalStructuredPreview }) {
  return (
    <Suspense fallback={<p className="panel-empty">正在加载文档预览…</p>}>
      <StructuredOfficeViewer structured={structured} />
    </Suspense>
  );
}
