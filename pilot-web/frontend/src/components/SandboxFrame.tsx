import { useEffect, useMemo, useRef, useState } from 'react';
import { useStore } from '../store.js';
import { writeClipboard } from '../lib/clipboard.js';
import { tokenizeCodeLines } from '../lib/code-highlight.js';
import { sandboxDownloadFileName } from '../lib/content/content-format.js';
import {
  SANDBOX_CHANNEL,
  mountSandboxFrame,
  readHostThemeSnapshot,
  type SandboxMode,
  type SandboxMountHandle
} from '../lib/content/sandbox-widget.js';
import { resolveTheme, subscribeSystemTheme, systemPrefersDark } from '../lib/theme.js';
import { saveTextFile } from '../lib/transcript.js';
import {
  isCommentEnterSubmit,
  sendUnifiedAnnotationToComposer,
  stripControlChars,
  type SandboxAnnotateEvent,
  type SandboxUserActionEvent,
  type UnifiedAnnotation
} from '../lib/unified-annotations.js';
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
  onUserAction?: (action: SandboxUserActionEvent) => void;
  onAnnotate?: (annotation: SandboxAnnotateEvent) => void;
  className?: string;
}

const MAX_SANDBOX_QUOTE = 2000;
const MAX_SANDBOX_PAYLOAD_BYTES = 16 * 1024;
const BRIDGE_TAG_MARKER = 'data-pilot-interactive-bridge';
const TAG_ATTRS_SRC = '[^>"\']*(?:(?:"[^"]*"|\'[^\']*\')[^>"\']*)*';
const LEADING_PROLOG_RE = new RegExp(`^[\\uFEFF\\s]*(?:(?:<!--[\\s\\S]*?-->|<!doctype\\s+html${TAG_ATTRS_SRC}>)[\\uFEFF\\s]*)*`, 'i');
const OPENING_HTML_RE = new RegExp(`^<html\\b${TAG_ATTRS_SRC}>`, 'i');
const SPACE_OR_COMMENT_RE = /^\s*(?:<!--[\s\S]*?-->\s*)*/;
const OPENING_HEAD_RE = new RegExp(`^<head\\b${TAG_ATTRS_SRC}>`, 'i');

type ParsedSandboxInteractiveMessage =
  | ({ type: 'action' } & SandboxUserActionEvent)
  | { type: 'annotate'; quote: string; selector: string; mode: 'comment' | 'quote' };

function utf8ByteLength(text: string): number {
  return typeof TextEncoder !== 'undefined' ? new TextEncoder().encode(text).length : text.length;
}

function sanitizePayloadValue(value: unknown, depth = 0): unknown {
  if (depth > 6 || value === null || value === undefined) return value ?? null;
  if (typeof value === 'string') return stripControlChars(value);
  if (typeof value === 'number') return Number.isFinite(value) ? value : null;
  if (typeof value === 'boolean') return value;
  if (Array.isArray(value)) return value.slice(0, 200).map((item) => sanitizePayloadValue(item, depth + 1));
  if (typeof value === 'object') {
    const out: Record<string, unknown> = {};
    for (const [k, v] of Object.entries(value as Record<string, unknown>).slice(0, 100)) {
      const cleanKey = stripControlChars(k).slice(0, 120);
      if (cleanKey) out[cleanKey] = sanitizePayloadValue(v, depth + 1);
    }
    return out;
  }
  return stripControlChars(String(value));
}

