import { useEffect, useMemo, useRef, useState } from 'react';
import { useStore } from '../store.js';
import { writeClipboard } from '../lib/clipboard.js';
import { tokenizeCodeLines } from '../lib/code-highlight.js';
import { sandboxDownloadFileName } from '../lib/content/content-format.js';
import {
  mountSandboxFrame,
  readHostThemeSnapshot,
  type SandboxMode,
  type SandboxMountHandle
} from '../lib/content/sandbox-widget.js';
import { resolveTheme, subscribeSystemTheme, systemPrefersDark } from '../lib/theme.js';
import { saveTextFile } from '../lib/transcript.js';
import { ActionButton } from './ui/ActionButton.js';

export interface SandboxFrameProps {
  source: string;
  title?: string;
  fileName?: string;
  mode?: SandboxMode;
  centerSvg?: boolean;
  minHeight?: number;
  maxHeight?: number;
  showToolbar?: boolean;
  hideTitle?: boolean;
  initialView?: 'preview' | 'source';
  onOpenInPanel?: () => void;
  onFullscreen?: () => void;
  onShowSource?: () => void;
  onError?: (message: string) => void;
  className?: string;
}

export interface SandboxDownloadMeta {
  fileName: string;
  mimeType: string;
  label: string;
  isSvg: boolean;
  fallbackNotice: string;
}

/** 根据标题、文件名与源码特征推断 HTML / SVG 下载元数据（兼容 Windows 与 POSIX 路径）。 */
export function resolveSandboxDownloadMeta(options: {
  title?: string;
  fileName?: string;
  centerSvg?: boolean;
  source?: string;
}): SandboxDownloadMeta {
  const rawFile = String(options.fileName || '').trim();
  const baseName = rawFile ? (rawFile.split(/[\\/]/).pop() || '') : '';
  const trimmedSource = String(options.source || '').trim();
  const isHtmlDoc = /^(?:<!doctype\s+html|<html\b)/i.test(trimmedSource);
  const isSvg = Boolean(
    options.centerSvg
    || /\.svg$/i.test(baseName)
    || (!isHtmlDoc && /^(?:<\?xml\b[\s\S]*?\?>\s*)?<svg\b/i.test(trimmedSource))
  );

  let resolvedName = baseName;
  if (!resolvedName) {
    const htmlName = sandboxDownloadFileName(options.title);
    resolvedName = isSvg ? htmlName.replace(/\.html?$/i, '.svg') : htmlName;
  } else if (isSvg && !/\.svg$/i.test(resolvedName)) {
    const stem = resolvedName.replace(/\.html?$/i, '');
    resolvedName = `${stem || 'diagram'}.svg`;
  } else if (!isSvg && !/\.(?:html?|xhtml)$/i.test(resolvedName)) {
    resolvedName = `${resolvedName}.html`;
  }

  return {
    fileName: resolvedName,
    mimeType: isSvg ? 'image/svg+xml;charset=utf-8' : 'text/html;charset=utf-8',
    label: isSvg ? '下载 .svg' : '下载 .html',
    isSvg,
    fallbackNotice: isSvg ? '当前环境不支持直接下载，已复制 SVG 源码' : '当前环境不支持直接下载，已复制 HTML 源码'
  };
}

/** 渲染前轻量校验空源码与独立 SVG 语法结构，避免坏 SVG 静默空白。 */
export function detectSandboxSourceIssue(source: string, centerSvg = false): string {
  const trimmed = String(source || '').trim();
  if (!trimmed) return '画布源码为空，请检查生成内容或切源码排查';

  const isHtmlDoc = /^(?:<!doctype\s+html|<html\b)/i.test(trimmed);
  const isStandaloneSvg = !isHtmlDoc && (centerSvg || /^(?:<\?xml\b[\s\S]*?\?>\s*)?<svg\b/i.test(trimmed));
  if (!isStandaloneSvg) return '';

  if (!/<svg\b/i.test(trimmed)) return 'SVG 源码缺少根节点 <svg>，请切源码排查';
  if (!/<\/svg\s*>/i.test(trimmed) && !/<svg\b[^>]*\/>\s*$/i.test(trimmed)) {
    return 'SVG 标签未闭合，无法完整渲染';
  }
  if (typeof DOMParser !== 'undefined') {
    try {
      const doc = new DOMParser().parseFromString(trimmed, 'image/svg+xml');
      const parseError = doc.querySelector('parsererror');
      if (parseError) {
        const detail = String(parseError.textContent || '').replace(/\s+/g, ' ').trim().slice(0, 140);
        return detail ? `SVG 语法错误：${detail}` : 'SVG 语法解析失败，请切源码排查';
      }
    } catch {
      // 无 DOMParser 的非浏览器环境沿用结构校验结果
    }
  }
  return '';
}

