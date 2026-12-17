import { subscribeSystemTheme } from '../theme.js';

export const SANDBOX_CHANNEL = 'pilot.sandbox.v1';
export const SANDBOX_IFRAME_ATTR = 'allow-scripts';
export const SANDBOX_CSP = "default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; img-src data: blob:; font-src data:; base-uri 'none'; form-action 'none';";
export const SANDBOX_MIN_HEIGHT = 120;
export const SANDBOX_DEFAULT_HEIGHT = 180;
export const SANDBOX_MAX_HEIGHT = 1200;

export type SandboxTheme = 'light' | 'dark';
export type SandboxMode = 'inline' | 'fill';

export interface SandboxThemeSnapshot {
  theme: SandboxTheme;
  tokens: Record<string, string>;
}

export type SandboxHostMessage =
  | { type: 'ready' }
  | { type: 'resize'; height: number }
  | { type: 'error'; message: string };

export interface SandboxBuildOptions {
  widgetId: string;
  theme?: SandboxTheme;
  tokens?: Record<string, string>;
  mode?: SandboxMode;
  centerSvg?: boolean;
}

export interface SandboxMountOptions {
  source: string;
  title?: string;
  mode?: SandboxMode;
  centerSvg?: boolean;
  minHeight?: number;
  maxHeight?: number;
  onShowSource?: () => void;
  onError?: (message: string) => void;
}

export interface SandboxMountHandle {
  root: HTMLDivElement;
  iframe: HTMLIFrameElement;
  widgetId: string;
  updateTheme: (snapshot?: SandboxThemeSnapshot) => void;
  setSource: (source: string) => void;
  destroy: () => void;
}

const TOKEN_NAMES = [
  'bg', 'bg-soft', 'panel', 'panel-2', 'panel-3',
  'line', 'line-soft', 'ink', 'ink-2', 'muted', 'dim',
  'accent', 'accent-soft', 'accent-line',
  'ok', 'warn', 'err', 'sans', 'mono', 'r-sm', 'r-md'
] as const;

const FALLBACK_TOKENS: Record<SandboxTheme, Record<string, string>> = {
  light: {
    bg: '#ffffff', 'bg-soft': '#f6f7f9', panel: '#ffffff', 'panel-2': '#f3f4f6', 'panel-3': '#e5e7eb',
    line: '#d6dae2', 'line-soft': '#e5e7eb', ink: '#14171f', 'ink-2': '#363d4d', muted: '#5d6678', dim: '#7a8499',
    accent: '#0969da', 'accent-soft': 'rgba(9, 105, 218, 0.1)', 'accent-line': 'rgba(9, 105, 218, 0.42)',
    ok: '#1a7f37', warn: '#9a6700', err: '#cf222e',
    sans: '-apple-system, BlinkMacSystemFont, "Segoe UI", sans-serif',
    mono: 'ui-monospace, SFMono-Regular, Menlo, Consolas, monospace',
    'r-sm': '6px', 'r-md': '10px'
  },
  dark: {
    bg: '#141518', 'bg-soft': '#191b20', panel: '#1c1e24', 'panel-2': '#23262e', 'panel-3': '#2c303a',
    line: '#333846', 'line-soft': '#292d38', ink: '#eceff4', 'ink-2': '#cfd6e3', muted: '#9aa4b6', dim: '#778196',
    accent: '#58a6ff', 'accent-soft': 'rgba(88, 166, 255, 0.14)', 'accent-line': 'rgba(88, 166, 255, 0.45)',
    ok: '#3fb950', warn: '#d29922', err: '#f85149',
    sans: '-apple-system, BlinkMacSystemFont, "Segoe UI", sans-serif',
    mono: 'ui-monospace, SFMono-Regular, Menlo, Consolas, monospace',
    'r-sm': '6px', 'r-md': '10px'
  }
};