/** 构造注入沙箱内的交互回调与正文划选批注脚本（pilot.sandbox.v1）。 */
export function buildSandboxInteractiveBridgeScript(): string {
  return `<script ${BRIDGE_TAG_MARKER}>(function(){
var CH=${JSON.stringify(SANDBOX_CHANNEL)},CTRL=/[\\u0000-\\u0008\\u000b\\u000c\\u000e-\\u001f\\u007f]+/g;
function clean(v,max){return String(v==null?'':v).replace(CTRL,'').trim().slice(0,max);}
function post(m){try{if(window.parent&&window.parent!==window){window.parent.postMessage(Object.assign({channel:CH},m),'*');return true;}}catch(_){}return false;}
window.pilotEmitAction=function(action,payload,label){
  var a=clean(action,120);if(!a)return false;
  var l=clean(label==null?a:label,200)||a,s='';
  try{s=JSON.stringify(payload===undefined?null:payload);}catch(_){return false;}
  if(s&&s.length>${MAX_SANDBOX_PAYLOAD_BYTES})return false;
  return post({type:'action',action:a,label:l,payload:payload===undefined?null:payload});
};
function selectorOf(n){
  var el=n&&n.nodeType===1?n:n&&n.parentElement,p=[],d=0;
  while(el&&el!==document.body&&el!==document.documentElement&&d<4){
    var tag=el.tagName.toLowerCase();
    if(el.id){p.unshift('#'+clean(el.id,60));break;}
    var i=1,s=el.previousElementSibling;while(s){if(s.tagName===el.tagName)i++;s=s.previousElementSibling;}
    p.unshift(tag+':nth-of-type('+i+')');el=el.parentElement;d++;
  }
  return clean(p.join(' > '),240);
}
var pill=null,lastQuote='',lastSel='';
function hidePill(){if(pill)pill.style.display='none';}
function ensurePill(){
  if(pill||!document.body)return pill;
  pill=document.createElement('div');pill.setAttribute('data-pilot-select-pill','1');
  pill.style.cssText='position:fixed;z-index:2147483647;display:none;gap:4px;padding:4px 6px;border-radius:8px;border:1px solid var(--pilot-line);background:var(--pilot-panel);color:var(--pilot-ink);font:12px/1.2 var(--pilot-sans);align-items:center;';
  function mkBtn(t,mode){
    var b=document.createElement('button');b.type='button';b.textContent=t;
    b.style.cssText='border:1px solid var(--pilot-line);background:var(--pilot-panel-2);color:var(--pilot-ink);border-radius:6px;padding:3px 8px;cursor:pointer;font:12px/1.2 var(--pilot-sans);';
    b.addEventListener('mousedown',function(e){e.preventDefault();e.stopPropagation();});
    b.addEventListener('click',function(e){
      e.preventDefault();e.stopPropagation();
      if(lastQuote)post({type:'annotate',quote:lastQuote,selector:lastSel,mode:mode});
      hidePill();
      if(mode==='quote'){try{window.getSelection()&&window.getSelection().removeAllRanges();}catch(_){}}
    });
    return b;
  }
  pill.appendChild(mkBtn('引用','quote'));pill.appendChild(mkBtn('批注','comment'));
  document.body.appendChild(pill);return pill;
}
document.addEventListener('mouseup',function(ev){
  if(pill&&ev.target&&pill.contains(ev.target))return;
  var t=ev.target;if(t&&(t.tagName==='INPUT'||t.tagName==='TEXTAREA'))return;
  var sel=window.getSelection&&window.getSelection();
  if(!sel||sel.isCollapsed||sel.rangeCount===0){hidePill();return;}
  var q=clean(sel.toString(),${MAX_SANDBOX_QUOTE});if(!q){hidePill();return;}
  lastQuote=q;lastSel=selectorOf(sel.anchorNode);
  var box=ensurePill();if(!box)return;
  var r=sel.getRangeAt(0).getBoundingClientRect();
  box.style.display='inline-flex';
  box.style.left=Math.round(Math.max(8,Math.min(window.innerWidth-128,r.left)))+'px';
  box.style.top=Math.round(Math.max(8,r.top>40?r.top-36:Math.min(window.innerHeight-40,r.bottom+6)))+'px';
});
document.addEventListener('mousedown',function(ev){if(pill&&ev.target&&!pill.contains(ev.target))hidePill();});
document.addEventListener('keydown',function(ev){if(ev.key==='Escape')hidePill();});
})();</script>`;
}

