import { useCallback, useEffect, useMemo, useState, type ReactNode } from 'react';
import { ActionButton, EmptyState, StatusPill } from '../ui/index.js';
import './McpAppFrame.css';

export const MCP_APP_SANDBOX_FLAGS = 'allow-scripts';
export const MCP_APP_CSP =
  "default-src 'none'; style-src 'unsafe-inline'; script-src 'unsafe-inline'; img-src data: blob:; font-src data:; base-uri 'none'; form-action 'none';";

const MIN_FRAME_HEIGHT = 160;
const DEFAULT_FRAME_HEIGHT = 360;
const MAX_FRAME_HEIGHT = 960;

const ATTR_SEGMENT = '[^>"\']*(?:(?:"[^"]*"|\'[^\']*\')[^>"\']*)*';
const STRIP_META_TAG = new RegExp(`<meta\\b${ATTR_SEGMENT}>`, 'gi');
const HTTP_EQUIV_ATTR = /(?:^|[\s/])http-equiv(?=\s*=|\s|\/|$)/i;
const STRIP_BASE_ELEMENT = new RegExp(`<base\\b${ATTR_SEGMENT}>`, 'gi');
const DOC_PROLOG = new RegExp(`^[\\uFEFF\\s]*(?:(?:<!--[\\s\\S]*?-->|<!doctype\\s+html${ATTR_SEGMENT}>)[\\uFEFF\\s]*)*`, 'i');
const HTML_OPEN_TAG = new RegExp(`^<html\\b${ATTR_SEGMENT}>`, 'i');
const HEAD_OPEN_TAG = new RegExp(`^<head\\b${ATTR_SEGMENT}>`, 'i');
const LEADING_GAP = /^\s*(?:<!--[\s\S]*?-->\s*)*/;

function hasHttpEquivAttr(tag: string): boolean {
  const attrs = tag.slice(5, -1).replace(/"[^"]*"|'[^']*'/g, ' ');
  return HTTP_EQUIV_ATTR.test(attrs);
}

interface McpAppResourcePayload {
  server?: string;
  uri?: string;
  mimeType?: string;
  text: string;
  csp?: string;
  readOnly?: boolean;
}

interface McpAppFrameProps {
  server: string;
  resourceUri: string;
  title?: string;
  height?: number;
  sessionId?: string | null;
  trusted?: boolean;
  defaultCollapsed?: boolean;
  autoLoad?: boolean;
  initialPayload?: McpAppResourcePayload | null;
  initialError?: string | null;
  onRefresh?: () => void | Promise<void>;
}

type LoadPhase = 'idle' | 'loading' | 'ready' | 'untrusted' | 'error';

function clampFrameHeight(value: number | undefined): number {
  if (typeof value !== 'number' || !Number.isFinite(value)) return DEFAULT_FRAME_HEIGHT;
  return Math.min(MAX_FRAME_HEIGHT, Math.max(MIN_FRAME_HEIGHT, Math.round(value)));
}