const SAFE_TOKEN_VALUE = /^[^;{}<>\\]{1,160}$/;
const UNSAFE_CSS_PATTERN = /(?:url\s*\(|@import|expression\s*\(|javascript:|\/\*|\*\/)/i;
const TAG_ATTRS_SRC = '[^>"\']*(?:(?:"[^"]*"|\'[^\']*\')[^>"\']*)*';
const META_TAG_RE = new RegExp(`<meta\\b${TAG_ATTRS_SRC}>`, 'gi');
const HTTP_EQUIV_ATTR_RE = /(?:^|[\s/])http-equiv(?=\s*=|\s|\/|$)/i;
const BASE_TAG_RE = new RegExp(`<base\\b${TAG_ATTRS_SRC}>`, 'gi');
const LEADING_PROLOG_RE = new RegExp(`^[\\uFEFF\\s]*(?:(?:<!--[\\s\\S]*?-->|<!doctype\\s+html${TAG_ATTRS_SRC}>)[\\uFEFF\\s]*)*`, 'i');
const OPENING_HTML_RE = new RegExp(`^<html\\b(${TAG_ATTRS_SRC})>`, 'i');
const SPACE_OR_COMMENT_RE = /^\s*(?:<!--[\s\S]*?-->\s*)*/;
const OPENING_HEAD_RE = new RegExp(`^<head\\b${TAG_ATTRS_SRC}>`, 'i');
const DATA_THEME_ATTR_RE = /(?:^|\s)data-theme\s*=/i;

function hasHttpEquivAttr(tag: string): boolean {
  const attrs = tag.slice(5, -1).replace(/"[^"]*"|'[^']*'/g, ' ');
  return HTTP_EQUIV_ATTR_RE.test(attrs);
}

/** 生成不可预测的沙箱实例标识，拒绝使用 Math.random。 */
export function createSandboxWidgetId(): string {
  const cryptoObj = globalThis.crypto;
  if (cryptoObj && typeof cryptoObj.randomUUID === 'function') {
    return cryptoObj.randomUUID();
  }
  if (cryptoObj && typeof cryptoObj.getRandomValues === 'function') {
    const bytes = new Uint8Array(16);
    cryptoObj.getRandomValues(bytes);
    return Array.from(bytes, (b) => b.toString(16).padStart(2, '0')).join('');
  }
  // 极少数无 WebCrypto 的离线环境兜底，避免崩溃
  return `sbx-${Date.now().toString(36)}-${Math.floor(performance.now() * 1000).toString(36)}`;
}

export function sanitizeCssTokenValue(raw: unknown): string | null {
  if (typeof raw !== 'string') return null;
  const trimmed = raw.replace(/[\r\n\t\u0000-\u001f]+/g, ' ').trim();
  if (!trimmed || !SAFE_TOKEN_VALUE.test(trimmed) || UNSAFE_CSS_PATTERN.test(trimmed)) return null;
  return trimmed;
}

export function clampSandboxHeight(
  height: number,
  bounds: { min?: number; max?: number } = {}
): number {
  const min = bounds.min ?? SANDBOX_MIN_HEIGHT;
  const max = Math.max(min, bounds.max ?? SANDBOX_MAX_HEIGHT);
  if (!Number.isFinite(height)) return min;
  return Math.min(max, Math.max(min, Math.ceil(height)));
}

export function resolveInlineMaxHeight(viewportHeight?: number): number {
  if (typeof viewportHeight === 'number' && Number.isFinite(viewportHeight) && viewportHeight > 0) {
    return Math.max(320, Math.min(SANDBOX_MAX_HEIGHT, Math.round(viewportHeight * 0.82)));
  }
  return SANDBOX_MAX_HEIGHT;
}

/** 严格校验来自沙箱 iframe 的 postMessage：opaque origin + 精确 source + widgetId + schema。 */
export function verifySandboxMessageEvent(
  event: { source: unknown; origin: string; data: unknown },
  expectedSource: unknown,
  expectedWidgetId: string,
  bounds?: { min?: number; max?: number }
): SandboxHostMessage | null {
  if (!expectedSource || !expectedWidgetId) return null;
  if (event.origin !== 'null') return null;
  if (event.source !== expectedSource) return null;
  return parseSandboxPayload(event.data, expectedWidgetId, bounds);
}

export function parseSandboxPayload(
  data: unknown,
  expectedWidgetId: string,
  bounds?: { min?: number; max?: number }
): SandboxHostMessage | null {
  if (!data || typeof data !== 'object' || Array.isArray(data)) return null;
  const record = data as Record<string, unknown>;
  if (record.channel !== SANDBOX_CHANNEL) return null;
  if (typeof record.widgetId !== 'string' || record.widgetId !== expectedWidgetId) return null;
  if (record.type === 'ready') return { type: 'ready' };
  if (record.type === 'resize') {
    if (typeof record.height !== 'number' || !Number.isFinite(record.height) || record.height < 0) return null;
    return { type: 'resize', height: clampSandboxHeight(record.height, bounds) };
  }
  if (record.type === 'error') {
    if (typeof record.message !== 'string') return null;
    const msg = record.message.replace(/\s+/g, ' ').trim().slice(0, 240);
    return { type: 'error', message: msg || '交互组件运行出错' };
  }
  return null;
}

/** 防 100vh 振荡与交替抖动熔断器：同一秒内高频重排或单调增长触顶即锁死高度。 */
export function createHeightGuard(bounds: { min?: number; max?: number } = {}) {
  let current = 0;
  let locked = false;
  let growthTimestamps: number[] = [];
  let recentTimestamps: number[] = [];

  return {
    accept(rawHeight: number, now = Date.now()): number | null {
      const next = clampSandboxHeight(rawHeight, bounds);
      if (locked) return null;
      if (current > 0 && Math.abs(next - current) < 2) return null;
      const max = Math.max(bounds.min ?? SANDBOX_MIN_HEIGHT, bounds.max ?? SANDBOX_MAX_HEIGHT);
      if (current > 0) {
        recentTimestamps = recentTimestamps.filter((ts) => now - ts <= 1000);
        recentTimestamps.push(now);
        if (recentTimestamps.length > 16) {
          locked = true;
          current = Math.max(current, next);
          return current;
        }
      }
      if (current > 0 && next > current) {
        growthTimestamps = growthTimestamps.filter((ts) => now - ts <= 1000);
        growthTimestamps.push(now);
        if (growthTimestamps.length > 10 && next >= max) {
          locked = true;
          current = max;
          return current;
        }
      } else if (next < current) {
        growthTimestamps = [];
      }
      current = next;
      return current;
    },
    reset() {
      current = 0;
      locked = false;
      growthTimestamps = [];
      recentTimestamps = [];
    }
  };
}

export function readHostThemeSnapshot(): SandboxThemeSnapshot {
  const root = typeof document !== 'undefined' ? document.documentElement : null;
  const theme: SandboxTheme = root?.dataset?.theme === 'dark' ? 'dark' : 'light';
  const base = { ...FALLBACK_TOKENS[theme] };
  if (root && typeof window !== 'undefined' && typeof window.getComputedStyle === 'function') {
    const computed = window.getComputedStyle(root);
    for (const name of TOKEN_NAMES) {
      const safe = sanitizeCssTokenValue(computed.getPropertyValue(`--${name}`));
      if (safe) base[name] = safe;
    }
  }
  return { theme, tokens: base };
}

function escapeInlineScriptJson(value: unknown): string {
  return JSON.stringify(value)
    .replace(/</g, '\\u003c')
    .replace(/>/g, '\\u003e')
    .replace(/&/g, '\\u0026')
    .replace(/\u2028/g, '\\u2028')
    .replace(/\u2029/g, '\\u2029');
}

function tokenCssLines(tokens: Record<string, string>): string {
  const lines: string[] = [];
  for (const name of TOKEN_NAMES) {
    const safe = sanitizeCssTokenValue(tokens[name]);
    if (safe) {
      lines.push(`--pilot-${name}:${safe};--${name}:${safe};`);
    }
  }
  return lines.join('');
}

function buildBridgeScript(config: {
  channel: string;
  widgetId: string;
  theme: SandboxTheme;
  tokens: Record<string, string>;
  autoResize: boolean;
}): string {
  const payload = escapeInlineScriptJson(config);
  return `<script data-pilot-sandbox-bridge>(function(){
var cfg=${payload};
var SAFE=/^[^;{}<>\\\\]{1,160}$/;
var BAD=/(?:url\\s*\\(|@import|expression\\s*\\(|javascript:)/i;
var NAMES=${JSON.stringify(TOKEN_NAMES)};
function post(msg){try{if(window.parent&&window.parent!==window){window.parent.postMessage(Object.assign({channel:cfg.channel,widgetId:cfg.widgetId},msg),'*');}}catch(_){}}
function applyTheme(theme,tokens){
  var root=document.documentElement;
  if(!root)return;
  var resolved=theme==='dark'?'dark':'light';
  root.dataset.theme=resolved;
  root.style.colorScheme=resolved;
  if(tokens&&typeof tokens==='object'){
    for(var i=0;i<NAMES.length;i++){
      var k=NAMES[i];
      var v=tokens[k];
      if(typeof v==='string'){
        var s=v.replace(/[\\r\\n\\t\\u0000-\\u001f]+/g,' ').trim();
        if(s&&SAFE.test(s)&&!BAD.test(s)){
          root.style.setProperty('--pilot-'+k,s);
          root.style.setProperty('--'+k,s);
        }
      }
    }
  }
  try{window.dispatchEvent(new CustomEvent('pilot:theme-change',{detail:{theme:resolved,tokens:tokens||{}}}));}catch(_){}
}
applyTheme(cfg.theme,cfg.tokens);
window.addEventListener('message',function(ev){
  if(ev.source!==window.parent)return;
  var d=ev.data;
  if(!d||typeof d!=='object'||d.channel!==cfg.channel||d.widgetId!==cfg.widgetId)return;
  if(d.type==='theme'){applyTheme(d.theme,d.tokens);}
});
window.addEventListener('error',function(ev){
  if(ev&&typeof ev.preventDefault==='function')ev.preventDefault();
  var msg=(ev&&ev.message)||'脚本运行出错';
  post({type:'error',message:String(msg).slice(0,240)});
});
window.addEventListener('unhandledrejection',function(ev){
  if(ev&&typeof ev.preventDefault==='function')ev.preventDefault();
  var r=ev&&ev.reason;
  var msg=(r&&r.message)?r.message:String(r||'未处理的异步错误');
  post({type:'error',message:String(msg).slice(0,240)});
});
if(!cfg.autoResize){
  var notifyReady=function(){post({type:'ready'});};
  if(document.readyState==='loading')document.addEventListener('DOMContentLoaded',notifyReady,{once:true});
  else notifyReady();
  window.addEventListener('load',notifyReady,{once:true});
  return;
}
var lastSent=-1,timer=0,raf=0;
function measure(){
  var b=document.body;
  if(!b)return 0;
  var cs=getComputedStyle(b);
  var pt=parseFloat(cs.paddingTop)||0;
  var pb=parseFloat(cs.paddingBottom)||0;
  var maxBottom=0;
  var scrollY=window.scrollY||0;
  var kids=b.children;
  for(var i=0;i<kids.length;i++){
    var el=kids[i];
    if(el.tagName==='SCRIPT'||el.tagName==='STYLE')continue;
    var r=el.getBoundingClientRect();
    if(r.height>0||r.width>0){
      var mb=parseFloat(getComputedStyle(el).marginBottom)||0;
      var bottom=r.bottom+scrollY+mb;
      if(bottom>maxBottom)maxBottom=bottom;
    }
  }
  var contentH=maxBottom>0?Math.ceil(maxBottom+pb):Math.ceil(pt+pb);
  var scrollH=Math.ceil(b.scrollHeight);
  if(maxBottom>0&&scrollH<=window.innerHeight+2)return contentH;
  return Math.max(contentH,scrollH);
}
function flush(){
  timer=0;raf=0;
  var h=measure();
  if(h>0&&Math.abs(h-lastSent)>=2){
    lastSent=h;
    post({type:'resize',height:h});
  }
}
function schedule(){
  if(timer){clearTimeout(timer);timer=0;}
  if(raf){cancelAnimationFrame(raf);raf=0;}
  timer=setTimeout(function(){timer=0;raf=requestAnimationFrame(flush);},80);
}
function boot(){
  post({type:'ready'});
  flush();
  requestAnimationFrame(flush);
  if(document.body){
    if(typeof ResizeObserver==='function'){try{new ResizeObserver(schedule).observe(document.body);}catch(_){}}
    if(typeof MutationObserver==='function'){try{new MutationObserver(schedule).observe(document.body,{childList:true,subtree:true,attributes:true,characterData:true});}catch(_){}}
  }
}
if(document.readyState==='loading')document.addEventListener('DOMContentLoaded',boot,{once:true});
else boot();
window.addEventListener('load',function(){requestAnimationFrame(flush);},{once:true});
})();</script>`;
}

/**
 * 组装严格沙箱化的 srcdoc HTML：
 * - 在 <head> 最前注入严格 CSP（阻止一切外连、存储/父页越权与 base/form 劫持）；
 * - 剥离用户源码中的 <meta http-equiv="refresh"> 与 <base>；
 * - 注入低优先级 @layer pilot-base 主题变量与极简 postMessage 桥接脚本。
 */
export function buildSandboxDocument(source: string, options: SandboxBuildOptions): string {
  const theme: SandboxTheme = options.theme === 'dark' ? 'dark' : 'light';
  const mode: SandboxMode = options.mode === 'fill' ? 'fill' : 'inline';
  const tokens: Record<string, string> = { ...FALLBACK_TOKENS[theme] };
  if (options.tokens) {
    for (const name of TOKEN_NAMES) {
      const safe = sanitizeCssTokenValue(options.tokens[name]);
      if (safe) tokens[name] = safe;
    }
  }
  const cleaned = String(source || '')
    .replace(META_TAG_RE, (tag) => (hasHttpEquivAttr(tag) ? '' : tag))
    .replace(BASE_TAG_RE, '');

  const svgCss = options.centerSvg
    ? (mode === 'fill'
      ? `body{display:flex;align-items:center;justify-content:center;}body>svg{max-width:100%;max-height:100%;height:auto;display:block;}body>svg[viewBox]:not([width]):not([height]){width:100%;height:100%;}`
      : `body{display:flex;align-items:center;justify-content:center;}body>svg{max-width:100%;height:auto;display:block;}body>svg[viewBox]:not([width]):not([height]){width:100%;max-width:100%;height:auto;}`)
    : '';
  const baseCss = `@layer pilot-base{`
    + `:root{color-scheme:${theme};${tokenCssLines(tokens)}}`
    + (mode === 'fill' ? `html,body{height:100%;}` : `html{height:auto;}`)
    + `html{max-width:100%;}`
    + `body{margin:0;padding:${mode === 'fill' ? '16px 18px' : '14px 16px'};${mode === 'fill' ? 'min-height:100%;' : 'height:auto;min-height:0;'}max-width:100%;box-sizing:border-box;background:var(--pilot-bg);color:var(--pilot-ink);font:14px/1.55 var(--pilot-sans);-webkit-font-smoothing:antialiased;}`
    + `*,*::before,*::after{box-sizing:border-box;}`
    + `button,input,select,textarea{font:inherit;color:inherit;}`
    + svgCss
    + `}`;

  const headInject = `<meta charset="utf-8">`
    + `<meta http-equiv="Content-Security-Policy" content="${SANDBOX_CSP}">`
    + `<meta name="viewport" content="width=device-width,initial-scale=1">`
    + `<style data-pilot-sandbox-base>${baseCss}</style>`
    + buildBridgeScript({
      channel: SANDBOX_CHANNEL,
      widgetId: options.widgetId,
      theme,
      tokens,
      autoResize: mode !== 'fill'
    });

  // 仅在跳过文档前导空白/注释/doctype 后确实紧跟真实 <html...> 时才原地注入；
  // 杜绝注释包裹 <!-- <html><head> -->、前置 <script> 或属性内 '>' 导致 CSP 绕过。
  const prolog = cleaned.match(LEADING_PROLOG_RE)?.[0] || '';
  const afterProlog = cleaned.slice(prolog.length);
  const htmlMatch = afterProlog.match(OPENING_HTML_RE);
  if (htmlMatch) {
    const rawAttrs = htmlMatch[1] || '';
    const htmlTag = DATA_THEME_ATTR_RE.test(rawAttrs)
      ? htmlMatch[0]
      : `<html${rawAttrs} data-theme="${theme}">`;
    const afterHtml = afterProlog.slice(htmlMatch[0].length);
    const gap = afterHtml.match(SPACE_OR_COMMENT_RE)?.[0] || '';
    const afterGap = afterHtml.slice(gap.length);
    const headMatch = afterGap.match(OPENING_HEAD_RE);
    if (headMatch) {
      return `${prolog}${htmlTag}${gap}${headMatch[0]}${headInject}${afterGap.slice(headMatch[0].length)}`;
    }
    return `${prolog}${htmlTag}<head>${headInject}</head>${afterHtml}`;
  }

  return `<!doctype html><html lang="zh-CN" data-theme="${theme}"><head>${headInject}</head><body>${cleaned}</body></html>`;
}

/* ---------- 单例宿主控制器（全页面仅 1 个 message 监听 + 1 个主题监听） ---------- */

interface MountedEntry {
  widgetId: string;
  iframe: HTMLIFrameElement;
  mode: SandboxMode;
  minHeight: number;
  maxHeight?: number;
  heightGuard: ReturnType<typeof createHeightGuard>;
  onError?: (message: string) => void;
  showError: (message: string) => void;
}

const activeEntries = new Map<string, MountedEntry>();
let hostInstalled = false;
let themeObserver: MutationObserver | null = null;
let unsubscribeSystemTheme: (() => void) | null = null;

function pruneDisconnectedEntries() {
  for (const [id, entry] of activeEntries) {
    if (!entry.iframe.isConnected) {
      activeEntries.delete(id);
    }
  }
  if (activeEntries.size === 0) teardownHostListeners();
}

function sendThemeToEntry(entry: MountedEntry, snapshot: SandboxThemeSnapshot) {
  try {
    entry.iframe.contentWindow?.postMessage({
      channel: SANDBOX_CHANNEL,
      widgetId: entry.widgetId,
      type: 'theme',
      theme: snapshot.theme,
      tokens: snapshot.tokens
    }, '*');
  } catch {
    // 忽略已卸载或尚未就绪的 iframe
  }
}

function broadcastTheme() {
  pruneDisconnectedEntries();
  if (activeEntries.size === 0) return;
  const snapshot = readHostThemeSnapshot();
  for (const entry of activeEntries.values()) {
    sendThemeToEntry(entry, snapshot);
  }
}

function handleHostMessage(event: MessageEvent) {
  if (event.origin !== 'null' || !event.source) return;
  const data = event.data as Record<string, unknown> | null;
  if (!data || typeof data !== 'object' || data.channel !== SANDBOX_CHANNEL || typeof data.widgetId !== 'string') return;
  const entry = activeEntries.get(data.widgetId);
  if (!entry) return;
  if (!entry.iframe.isConnected) {
    activeEntries.delete(data.widgetId);
    if (activeEntries.size === 0) teardownHostListeners();
    return;
  }
  const maxHeight = entry.maxHeight ?? resolveInlineMaxHeight(typeof window !== 'undefined' ? window.innerHeight : undefined);
  const parsed = verifySandboxMessageEvent(
    { source: event.source, origin: event.origin, data },
    entry.iframe.contentWindow,
    entry.widgetId,
    { min: entry.minHeight, max: maxHeight }
  );
  if (!parsed) return;
  if (parsed.type === 'ready') {
    if (entry.mode === 'fill') entry.iframe.dataset.sandboxReady = 'true';
    sendThemeToEntry(entry, readHostThemeSnapshot());
  } else if (parsed.type === 'resize' && entry.mode === 'inline') {
    const accepted = entry.heightGuard.accept(parsed.height);
    if (accepted != null) {
      entry.iframe.style.height = `${accepted}px`;
    }
    entry.iframe.dataset.sandboxReady = 'true';
  } else if (parsed.type === 'error') {
    entry.showError(parsed.message);
    entry.onError?.(parsed.message);
  }
}

function ensureHostListeners() {
  if (hostInstalled || typeof window === 'undefined' || typeof document === 'undefined') return;
  hostInstalled = true;
  window.addEventListener('message', handleHostMessage);
  if (typeof MutationObserver === 'function' && document.documentElement) {
    themeObserver = new MutationObserver(() => broadcastTheme());
    themeObserver.observe(document.documentElement, {
      attributes: true,
      attributeFilter: ['data-theme', 'data-accent', 'class', 'style']
    });
  }
  unsubscribeSystemTheme = subscribeSystemTheme(() => broadcastTheme());
}

function teardownHostListeners() {
  if (!hostInstalled) return;
  hostInstalled = false;
  if (typeof window !== 'undefined') window.removeEventListener('message', handleHostMessage);
  themeObserver?.disconnect();
  themeObserver = null;
  unsubscribeSystemTheme?.();
  unsubscribeSystemTheme = null;
}

export function activeSandboxCount(): number {
  return activeEntries.size;
}

export function isSandboxHostActive(): boolean {
  return hostInstalled;
}

/**
 * 在目标容器挂载统一的严格安全沙箱 iframe：
 * - MarkdownBody（原生 DOM）与 SandboxFrame（React）共享同一套底层实现，杜绝两套 iframe 逻辑。
 */
export function mountSandboxFrame(container: HTMLElement, options: SandboxMountOptions): SandboxMountHandle {
  pruneDisconnectedEntries();
  const mode: SandboxMode = options.mode === 'fill' ? 'fill' : 'inline';
  const widgetId = createSandboxWidgetId();
  const minHeight = options.minHeight ?? SANDBOX_MIN_HEIGHT;
  const maxHeight = options.maxHeight ?? resolveInlineMaxHeight(typeof window !== 'undefined' ? window.innerHeight : undefined);

  const root = document.createElement('div');
  root.className = `pilot-sandbox-stage is-${mode}`;
  root.dataset.sandboxId = widgetId;

  const iframe = document.createElement('iframe');
  iframe.className = `md-preview-frame pilot-sandbox-iframe is-${mode}`;
  iframe.setAttribute('sandbox', SANDBOX_IFRAME_ATTR);
  iframe.setAttribute('referrerpolicy', 'no-referrer');
  iframe.title = options.title || '交互组件预览';
  if (mode === 'inline') {
    iframe.style.height = `${Math.max(minHeight, SANDBOX_DEFAULT_HEIGHT)}px`;
  }

  const errorBanner = document.createElement('div');
  errorBanner.className = 'pilot-sandbox-error';
  errorBanner.setAttribute('role', 'status');
  errorBanner.hidden = true;
  const errorText = document.createElement('span');
  errorText.className = 'pilot-sandbox-error-text';
  errorBanner.append(errorText);
  if (options.onShowSource) {
    const sourceBtn = document.createElement('button');
    sourceBtn.type = 'button';
    sourceBtn.className = 'md-code-toggle';
    sourceBtn.textContent = '查看源码';
    sourceBtn.addEventListener('click', () => options.onShowSource?.());
    errorBanner.append(sourceBtn);
  }

  const showError = (message: string) => {
    errorText.textContent = `组件运行提示：${message}`;
    errorBanner.hidden = false;
  };

  const heightGuard = createHeightGuard({ min: minHeight, max: maxHeight });
  const entry: MountedEntry = {
    widgetId,
    iframe,
    mode,
    minHeight,
    maxHeight: options.maxHeight,
    heightGuard,
    onError: options.onError,
    showError
  };

  let initialized = false;
  let currentSource = '';
  const applySource = (nextSource: string) => {
    const normalized = String(nextSource || '');
    if (initialized && normalized === currentSource) {
      sendThemeToEntry(entry, readHostThemeSnapshot());
      return;
    }
    initialized = true;
    currentSource = normalized;
    if (iframe.dataset) delete iframe.dataset.sandboxReady;
    errorBanner.hidden = true;
    heightGuard.reset();
    const snapshot = readHostThemeSnapshot();
    iframe.srcdoc = buildSandboxDocument(normalized, {
      widgetId,
      theme: snapshot.theme,
      tokens: snapshot.tokens,
      mode,
      centerSvg: options.centerSvg
    });
  };

  applySource(options.source);
  root.append(errorBanner, iframe);
  container.replaceChildren(root);

  if (typeof window !== 'undefined') {
    activeEntries.set(widgetId, entry);
    ensureHostListeners();
  }

  return {
    root,
    iframe,
    widgetId,
    updateTheme(snapshot) {
      sendThemeToEntry(entry, snapshot || readHostThemeSnapshot());
    },
    setSource(nextSource: string) {
      applySource(nextSource);
    },
    destroy() {
      activeEntries.delete(widgetId);
      if (activeEntries.size === 0) teardownHostListeners();
      root.remove();
    }
  };
}