/** 安全地向待渲染 HTML 注入交互回调脚本：保证 sandbox-widget 的 CSP 始终位于最前。 */
export function injectSandboxInteractiveBridge(rawSource: string): string {
  const source = String(rawSource || '');
  if (!source.trim() || source.includes(BRIDGE_TAG_MARKER)) return source;
  const bridge = buildSandboxInteractiveBridgeScript();
  const prolog = source.match(LEADING_PROLOG_RE)?.[0] || '';
  const afterProlog = source.slice(prolog.length);
  const htmlMatch = afterProlog.match(OPENING_HTML_RE);
  if (htmlMatch) {
    const afterHtml = afterProlog.slice(htmlMatch[0].length);
    const gap = afterHtml.match(SPACE_OR_COMMENT_RE)?.[0] || '';
    const afterGap = afterHtml.slice(gap.length);
    const headMatch = afterGap.match(OPENING_HEAD_RE);
    if (headMatch) return `${prolog}${htmlMatch[0]}${gap}${headMatch[0]}${bridge}${afterGap.slice(headMatch[0].length)}`;
    return `${prolog}${htmlMatch[0]}<head>${bridge}</head>${afterHtml}`;
  }
  if (/^(?:<\?xml\b[\s\S]*?\?>\s*)?<svg\b/i.test(source.trim())) return `${source}${bridge}`;
  return `${bridge}${source}`;
}

