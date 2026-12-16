import { lazy, Suspense } from 'react';
import type { UniversalStructuredPreview } from '../../types/api.js';
import type { RichOfficeKind } from './OfficeRichViewer.js';

const StructuredOfficeViewer = lazy(() => import('../inspector/StructuredOfficePreview.jsx'));
const OfficeRichViewer = lazy(() => import('./OfficeRichViewer.js'));

export function resolveRichOfficeKind(fileName?: string, structuredKind?: string): RichOfficeKind | null {
  if (structuredKind === 'docx' || structuredKind === 'xlsx' || structuredKind === 'pptx') {
    return structuredKind;
  }
  const base = (fileName || '').split(/[\\/]/).pop()?.split(/[?#]/)[0] ?? '';
  const dot = base.lastIndexOf('.');
  const ext = dot > 0 ? base.slice(dot + 1).toLowerCase() : '';
  if (ext === 'docx') return 'docx';
  if (ext === 'xlsx' || ext === 'xls') return 'xlsx';
  if (ext === 'pptx') return 'pptx';
  return null;
}

interface OfficePreviewProps {
  structured?: UniversalStructuredPreview | null;
  rawUrl?: string;
  cacheKey?: string;
  fileName?: string;
  kind?: string;
  fallbackText?: string;
  embedded?: boolean;
}

/** 跨表面统一 Office 预览入口（检查器 / IDE / 文件工作台 / 成果面板共用）。 */
export function OfficePreview({
  structured,
  rawUrl,
  cacheKey,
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
            cacheKey={cacheKey}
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