function escapeHtml(raw: string): string {
  return raw
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;')
    .replace(/'/g, '&#39;');
}

function normalizeMime(raw: string | undefined): string {
  const cleaned = (raw ?? 'text/html').trim();
  const semi = cleaned.indexOf(';');
  const base = semi >= 0 ? cleaned.slice(0, semi).trim() : cleaned;
  return base.toLowerCase();
}

function formatReadablePayload(text: string, mime: string): string {
  if (mime === 'application/json') {
    try {
      return JSON.stringify(JSON.parse(text), null, 2);
    } catch {
      return text;
    }
  }
  return text;
}

/**
 * 组装严格只读隔离的 iframe srcDoc：
 * - 始终注入严格 CSP（阻止一切外连、同源存储、表单提交与 base 劫持），忽略服务端试图放宽的策略；
 * - 对 HTML 剥离全部 meta http-equiv 与 base 标签，抵御注释包裹与前置脚本绕过；
 * - 对 text/plain 与 application/json 做 HTML 转义并以等宽预格式化视图安全渲染。
 */
export function buildMcpAppSrcDoc(text: string, mimeType = 'text/html'): string {
  const mime = normalizeMime(mimeType);
  const headInjection =
    '<meta charset="utf-8">'
    + `<meta http-equiv="Content-Security-Policy" content="${MCP_APP_CSP}">`
    + '<meta name="viewport" content="width=device-width,initial-scale=1">'
    + '<style data-pilot-mcp-app-base>'
    + 'html,body{margin:0;padding:12px 14px;max-width:100%;box-sizing:border-box;font-family:-apple-system,BlinkMacSystemFont,"Segoe UI",sans-serif;line-height:1.5;}'
    + 'pre.mcp-app-plain{margin:0;white-space:pre-wrap;word-break:break-word;font:12px/1.55 ui-monospace,SFMono-Regular,Menlo,Consolas,monospace;}'
    + '</style>';

  if (mime === 'text/plain' || mime === 'application/json') {
    const formatted = formatReadablePayload(String(text ?? ''), mime);
    return `<!doctype html><html lang="zh-CN"><head>${headInjection}</head><body><pre class="mcp-app-plain">${escapeHtml(formatted)}</pre></body></html>`;
  }

  const sanitized = String(text ?? '')
    .replace(/\0/g, '')
    .replace(STRIP_META_TAG, (tag) => (hasHttpEquivAttr(tag) ? '' : tag))
    .replace(STRIP_BASE_ELEMENT, '');

  const prolog = sanitized.match(DOC_PROLOG)?.[0] ?? '';
  const bodyAfterProlog = sanitized.slice(prolog.length);
  const htmlMatch = bodyAfterProlog.match(HTML_OPEN_TAG);
  if (htmlMatch) {
    const afterHtml = bodyAfterProlog.slice(htmlMatch[0].length);
    const gap = afterHtml.match(LEADING_GAP)?.[0] ?? '';
    const afterGap = afterHtml.slice(gap.length);
    const headMatch = afterGap.match(HEAD_OPEN_TAG);
    if (headMatch) {
      return `${prolog}${htmlMatch[0]}${gap}${headMatch[0]}${headInjection}${afterGap.slice(headMatch[0].length)}`;
    }
    return `${prolog}${htmlMatch[0]}<head>${headInjection}</head>${afterHtml}`;
  }

  return `<!doctype html><html lang="zh-CN"><head>${headInjection}</head><body>${sanitized}</body></html>`;
}

export function buildMcpResourceReadUrl(server: string, resourceUri: string, sessionId?: string | null): string {
  const params = new URLSearchParams({ uri: resourceUri });
  if (sessionId && sessionId.trim()) {
    params.set('sessionId', sessionId.trim());
  }
  return `/api/mcp/servers/${encodeURIComponent(server)}/resources/read?${params.toString()}`;
}

function FrameSvgIcon({ className, size, children }: { className: string; size: number; children: ReactNode }) {
  return (
    <svg
      className={className}
      width={size}
      height={size}
      viewBox="0 0 16 16"
      fill="none"
      stroke="currentColor"
      strokeWidth="1.5"
      strokeLinecap="round"
      strokeLinejoin="round"
      aria-hidden="true"
    >
      {children}
    </svg>
  );
}

function LockBadgeIcon() {
  return (
    <FrameSvgIcon className="mcp-app-lock-icon" size={12}>
      <rect x="3.5" y="7.5" width="9" height="6.5" rx="1.5" />
      <path d="M5.5 7.5V5.2a2.5 2.5 0 0 1 5 0v2.3" />
    </FrameSvgIcon>
  );
}

function ShieldAlertIcon() {
  return (
    <FrameSvgIcon className="mcp-app-state-icon" size={16}>
      <path d="M8 2 3 4v4c0 3 5 6 5 6s5-3 5-6V4Z" />
      <path d="M8 5.5v3M8 10.8h.01" />
    </FrameSvgIcon>
  );
}

function resolveInitialPhase(
  trusted: boolean,
  initialError: string | null | undefined,
  initialPayload: McpAppResourcePayload | null | undefined
): LoadPhase {
  if (!trusted) return 'untrusted';
  if (initialError) return 'error';
  if (initialPayload) return 'ready';
  return 'idle';
}

export function McpAppFrame({
  server,
  resourceUri,
  title,
  height,
  sessionId,
  trusted = true,
  defaultCollapsed = false,
  autoLoad = true,
  initialPayload = null,
  initialError = null,
  onRefresh
}: McpAppFrameProps) {
  const [payload, setPayload] = useState<McpAppResourcePayload | null>(initialPayload);
  const [phase, setPhase] = useState<LoadPhase>(() => resolveInitialPhase(trusted, initialError, initialPayload));
  const [errorMessage, setErrorMessage] = useState<string>(initialError ?? '');
  const [collapsed, setCollapsed] = useState<boolean>(defaultCollapsed);

  const fetchResource = useCallback(async (signal?: AbortSignal) => {
    if (!trusted) {
      setPhase('untrusted');
      setErrorMessage('该 MCP 服务器尚未受信任或 SHA-256 校验未通过，已阻止渲染只读界面。');
      return;
    }
    setPhase('loading');
    setErrorMessage('');
    try {
      const url = buildMcpResourceReadUrl(server, resourceUri, sessionId);
      const response = await fetch(url, { method: 'GET', signal });
      if (response.status === 403) {
        setPayload(null);
        setPhase('untrusted');
        setErrorMessage('服务器未受信任或配置/工具 SHA-256 哈希已变化，请重新审查并信任后再预览。');
        return;
      }
      if (!response.ok) {
        const detail = await response.text().catch(() => '');
        throw new Error(detail.trim() || `读取 MCP 资源失败（HTTP ${response.status}）`);
      }
      const data = (await response.json()) as McpAppResourcePayload;
      if (signal?.aborted) return;
      if (!data || typeof data.text !== 'string' || data.readOnly === false) {
        throw new Error('后端返回的 MCP 资源载荷无效或非只读响应');
      }
      setPayload(data);
      setPhase('ready');
    } catch (err) {
      if (signal?.aborted) return;
      setPayload(null);
      setPhase('error');
      setErrorMessage(err instanceof Error ? err.message : '读取 MCP App 资源失败');
    }
  }, [resourceUri, server, sessionId, trusted]);

  useEffect(() => {
    if (!trusted) {
      setPayload(null);
      setPhase('untrusted');
      return;
    }
    if (initialPayload || initialError || !autoLoad) return;
    const controller = new AbortController();
    void fetchResource(controller.signal);
    return () => controller.abort();
  }, [autoLoad, fetchResource, initialError, initialPayload, trusted]);

  const handleRefresh = useCallback(() => {
    if (onRefresh) {
      void onRefresh();
      return;
    }
    void fetchResource();
  }, [fetchResource, onRefresh]);

  const srcDoc = useMemo(() => {
    if (phase !== 'ready' || !payload) return '';
    return buildMcpAppSrcDoc(payload.text, payload.mimeType);
  }, [payload, phase]);

  const resolvedTitle = title?.trim() || resourceUri;
  const resolvedHeight = clampFrameHeight(height);
  const canRenderIframe = !collapsed && trusted && phase === 'ready' && srcDoc.length > 0;

  return (
    <section
      className="mcp-app-frame"
      data-mcp-server={server}
      data-mcp-status={phase}
      aria-label={`MCP 只读视图：${resolvedTitle}`}
    >
      <header className="mcp-app-header">
        <div className="mcp-app-identity">
          <span className="mcp-app-title" title={resolvedTitle}>{resolvedTitle}</span>
          <StatusPill tone="info" mono className="mcp-app-server-pill" data-mcp-badge="server">
            {server}
          </StatusPill>
          <code className="mcp-app-uri" title={resourceUri}>{resourceUri}</code>
        </div>

        <div className="mcp-app-controls">
          <StatusPill
            tone={phase === 'untrusted' ? 'warn' : 'ok'}
            className="mcp-app-readonly-pill"
            data-mcp-readonly="true"
            title="强制 sandbox=allow-scripts 与严格 CSP，禁止同源访问、表单提交及外部网络请求"
          >
            <span className="mcp-app-lock-content">
              <LockBadgeIcon />
              <span>{phase === 'untrusted' ? '未受信任' : '只读隔离'}</span>
            </span>
          </StatusPill>

          {phase === 'error' && (
            <StatusPill tone="danger" dot>加载失败</StatusPill>
          )}

          <ActionButton
            size="xs"
            variant="ghost"
            disabled={phase === 'loading' || !trusted}
            label="刷新 MCP 只读视图"
            title="重新读取 MCP 只读资源"
            onClick={handleRefresh}
          >
            {phase === 'loading' ? '刷新中…' : '刷新'}
          </ActionButton>

          <ActionButton
            size="xs"
            variant="ghost"
            aria-expanded={!collapsed}
            label={collapsed ? '展开 MCP 视图' : '收起 MCP 视图'}
            title={collapsed ? '展开视图' : '收起视图'}
            onClick={() => setCollapsed((prev) => !prev)}
          >
            {collapsed ? '展开' : '收起'}
          </ActionButton>
        </div>
      </header>

      {!collapsed && (
        <div className="mcp-app-body">
          {phase === 'untrusted' && (
            <EmptyState
              borderless
              icon={<ShieldAlertIcon />}
              title="已阻止未受信任的 MCP 视图"
              description={errorMessage || '请先在审批卡或 MCP 设置中信任此服务器并完成 SHA-256 校验，再查看只读界面。'}
            />
          )}

          {phase === 'error' && (
            <EmptyState
              borderless
              icon={<ShieldAlertIcon />}
              title="MCP 只读视图加载失败"
              description={errorMessage || '无法读取 MCP 资源内容，请检查服务器状态或资源权限。'}
              action={(
                <ActionButton size="xs" variant="secondary" label="重试加载 MCP 视图" onClick={handleRefresh}>
                  重试
                </ActionButton>
              )}
            />
          )}

          {phase === 'loading' && (
            <div className="mcp-app-loading" role="status" aria-live="polite">
              正在安全加载只读 MCP 视图…
            </div>
          )}

          {canRenderIframe && (
            <div className="mcp-app-stage">
              <iframe
                className="mcp-app-iframe"
                title={resolvedTitle}
                sandbox={MCP_APP_SANDBOX_FLAGS}
                referrerPolicy="no-referrer"
                srcDoc={srcDoc}
                style={{ height: `${resolvedHeight}px` }}
              />
            </div>
          )}
        </div>
      )}
    </section>
  );
}

export default McpAppFrame;