/** 严格校验来自沙箱 iframe 的交互回调与划选批注消息（同 iframe 源 + opaque origin + 长度/控制字符限制）。 */
export function parseSandboxInteractiveMessage(
  event: { source: unknown; origin: string; data: unknown },
  expectedSource: unknown
): ParsedSandboxInteractiveMessage | null {
  if (!expectedSource || event.source !== expectedSource || event.origin !== 'null') return null;
  const raw = event.data;
  if (!raw || typeof raw !== 'object' || Array.isArray(raw)) return null;
  const data = raw as Record<string, unknown>;
  if (data.channel !== SANDBOX_CHANNEL) return null;
  if (data.type === 'action') {
    const action = stripControlChars(typeof data.action === 'string' ? data.action : '').trim().slice(0, 120);
    if (!action) return null;
    const label = stripControlChars(typeof data.label === 'string' ? data.label : '').trim().slice(0, 200) || action;
    const payload = sanitizePayloadValue(data.payload);
    let serialized = '';
    try { serialized = JSON.stringify(payload); } catch (err) { void err; return null; }
    if (utf8ByteLength(serialized || '') > MAX_SANDBOX_PAYLOAD_BYTES) return null;
    return { type: 'action', action, label, payload };
  }
  if (data.type === 'annotate') {
    if (data.mode !== 'quote' && data.mode !== 'comment') return null;
    const quote = stripControlChars(typeof data.quote === 'string' ? data.quote : '').trim().slice(0, MAX_SANDBOX_QUOTE);
    if (!quote) return null;
    const selector = stripControlChars(typeof data.selector === 'string' ? data.selector : '').trim().slice(0, 240);
    return { type: 'annotate', quote, selector, mode: data.mode };
  }
  return null;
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
  source, title = '交互预览', fileName, mode = 'inline', centerSvg = false,
  minHeight, maxHeight, showToolbar = true, hideTitle = false, initialView = 'preview',
  onOpenInPanel, onFullscreen, onShowSource, onError, onUserAction, onAnnotate, className = ''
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
  const [capturedAction, setCapturedAction] = useState<SandboxUserActionEvent | null>(null);
  const [pendingAnnotation, setPendingAnnotation] = useState<{ quote: string; selector: string } | null>(null);
  const [commentDraft, setCommentDraft] = useState('');

  const hostRef = useRef<HTMLDivElement>(null);
  const handleRef = useRef<SandboxMountHandle | null>(null);
  const lastSourceRef = useRef<string | null>(null);
  const copyTimerRef = useRef<ReturnType<typeof setTimeout> | undefined>(undefined);
  const commentInputRef = useRef<HTMLInputElement>(null);
  const composingRef = useRef(false);
  const compositionEndedAtRef = useRef(0);
  const cbRef = useRef({ onShowSource, onError, onUserAction, onAnnotate, title, fileName });
  cbRef.current = { onShowSource, onError, onUserAction, onAnnotate, title, fileName };

  const sourceIssue = useMemo(() => detectSandboxSourceIssue(source, centerSvg), [source, centerSvg]);
  const augmentedSource = useMemo(() => (sourceIssue ? source : injectSandboxInteractiveBridge(source)), [source, sourceIssue]);
  const activeError = sourceIssue || runtimeError;

  useEffect(() => { setView(initialView); }, [initialView]);
  useEffect(() => { setRuntimeError(''); setCapturedAction(null); setPendingAnnotation(null); setCommentDraft(''); }, [source]);
  useEffect(() => () => clearTimeout(copyTimerRef.current), []);

  useEffect(() => {
    const host = hostRef.current;
    if (!host) return;
    lastSourceRef.current = augmentedSource;
    const handle = mountSandboxFrame(host, {
      source: augmentedSource, title, mode, centerSvg, minHeight, maxHeight,
      onShowSource: () => {
        if (cbRef.current.onShowSource) cbRef.current.onShowSource();
        else setView('source');
      },
      onError: (message) => {
        setRuntimeError(message);
        cbRef.current.onError?.(message);
      }
    });
    const onFrameLoad = () => handle.updateTheme();
    const onInteractiveMessage = (event: MessageEvent) => {
      const parsed = parseSandboxInteractiveMessage(event, handle.iframe.contentWindow);
      if (!parsed) return;
      if (parsed.type === 'action') {
        const nextAction = { action: parsed.action, label: parsed.label, payload: parsed.payload };
        setCapturedAction(nextAction);
        cbRef.current.onUserAction?.(nextAction);
        return;
      }
      if (parsed.mode === 'quote') {
        if (cbRef.current.onAnnotate) {
          cbRef.current.onAnnotate({ quote: parsed.quote, selector: parsed.selector, comment: '', mode: 'quote' });
        } else {
          const item: UnifiedAnnotation = {
            kind: 'html', title: cbRef.current.title || 'HTML 产物', path: cbRef.current.fileName,
            quote: parsed.quote, selector: parsed.selector, mode: 'quote'
          };
          sendUnifiedAnnotationToComposer(item, { notice: '已引用 HTML 预览片段到对话' });
        }
        return;
      }
      setPendingAnnotation({ quote: parsed.quote, selector: parsed.selector });
      setCommentDraft('');
      if (typeof requestAnimationFrame === 'function') requestAnimationFrame(() => commentInputRef.current?.focus());
    };
    handle.iframe.addEventListener('load', onFrameLoad);
    if (typeof window !== 'undefined') window.addEventListener('message', onInteractiveMessage);
    handleRef.current = handle;
    return () => {
      handle.iframe.removeEventListener('load', onFrameLoad);
      if (typeof window !== 'undefined') window.removeEventListener('message', onInteractiveMessage);
      handle.destroy();
      handleRef.current = null;
      lastSourceRef.current = null;
    };
  }, [mode, centerSvg, minHeight, maxHeight, reloadNonce]);

  useEffect(() => {
    if (handleRef.current) handleRef.current.iframe.title = title || '交互组件预览';
  }, [title]);

  useEffect(() => {
    if (handleRef.current && lastSourceRef.current !== augmentedSource) {
      lastSourceRef.current = augmentedSource;
      handleRef.current.setSource(augmentedSource);
    }
  }, [augmentedSource]);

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
    if (cbRef.current.onShowSource) cbRef.current.onShowSource();
    else setView('source');
  };

  const sendCapturedActionToChat = () => {
    if (!capturedAction) return;
    let payloadText = '';
    try { payloadText = capturedAction.payload == null ? '' : JSON.stringify(capturedAction.payload); } catch (err) { void err; }
    const quote = payloadText ? `${capturedAction.label} (${capturedAction.action}): ${payloadText}` : `${capturedAction.label} (${capturedAction.action})`;
    const item: UnifiedAnnotation = {
      kind: 'html', title: title || 'HTML 产物', path: fileName,
      quote: quote.slice(0, MAX_SANDBOX_QUOTE), comment: `触发交互操作：${capturedAction.label}`, mode: 'comment'
    };
    const res = sendUnifiedAnnotationToComposer(item, { notice: `已将交互操作「${capturedAction.label}」发回对话` });
    if (res.sent) setCapturedAction(null);
  };

  const submitInlineAnnotation = () => {
    const trimmed = commentDraft.trim();
    if (!pendingAnnotation || !trimmed) return;
    if (cbRef.current.onAnnotate) {
      cbRef.current.onAnnotate({ quote: pendingAnnotation.quote, selector: pendingAnnotation.selector, comment: trimmed, mode: 'comment' });
    } else {
      const item: UnifiedAnnotation = {
        kind: 'html', title: title || 'HTML 产物', path: fileName,
        quote: pendingAnnotation.quote, selector: pendingAnnotation.selector, comment: trimmed, mode: 'comment'
      };
      sendUnifiedAnnotationToComposer(item, { notice: '已将 HTML 批注填入对话输入框' });
    }
    setPendingAnnotation(null);
    setCommentDraft('');
  };

  return (
    <div
      className={`pilot-sandbox-card is-${mode}${activeError ? ' has-error' : ''}${className ? ` ${className}` : ''}`}
      data-theme={resolvedTheme}
    >
      {showToolbar && (
        <div className="pilot-sandbox-bar">
          {hideTitle ? <span className="pilot-sandbox-title" aria-hidden="true" /> : <span className="pilot-sandbox-title" title={title}>{title}</span>}
          <div className="pilot-sandbox-actions">
            <ActionButton size="xs" variant="ghost" className="pilot-sandbox-action-btn" label={view === 'preview' ? '查看源码' : '返回预览'} title={view === 'preview' ? '切换查看源码' : '返回交互预览视图'} onClick={() => setView((current) => (current === 'preview' ? 'source' : 'preview'))} />
            {onOpenInPanel && <ActionButton size="xs" variant="ghost" className="pilot-sandbox-action-btn" label="右侧打开" title="在右侧文件面板打开" onClick={onOpenInPanel} />}
            {onFullscreen && <ActionButton size="xs" variant="ghost" className="pilot-sandbox-action-btn" label="全屏" title={`全屏交互预览 ${title}`} onClick={onFullscreen} />}
            <ActionButton size="xs" variant="ghost" className="pilot-sandbox-action-btn" label={copied ? '已复制' : '复制源码'} title="复制源码到剪贴板" onClick={() => void copySource()} />
            <ActionButton size="xs" variant="ghost" className="pilot-sandbox-action-btn" label={downloadMeta.label} title={`下载 ${downloadMeta.fileName}`} onClick={() => void downloadSource()} />
          </div>
        </div>
      )}
      {activeError && (
        <div className="pilot-sandbox-alert" role="alert">
          <span className="pilot-sandbox-alert-text" title={activeError}>{activeError}</span>
          <div className="pilot-sandbox-alert-actions">
            {runtimeError && !sourceIssue && view === 'preview' && (
              <ActionButton size="xs" variant="ghost" className="pilot-sandbox-alert-btn" label="重新运行" onClick={() => { setRuntimeError(''); setReloadNonce((n) => n + 1); }} />
            )}
            <ActionButton size="xs" variant="secondary" className="pilot-sandbox-alert-btn" label={view === 'preview' ? '切源码排查' : '返回预览'} onClick={() => { if (view === 'preview') openSourceForDebug(); else setView('preview'); }} />
          </div>
        </div>
      )}
      <div ref={hostRef} className={`pilot-sandbox-host is-${mode}`} hidden={view !== 'preview' || Boolean(sourceIssue)} />
      {view === 'preview' && capturedAction && (
        <div
          className="pilot-sandbox-feedback"
          role="status"
          style={{
            display: 'flex', flexWrap: 'wrap', alignItems: 'center', justifyContent: 'space-between', gap: 'var(--space-2)',
            padding: 'var(--space-2) var(--space-3)', borderTop: '1px solid var(--border-subtle)',
            background: 'var(--surface-subtle)', color: 'var(--ink-secondary)', fontSize: 'var(--text-sm)'
          }}
        >
          <span style={{ minWidth: 0, overflow: 'hidden', textOverflow: 'ellipsis', whiteSpace: 'nowrap' }}>
            交互操作已捕获：{capturedAction.label}
          </span>
          <div className="pilot-sandbox-actions">
            <ActionButton size="xs" variant="primary" className="pilot-sandbox-action-btn" label="发回对话" onClick={sendCapturedActionToChat} />
            <ActionButton size="xs" variant="ghost" className="pilot-sandbox-action-btn" label="忽略" onClick={() => setCapturedAction(null)} />
          </div>
        </div>
      )}
      {view === 'preview' && pendingAnnotation && (
        <div
          className="pilot-sandbox-annotate-bar"
          role="region"
          aria-label="HTML 预览划选批注"
          style={{
            display: 'flex', flexDirection: 'column', gap: 'var(--space-2)',
            padding: 'var(--space-2) var(--space-3)', borderTop: '1px solid var(--accent-border)',
            background: 'var(--accent-surface-solid)', fontSize: 'var(--text-sm)'
          }}
        >
          <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', gap: 'var(--space-2)', color: 'var(--ink-secondary)' }}>
            <span style={{ overflow: 'hidden', textOverflow: 'ellipsis', whiteSpace: 'nowrap', minWidth: 0 }}>
              摘录：{pendingAnnotation.quote}{pendingAnnotation.selector ? ` (${pendingAnnotation.selector})` : ''}
            </span>
          </div>
          <div style={{ display: 'flex', flexWrap: 'wrap', alignItems: 'center', gap: 'var(--space-2)' }}>
            <input
              ref={commentInputRef}
              type="text"
              aria-label="输入 HTML 预览批注意见"
              placeholder="输入对选中 HTML 内容的批注意见，回车发回对话…"
              value={commentDraft}
              onChange={(e) => setCommentDraft(e.target.value)}
              onCompositionStart={() => { composingRef.current = true; }}
              onCompositionEnd={() => { composingRef.current = false; compositionEndedAtRef.current = Date.now(); }}
              onKeyDown={(e) => {
                if (e.key === 'Escape') { e.preventDefault(); e.stopPropagation(); setPendingAnnotation(null); return; }
                if (isCommentEnterSubmit(e, composingRef.current, compositionEndedAtRef.current)) { e.preventDefault(); submitInlineAnnotation(); }
              }}
              style={{
                flex: '1 1 200px', minWidth: 0, height: 'var(--control-sm)', padding: '0 var(--space-2)',
                border: '1px solid var(--border-default)', borderRadius: 'var(--radius-sm)',
                background: 'var(--surface-canvas)', color: 'var(--ink-primary)', font: 'var(--text-sm)/1.4 var(--font-sans)'
              }}
            />
            <ActionButton size="xs" variant="primary" className="pilot-sandbox-action-btn" label="发回对话" disabled={!commentDraft.trim()} onClick={submitInlineAnnotation} />
            <ActionButton size="xs" variant="ghost" className="pilot-sandbox-action-btn" label="取消" onClick={() => { setPendingAnnotation(null); setCommentDraft(''); }} />
          </div>
        </div>
      )}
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
