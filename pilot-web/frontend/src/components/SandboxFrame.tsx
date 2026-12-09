import { useEffect, useMemo, useRef, useState } from 'react';
import { Button } from '@astryxdesign/core/Button';
import { useStore } from '../store.js';
import { writeClipboard } from '../lib/clipboard.js';
import { tokenizeCodeLines } from '../lib/code-highlight.js';
import { sandboxDownloadFileName } from '../lib/content/content-format.js';
import { mountSandboxFrame, type SandboxMode, type SandboxMountHandle } from '../lib/content/sandbox-widget.js';
import { saveTextFile } from '../lib/transcript.js';

export interface SandboxFrameProps {
  source: string;
  title?: string;
  fileName?: string;
  mode?: SandboxMode;
  centerSvg?: boolean;
  showToolbar?: boolean;
  hideTitle?: boolean;
  initialView?: 'preview' | 'source';
  onFullscreen?: () => void;
  onShowSource?: () => void;
  className?: string;
}

/**
 * 统一的 React 安全沙箱视图包装器：
 * 底层完全复用 sandbox-widget.ts 的 mountSandboxFrame（同一 CSP、同一 postMessage 协议与主题同步），
 * 供 PreviewPanel、WorkProductsPanel 与全屏弹层共享，绝不维护第二套 iframe 逻辑。
 */
export function SandboxFrame({
  source,
  title = '交互预览',
  fileName,
  mode = 'inline',
  centerSvg = false,
  showToolbar = true,
  hideTitle = false,
  initialView = 'preview',
  onFullscreen,
  onShowSource,
  className = ''
}: SandboxFrameProps) {
  const [view, setView] = useState<'preview' | 'source'>(initialView);
  const [copied, setCopied] = useState(false);
  const hostRef = useRef<HTMLDivElement>(null);
  const handleRef = useRef<SandboxMountHandle | null>(null);
  const lastSourceRef = useRef<string | null>(null);
  const copyTimerRef = useRef<ReturnType<typeof setTimeout> | undefined>(undefined);
  const onShowSourceRef = useRef(onShowSource);
  onShowSourceRef.current = onShowSource;

  useEffect(() => { setView(initialView); }, [initialView]);
  useEffect(() => () => clearTimeout(copyTimerRef.current), []);

  useEffect(() => {
    const host = hostRef.current;
    if (!host) return;
    lastSourceRef.current = source;
    const handle = mountSandboxFrame(host, {
      source,
      title,
      mode,
      centerSvg,
      onShowSource: () => {
        if (onShowSourceRef.current) onShowSourceRef.current();
        else setView('source');
      }
    });
    handleRef.current = handle;
    return () => {
      handle.destroy();
      handleRef.current = null;
      lastSourceRef.current = null;
    };
  }, [mode, centerSvg]);

  useEffect(() => {
    if (handleRef.current) {
      handleRef.current.iframe.title = title || '交互组件预览';
    }
  }, [title]);

  useEffect(() => {
    if (handleRef.current && lastSourceRef.current !== source) {
      lastSourceRef.current = source;
      handleRef.current.setSource(source);
    }
  }, [source]);

  const lines = useMemo(() => (view === 'source' ? source.split(/\r\n|\r|\n/) : []), [source, view]);
  const tokens = useMemo(() => (view === 'source' && lines.length <= 2000 ? tokenizeCodeLines(lines, 'xml') : null), [view, lines]);
  const downloadName = fileName || sandboxDownloadFileName(title);

  const copySource = async () => {
    const ok = await writeClipboard(source);
    if (!ok) {
      useStore.getState().showNotice('复制失败，请手动选择源码');
      return;
    }
    setCopied(true);
    clearTimeout(copyTimerRef.current);
    copyTimerRef.current = setTimeout(() => setCopied(false), 1400);
  };

  const downloadHtml = async () => {
    if (saveTextFile(source, downloadName, document, 'text/html;charset=utf-8')) {
      useStore.getState().showNotice(`已下载 ${downloadName}`);
      return;
    }
    if (await writeClipboard(source)) {
      useStore.getState().showNotice('当前环境不支持直接下载，已复制 HTML 源码');
    } else {
      useStore.getState().showNotice('下载不可用，请手动复制源码');
    }
  };

  return (
    <div className={`pilot-sandbox-card is-${mode}${className ? ` ${className}` : ''}`}>
      {showToolbar && (
        <div className="pilot-sandbox-bar">
          {hideTitle ? (
            <span className="pilot-sandbox-title" aria-hidden="true" />
          ) : (
            <span className="pilot-sandbox-title" title={title}>{title}</span>
          )}
          <div className="pilot-sandbox-actions">
            <Button
              size="sm"
              variant="ghost"
              label={view === 'preview' ? '查看源码' : '交互视图'}
              onClick={() => setView((current) => (current === 'preview' ? 'source' : 'preview'))}
            />
            {onFullscreen && (
              <Button size="sm" variant="ghost" label="全屏" onClick={onFullscreen} />
            )}
            <Button size="sm" variant="ghost" label={copied ? '已复制' : '复制源码'} onClick={() => void copySource()} />
            <Button size="sm" variant="ghost" label="下载 .html" onClick={() => void downloadHtml()} />
          </div>
        </div>
      )}
      <div ref={hostRef} className={`pilot-sandbox-host is-${mode}`} hidden={view !== 'preview'} />
      {view === 'source' && (
        <pre className="pilot-sandbox-source">
          <code>
            {lines.map((line, index) => {
              const lineTokens = tokens ? tokens[index] : null;
              return (
                <span key={index} className="preview-source-line">
                  {lineTokens
                    ? lineTokens.map((tok, i) => (tok.kind === 'plain' ? tok.text : <span key={i} className={`tok-${tok.kind}`}>{tok.text}</span>))
                    : (line || '\u200b')}
                  {lineTokens && !line ? '\u200b' : null}
                </span>
              );
            })}
          </code>
        </pre>
      )}
    </div>
  );
}
