import { useState } from 'react';
import { Button } from '@astryxdesign/core/Button';
import { errorInfo, humanizeError } from '../lib/errors.js';
import { writeClipboard } from '../lib/clipboard.js';
import type { ErrorBoundaryFallbackContext } from './ErrorBoundary.jsx';

/**
 * 应用根级错误恢复视图：使用 Astryx Button 原语提供重试、刷新与错误详情复制。
 */
export function RootErrorFallback({ error, reset, title }: ErrorBoundaryFallbackContext) {
  const [copyState, setCopyState] = useState<'idle' | 'ok' | 'fail'>('idle');
  const raw = error instanceof Error && error.stack ? error.stack : String(errorInfo(error).message || error || '');
  const view = humanizeError(error, {
    fallback: `「${title}」遇到未捕获的界面异常，本地已保存会话与文件不会丢失。`
  });
  const technical = view.detail || (raw && raw !== view.message ? raw : '');

  const handleCopy = async () => {
    const ok = await writeClipboard(raw);
    setCopyState(ok ? 'ok' : 'fail');
  };

  let copyLabel = '复制错误详情';
  if (copyState === 'ok') copyLabel = '已复制详情';

  return (
    <div className="root-error-shell" role="alert" aria-live="assertive">
      <section className="root-error-card">
        <div className="root-error-header">
          <span className="root-error-badge">界面异常恢复</span>
          <h1 className="root-error-title">{title}暂时不可用</h1>
        </div>
        <p className="root-error-copy">{view.message}</p>
        {technical && (
          <details className="panel-error-tech">
            <summary>查看技术详情</summary>
            <pre className="panel-error-detail">{technical}</pre>
          </details>
        )}
        <div className="panel-error-actions">
          <Button label="尝试恢复视图" variant="primary" size="md" onClick={reset} />
          <Button label="重新载入工作台" variant="secondary" size="md" onClick={() => window.location.reload()} />
          {raw && (
            <Button label={copyLabel} variant="ghost" size="md" onClick={() => { void handleCopy(); }} />
          )}
        </div>
        {copyState === 'fail' && (
          <p className="panel-error-copy">当前环境未授予剪贴板权限，请展开技术详情后手动复制。</p>
        )}
      </section>
    </div>
  );
}
