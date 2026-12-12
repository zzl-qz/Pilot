import React from 'react';
import { errorInfo, humanizeError } from '../lib/errors.js';
import { writeClipboard } from '../lib/clipboard.js';
export type ErrorBoundaryFallbackContext = {
  error: unknown;
  reset: () => void;
  title: string;
};

type BoundaryProps = {
  name?: string;
  children?: React.ReactNode;
  onReset?: () => void;
  fallback?: React.ReactNode;
  fallbackRender?: (context: ErrorBoundaryFallbackContext) => React.ReactNode;
  retryLabel?: string;
};
type BoundaryState = { error: unknown; copyState: 'idle' | 'ok' | 'fail' };

/**
 * 局部错误边界：某个面板渲染炸了只废掉它自己，不要把整棵 React 树卸载成白屏。
 *
 * <p>没有它的时候，右栏「变更」里一个 TypeError 就会让 #root 变空——
 * 页面上什么都没了，日志也只留在控制台里，用户只能看到白屏。
 */
export class ErrorBoundary extends React.Component<BoundaryProps, BoundaryState> {
  constructor(props: BoundaryProps) {
    super(props);
    this.state = { error: null, copyState: 'idle' };
    this.reset = this.reset.bind(this);
    this.copyDetail = this.copyDetail.bind(this);
  }

  static getDerivedStateFromError(error: unknown): Partial<BoundaryState> {
    return { error, copyState: 'idle' };
  }

  componentDidCatch(error: Error, info: React.ErrorInfo) {
    console.error(`[ui] ${this.props.name || 'panel'} 渲染失败`, error, info?.componentStack || '');
  }

  reset() {
    this.setState({ error: null, copyState: 'idle' });
    this.props.onReset?.();
  }

  async copyDetail() {
    const { error } = this.state;
    const raw = error instanceof Error && error.stack ? error.stack : String(errorInfo(error).message || error || '');
    const ok = await writeClipboard(raw);
    this.setState({ copyState: ok ? 'ok' : 'fail' });
  }

  render() {
    const { error, copyState } = this.state;
    if (!error) {
      return this.props.children;
    }
    if (this.props.fallback) return this.props.fallback;
    const title = this.props.name || '当前面板';
    if (this.props.fallbackRender) {
      return this.props.fallbackRender({ error, reset: this.reset, title });
    }
    const raw = String(errorInfo(error).message || error || '');
    const view = humanizeError(error, { fallback: `「${title}」暂时遇到显示异常，不会影响已保存的对话与文件。` });
    const technical = view.detail || (raw && raw !== view.message ? raw : '');
    return (
      <div className="panel-error" role="alert">
        <p className="panel-error-title">{title}暂时不可用</p>
        <p className="panel-error-copy">{view.message}</p>
        {technical && (
          <details className="panel-error-tech">
            <summary>查看技术详情</summary>
            <pre className="panel-error-detail">{technical}</pre>
          </details>
        )}
        <div className="panel-error-actions">
          <button type="button" className="btn" onClick={this.reset}>{this.props.retryLabel || '重试'}</button>
          <button type="button" className="btn btn-ghost" onClick={() => window.location.reload()}>重新载入工作台</button>
          {raw && (
            <button type="button" className="btn btn-ghost" onClick={() => { void this.copyDetail(); }}>
              {copyState === 'ok' ? '已复制详情' : '复制错误详情'}
            </button>
          )}
        </div>
        {copyState === 'fail' && <p className="panel-error-copy">当前浏览器不允许自动复制，请展开技术详情后手动复制。</p>}
      </div>
    );
  }
}
