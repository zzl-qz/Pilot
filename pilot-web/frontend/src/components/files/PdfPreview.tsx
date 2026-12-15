import { lazy, Suspense } from 'react';

const PdfTextAnnotator = lazy(() =>
  import('./PdfTextAnnotator.js').then((m) => ({ default: m.PdfTextAnnotator }))
);

/** 跨表面统一 PDF 预览入口（检查器与 IDE 共用）。 */
export function PdfPreview({ url, name }: { url: string; name: string }) {
  return (
    <div className="upv-pdf-wrap">
      <Suspense fallback={<p className="panel-empty">正在初始化 PDF 批注阅读器…</p>}>
        <PdfTextAnnotator url={url} filePath={name} />
      </Suspense>
    </div>
  );
}