/**
 * 统一的 React 安全沙箱视图包装器：
 * 底层复用 sandbox-widget.ts 的 mountSandboxFrame（严格 allow-scripts + CSP + postMessage 协议），
 * 补齐主题实时同步、SVG/HTML 下载识别与运行期/语法错误条，供各工作区视图共享。
 */
export function SandboxFrame({
  source,
  title = '交互预览',
  fileName,
  mode = 'inline',
  centerSvg = false,
  minHeight,
  maxHeight,
  showToolbar = true,
  hideTitle = false,
  initialView = 'preview',
  onOpenInPanel,
  onFullscreen,
  onShowSource,
  onError,
  className = ''
}: SandboxFrameProps) {
  const themeMode = useStore((state) => state.ui.themeMode);
  const accent = useStore((state) => state.ui.accent);
  const [systemDark, setSystemDark] = useState(() => systemPrefersDark());

  useEffect(() => {
    if (themeMode !== 'system') return;
    setSystemDark(systemPrefersDark());
    return subscribeSystemTheme(() => setSystemDark(systemPrefersDark()));
  }, [themeMode]);

  const resolvedTheme = resolveTheme(themeMode, systemDark);

  const [view, setView] = useState<'preview' | 'source'>(initialView);
  const [copied, setCopied] = useState(false);
  const [runtimeError, setRuntimeError] = useState('');
  const [reloadNonce, setReloadNonce] = useState(0);

  const hostRef = useRef<HTMLDivElement>(null);
  const handleRef = useRef<SandboxMountHandle | null>(null);
  const lastSourceRef = useRef<string | null>(null);
  const copyTimerRef = useRef<ReturnType<typeof setTimeout> | undefined>(undefined);
  const onShowSourceRef = useRef(onShowSource);
  const onErrorRef = useRef(onError);
  onShowSourceRef.current = onShowSource;
  onErrorRef.current = onError;

  const sourceIssue = useMemo(() => detectSandboxSourceIssue(source, centerSvg), [source, centerSvg]);
  const activeError = sourceIssue || runtimeError;

  useEffect(() => { setView(initialView); }, [initialView]);
  useEffect(() => { setRuntimeError(''); }, [source]);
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
      minHeight,
      maxHeight,
      onShowSource: () => {
        if (onShowSourceRef.current) onShowSourceRef.current();
        else setView('source');
      },
      onError: (message) => {
        setRuntimeError(message);
        onErrorRef.current?.(message);
      }
    });
    const onFrameLoad = () => handle.updateTheme();
    handle.iframe.addEventListener('load', onFrameLoad);
    handleRef.current = handle;
    return () => {
      handle.iframe.removeEventListener('load', onFrameLoad);
      handle.destroy();
      handleRef.current = null;
      lastSourceRef.current = null;
    };
  }, [mode, centerSvg, minHeight, maxHeight, reloadNonce]);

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

  // 主题、强调色或从源码切回预览时立即 + 下一帧同步最新 CSS 变量，避免明暗切换滞后。
  useEffect(() => {
    const handle = handleRef.current;
    if (!handle || view !== 'preview') return;
    const snapshot = readHostThemeSnapshot();
    if (snapshot.theme === resolvedTheme) {
      handle.updateTheme(snapshot);
    }
    const raf = requestAnimationFrame(() => {
      handleRef.current?.updateTheme();
    });
    return () => cancelAnimationFrame(raf);
  }, [resolvedTheme, accent, view]);

  const lines = useMemo(() => (view === 'source' ? source.split(/\r\n|\r|\n/) : []), [source, view]);
  const tokens = useMemo(() => (view === 'source' && lines.length <= 2000 ? tokenizeCodeLines(lines, 'xml') : null), [view, lines]);
  const downloadMeta = useMemo(
    () => resolveSandboxDownloadMeta({ title, fileName, centerSvg, source }),
    [title, fileName, centerSvg, source]
  );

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

  const downloadSource = async () => {
    if (saveTextFile(source, downloadMeta.fileName, document, downloadMeta.mimeType)) {
      useStore.getState().showNotice(`已下载 ${downloadMeta.fileName}`);
      return;
    }
    if (await writeClipboard(source)) {
      useStore.getState().showNotice(downloadMeta.fallbackNotice);
    } else {
      useStore.getState().showNotice('下载不可用，请手动复制源码');
    }
  };

  const openSourceForDebug = () => {
    if (onShowSourceRef.current) onShowSourceRef.current();
    else setView('source');
  };

  return (
    <div
      className={`pilot-sandbox-card is-${mode}${activeError ? ' has-error' : ''}${className ? ` ${className}` : ''}`}
      data-theme={resolvedTheme}
    >
      {showToolbar && (
        <div className="pilot-sandbox-bar">
          {hideTitle ? (
            <span className="pilot-sandbox-title" aria-hidden="true" />
          ) : (
            <span className="pilot-sandbox-title" title={title}>{title}</span>
          )}
          <div className="pilot-sandbox-actions">
            <ActionButton
              size="xs"
              variant="ghost"
              className="pilot-sandbox-action-btn"
              label={view === 'preview' ? '查看源码' : '返回预览'}
              title={view === 'preview' ? '切换查看源码' : '返回交互预览视图'}
              onClick={() => setView((current) => (current === 'preview' ? 'source' : 'preview'))}
            />
            {onOpenInPanel && (
              <ActionButton
                size="xs"
                variant="ghost"
                className="pilot-sandbox-action-btn"
                label="右侧打开"
                title="在右侧文件面板打开"
                onClick={onOpenInPanel}
              />
            )}
            {onFullscreen && (
              <ActionButton
                size="xs"
                variant="ghost"
                className="pilot-sandbox-action-btn"
                label="全屏"
                title={`全屏交互预览 ${title}`}
                onClick={onFullscreen}
              />
            )}
            <ActionButton
              size="xs"
              variant="ghost"
              className="pilot-sandbox-action-btn"
              label={copied ? '已复制' : '复制源码'}
              title="复制源码到剪贴板"
              onClick={() => void copySource()}
            />
            <ActionButton
              size="xs"
              variant="ghost"
              className="pilot-sandbox-action-btn"
              label={downloadMeta.label}
              title={`下载 ${downloadMeta.fileName}`}
              onClick={() => void downloadSource()}
            />
          </div>
        </div>
      )}
      {activeError && (
        <div className="pilot-sandbox-alert" role="alert">
          <span className="pilot-sandbox-alert-text" title={activeError}>{activeError}</span>
          <div className="pilot-sandbox-alert-actions">
            {runtimeError && !sourceIssue && view === 'preview' && (
              <ActionButton
                size="xs"
                variant="ghost"
                className="pilot-sandbox-alert-btn"
                label="重新运行"
                onClick={() => {
                  setRuntimeError('');
                  setReloadNonce((n) => n + 1);
                }}
              />
            )}
            <ActionButton
              size="xs"
              variant="secondary"
              className="pilot-sandbox-alert-btn"
              label={view === 'preview' ? '切源码排查' : '返回预览'}
              onClick={() => {
                if (view === 'preview') openSourceForDebug();
                else setView('preview');
              }}
            />
          </div>
        </div>
      )}
      <div
        ref={hostRef}
        className={`pilot-sandbox-host is-${mode}`}
        hidden={view !== 'preview' || Boolean(sourceIssue)}
      />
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
