import { useCallback, useEffect, useRef, useState } from "react";
import { TextInput } from "@astryxdesign/core/TextInput";
import { SegmentedControl, SegmentedControlItem } from "@astryxdesign/core/SegmentedControl";
import { api, type BrowserCdpProbePayload, type BrowserSettingsPayload } from "../../api.js";
import { errorInfo } from "../../lib/errors.js";
import { useStore } from "../../store.js";
import { Icon } from "../Icon.jsx";
import { ActionButton } from "../ui/ActionButton.js";
import { StatusPill } from "../ui/StatusPill.js";

export type BrowserGuidePlatform = 'macos' | 'windows' | 'linux';

export const DEFAULT_CDP_ENDPOINT = 'http://127.0.0.1:9222';

export const CDP_LAUNCH_COMMANDS: Record<BrowserGuidePlatform, {
  label: string;
  shellHint: string;
  command: string;
}> = {
  macos: {
    label: 'macOS',
    shellHint: '在终端（Terminal）中执行：',
    command: 'open -na "Google Chrome" --args --remote-debugging-port=9222 --user-data-dir="$HOME/.pilot-chrome-debug"'
  },
  windows: {
    label: 'Windows',
    shellHint: '在 PowerShell 中执行：',
    command: '& "C:\\Program Files\\Google\\Chrome\\Application\\chrome.exe" --remote-debugging-port=9222 --user-data-dir="$env:TEMP\\pilot-chrome-debug"'
  },
  linux: {
    label: 'Linux',
    shellHint: '在终端中执行：',
    command: 'google-chrome --remote-debugging-port=9222 --user-data-dir="$HOME/.pilot-chrome-debug"'
  }
};

export function detectBrowserGuidePlatform(nav?: {
  platform?: string;
  userAgent?: string;
  userAgentData?: { platform?: string };
}): BrowserGuidePlatform {
  const source = nav ?? (globalThis.navigator as (Navigator & { userAgentData?: { platform?: string } }) | undefined);
  const raw = `${source?.userAgentData?.platform || ''} ${source?.platform || ''} ${source?.userAgent || ''}`;
  if (/windows|\bwin(?:32|64)\b/i.test(raw)) return 'windows';
  if (/mac|darwin/i.test(raw)) return 'macos';
  if (/linux|x11/i.test(raw)) return 'linux';
  return 'macos';
}

/** 客户端前置校验：仅允许本机回环 HTTP(S) 地址，空字符串表示切回内置 Chromium。 */
export function isLoopbackCdpEndpoint(raw: string): boolean {
  const trimmed = raw.trim();
  if (!trimmed) return true;
  try {
    const parsed = new URL(trimmed);
    if (!['http:', 'https:'].includes(parsed.protocol)) return false;
    const host = parsed.hostname.toLowerCase();
    return host === '127.0.0.1' || host === 'localhost' || host === '::1' || host === '[::1]';
  } catch {
    return false;
  }
}

export function isBrowserRuntimeTransitioning(view: Pick<BrowserSettingsPayload, 'available' | 'reason'> | null): boolean {
  return Boolean(view && !view.available && /正在|准备|连接中|切换/.test(view.reason || ''));
}

export function BrowserSettings() {
  const [view, setView] = useState<BrowserSettingsPayload | null>(null);
  const [loading, setLoading] = useState(true);
  const [loadError, setLoadError] = useState('');
  const [endpoint, setEndpoint] = useState('');
  const [saving, setSaving] = useState(false);
  const [probing, setProbing] = useState(false);
  const [probeResult, setProbeResult] = useState<BrowserCdpProbePayload | null>(null);
  const [probeError, setProbeError] = useState('');
  const [feedback, setFeedback] = useState<{ text: string; isError?: boolean } | null>(null);
  const [platform, setPlatform] = useState<BrowserGuidePlatform>(() => detectBrowserGuidePlatform());
  const [copied, setCopied] = useState(false);
  const [copyFeedback, setCopyFeedback] = useState<{ text: string; isError?: boolean } | null>(null);

  const sequenceRef = useRef(0);
  const dirtyRef = useRef(false);
  const copyTimerRef = useRef<ReturnType<typeof setTimeout> | null>(null);
  const cmdBoxRef = useRef<HTMLPreElement>(null);

  const applyView = useCallback((data: BrowserSettingsPayload, forceSync = false) => {
    setView(data);
    if (forceSync || !dirtyRef.current) {
      setEndpoint(data.cdpEndpoint || '');
      dirtyRef.current = false;
    }
  }, []);

  const load = useCallback(async (signal?: AbortSignal) => {
    const request = ++sequenceRef.current;
    setLoading(true);
    setLoadError('');
    try {
      const data = await api.browserSettings(signal);
      if (request !== sequenceRef.current || signal?.aborted) return;
      if (data) applyView(data);
    } catch (failure) {
      if (request === sequenceRef.current && !signal?.aborted) {
        setLoadError(errorInfo(failure).message || '无法读取浏览器运行状态。');
      }
    } finally {
      if (request === sequenceRef.current && !signal?.aborted) setLoading(false);
    }
  }, [applyView]);

  useEffect(() => {
    const controller = new AbortController();
    void load(controller.signal);
    return () => {
      sequenceRef.current++;
      controller.abort();
    };
  }, [load]);

  useEffect(() => () => {
    if (copyTimerRef.current !== null) clearTimeout(copyTimerRef.current);
  }, []);

  function syncSessionBrowserStatus() {
    if (useStore.getState().sessionId) void useStore.getState().loadBrowserStatus();
  }

  async function runProbe() {
    if (probing || saving) return;
    const raw = endpoint.trim();
    const target = raw || DEFAULT_CDP_ENDPOINT;
    if (!isLoopbackCdpEndpoint(target)) {
      setProbeResult(null);
      setProbeError('仅允许本机回环地址（127.0.0.1、localhost 或 [::1]），例如 http://127.0.0.1:9222。');
      return;
    }
    setProbing(true);
    setProbeError('');
    setProbeResult(null);
    try {
      const result = await api.probeBrowserCdp({ cdpEndpoint: target });
      if (!result) throw new Error('未收到探测响应，请稍后重试。');
      setProbeResult(result);
      if (result.ok && !raw) {
        setEndpoint(result.endpoint || target);
        dirtyRef.current = true;
      }
    } catch (failure) {
      setProbeError(errorInfo(failure).message || '探测本机 Chrome 调试端口失败，请确认已按下方命令启动 Chrome。');
    } finally {
      setProbing(false);
    }
  }

  async function saveEndpoint(nextEndpoint: string) {
    if (saving || probing) return;
    const trimmed = nextEndpoint.trim();
    if (!isLoopbackCdpEndpoint(trimmed)) {
      setFeedback({
        text: '仅允许本机回环地址（127.0.0.1、localhost 或 [::1]），留空则使用内置 Chromium。',
        isError: true
      });
      return;
    }
    setSaving(true);
    setFeedback(null);
    try {
      const saved = await api.saveBrowserSettings({ cdpEndpoint: trimmed });
      if (saved) applyView(saved, true);
      if (!trimmed) {
        setProbeResult(null);
        setProbeError('');
      }
      syncSessionBrowserStatus();
      setFeedback({
        text: trimmed
          ? '已保存并切换至本机 Chrome (CDP)，无需重启服务即刻生效。'
          : '已切回内置 Chromium 浏览器，无需重启服务即刻生效。'
      });
    } catch (failure) {
      setFeedback({
        text: errorInfo(failure).message || '保存浏览器配置失败，请检查端点格式。',
        isError: true
      });
    } finally {
      setSaving(false);
    }
  }

  async function copyLaunchCommand() {
    const current = CDP_LAUNCH_COMMANDS[platform];
    if (copyTimerRef.current !== null) {
      clearTimeout(copyTimerRef.current);
      copyTimerRef.current = null;
    }
    const selectFallback = () => {
      const node = cmdBoxRef.current;
      if (!node || typeof window === 'undefined' || typeof document === 'undefined') return;
      try {
        const selection = window.getSelection?.();
        const range = document.createRange?.();
        if (selection && range) {
          range.selectNodeContents(node);
          selection.removeAllRanges();
          selection.addRange(range);
        }
      } catch { /* 环境不支持自动选区时忽略 */ }
    };
    const writeText = globalThis.navigator?.clipboard?.writeText;
    if (typeof writeText !== 'function') {
      setCopied(false);
      setCopyFeedback({
        text: '当前浏览器环境不支持自动写入剪贴板，已为你选中命令，请手动按快捷键复制。',
        isError: true
      });
      selectFallback();
      return;
    }
    try {
      await writeText.call(globalThis.navigator.clipboard, current.command);
      setCopied(true);
      setCopyFeedback({ text: `已复制 ${current.label} 启动命令到剪贴板。` });
      copyTimerRef.current = setTimeout(() => {
        setCopied(false);
        copyTimerRef.current = null;
      }, 2200);
    } catch {
      setCopied(false);
      setCopyFeedback({
        text: '写入剪贴板被拒绝或当前非安全上下文，已为你选中命令，请手动复制。',
        isError: true
      });
      selectFallback();
    }
  }

  const isCdpActive = view?.activeMode === 'cdp';
  const hasSavedCdp = Boolean(view?.cdpEndpoint || isCdpActive);
  const isTransitioning = isBrowserRuntimeTransitioning(view);
  const guide = CDP_LAUNCH_COMMANDS[platform];

  useEffect(() => {
    if (!isTransitioning) return undefined;
    let active = true;
    let attempts = 0;
    let timer: ReturnType<typeof setTimeout> | null = null;
    const poll = async () => {
      if (!active || attempts >= 24) return;
      attempts += 1;
      try {
        const latest = await api.browserSettings();
        if (!active || !latest) return;
        applyView(latest);
        if (latest.available) {
          if (useStore.getState().sessionId) void useStore.getState().loadBrowserStatus();
          return;
        }
        if (!isBrowserRuntimeTransitioning(latest)) return;
      } catch {
        return;
      }
      if (active) timer = setTimeout(() => void poll(), 700);
    };
    timer = setTimeout(() => void poll(), 600);
    return () => {
      active = false;
      if (timer !== null) clearTimeout(timer);
    };
  }, [isTransitioning, view?.cdpEndpoint, view?.activeMode, applyView]);

  return (
    <>
      <section className="settings-group" aria-labelledby="browser-status-heading">
        <div className="settings-group-heading">
          <div className="browser-settings-heading-row">
            <h3 id="browser-status-heading">当前浏览器运行状态</h3>
            {view && (
              <>
                <StatusPill
                  tone={isCdpActive ? 'ok' : 'neutral'}
                  size="sm"
                  dot={isCdpActive && view.available}
                >
                  {isCdpActive ? '已接管本机 Chrome (CDP)' : '内置 Chromium'}
                </StatusPill>
                <StatusPill
                  tone={view.available ? 'ok' : isTransitioning ? 'info' : 'warn'}
                  size="sm"
                  pulse={isTransitioning}
                >
                  {view.available ? '运行时可用' : isTransitioning ? '连接中…' : '运行时不可用'}
                </StatusPill>
              </>
            )}
          </div>
          <p>支持免重启切换内置 Chromium 与本机 Chrome（CDP）远程调试接入。</p>
        </div>

        {loading && !view && (
          <p className="settings-status" role="status">正在读取浏览器运行状态…</p>
        )}

        {loadError && !view && (
          <div className="settings-inline-actions">
            <p className="settings-status" role="alert">{loadError}</p>
            <ActionButton variant="secondary" size="sm" label="重试" onClick={() => void load()} />
          </div>
        )}

        {view && (
          <div className="browser-settings-status-card" role="status">
            <div className="browser-settings-meta">
              <p className="settings-status">
                {view.reason
                  || (view.available
                    ? (isCdpActive
                      ? '已接入本机 Chrome，智能体将复用该浏览器的页面与登录态。'
                      : `当前使用内置 Chromium 运行${view.headless ? '（无头模式）' : ''}。`)
                    : '浏览器运行时当前未就绪，可尝试刷新或接入本机 Chrome (CDP)。')}
              </p>
              {view.cdpEndpoint && (
                <p className="settings-status">
                  当前 CDP 端点：<code className="browser-settings-endpoint-code">{view.cdpEndpoint}</code>
                </p>
              )}
            </div>
            <div className="settings-inline-actions">
              <ActionButton
                variant="ghost"
                size="sm"
                label={loading ? '刷新中…' : '刷新状态'}
                disabled={loading || saving}
                onClick={() => void load()}
              />
            </div>
          </div>
        )}
      </section>

      <section className="settings-group" aria-labelledby="browser-cdp-heading">
        <div className="settings-group-heading">
          <h3 id="browser-cdp-heading">本机 Chrome (CDP) 端点配置</h3>
          <p>
            接入本机已开启调试端口的 Chrome，可复用已有登录态、Cookie 与证书。出于安全限制，仅允许本机回环地址（<code>127.0.0.1</code> / <code>localhost</code> / <code>[::1]</code>），不暴露外网。
          </p>
        </div>

        <form
          className="settings-form"
          onSubmit={event => {
            event.preventDefault();
            if (!saving && !probing) void saveEndpoint(endpoint);
          }}
          onKeyDown={event => {
            if (event.key === 'Enter' && (event.nativeEvent.isComposing || event.keyCode === 229)) {
              event.preventDefault();
            }
          }}
        >
          <TextInput
            id="browser-cdp-endpoint"
            label="CDP 调试端点"
            size="lg"
            width="100%"
            inputMode="url"
            hasSpellCheck={false}
            autoComplete="off"
            placeholder={DEFAULT_CDP_ENDPOINT}
            value={endpoint}
            isDisabled={saving || probing}
            onChange={value => {
              dirtyRef.current = true;
              setEndpoint(value);
              setProbeError('');
            }}
          />
          <p className="settings-status">
            仅限本机回环地址（如 <code>http://127.0.0.1:9222</code>、<code>http://localhost:9222</code> 或 <code>http://[::1]:9222</code>）；留空保存将使用内置 Chromium。
          </p>

          <div className="settings-form-actions">
            {hasSavedCdp && (
              <ActionButton
                id="browser-cdp-reset"
                type="button"
                variant="secondary"
                className="browser-cdp-reset-btn"
                label="切回内置浏览器"
                disabled={saving || probing}
                onClick={() => void saveEndpoint('')}
              />
            )}
            <div>
              <ActionButton
                id="browser-cdp-probe"
                type="button"
                variant="secondary"
                label={probing ? '探测中…' : '测试连接'}
                disabled={saving || probing}
                aria-busy={probing}
                onClick={() => void runProbe()}
              />
              <ActionButton
                id="browser-cdp-save"
                type="submit"
                variant="primary"
                label={saving ? '保存中…' : '保存并生效'}
                disabled={saving || probing}
                aria-busy={saving}
              />
            </div>
          </div>

          {probeResult && (
            <div
              id="browser-cdp-probe-result"
              className={`browser-settings-probe${probeResult.ok ? ' is-ok' : ' is-error'}`}
              role={probeResult.ok ? 'status' : 'alert'}
            >
              {probeResult.ok ? (
                <>
                  <strong>已连接到本机 Chrome</strong>
                  <p className="settings-status">
                    浏览器版本：{probeResult.browser || '未知'}
                    {probeResult.protocolVersion ? ` · 协议版本：${probeResult.protocolVersion}` : ''}
                    {probeResult.endpoint ? ` · 端点：${probeResult.endpoint}` : ''}
                  </p>
                </>
              ) : (
                <>
                  <strong>无法连接到本机 Chrome</strong>
                  <p className="settings-status">
                    {probeResult.error || '未能访问调试端口，请确认已用下方命令启动 Chrome。'}
                  </p>
                </>
              )}
            </div>
          )}

          {probeError && (
            <p className="settings-status" role="alert">{probeError}</p>
          )}

          {feedback && (
            <p className="settings-status" role={feedback.isError ? 'alert' : 'status'}>{feedback.text}</p>
          )}
        </form>
      </section>

      <section className="settings-group" aria-labelledby="browser-guide-heading">
        <div className="settings-group-heading">
          <h3 id="browser-guide-heading">跨平台一键启动本机 Chrome</h3>
          <p>选择操作系统并复制命令，启动带远程调试端口的独立 Chrome 窗口，再点上方「测试连接」验证。</p>
        </div>

        <div className="browser-settings-guide">
          <div className="browser-settings-guide-head">
            <SegmentedControl
              id="browser-cdp-platform"
              label="选择操作系统"
              value={platform}
              onChange={value => {
                setPlatform(value as BrowserGuidePlatform);
                setCopied(false);
                setCopyFeedback(null);
              }}
            >
              <SegmentedControlItem value="macos" label="macOS" />
              <SegmentedControlItem value="windows" label="Windows" />
              <SegmentedControlItem value="linux" label="Linux" />
            </SegmentedControl>
            <ActionButton
              id="browser-cdp-copy-cmd"
              type="button"
              size="sm"
              variant="secondary"
              icon={<Icon name={copied ? 'check' : 'copy'} />}
              label={copied ? '已复制' : '复制命令'}
              onClick={() => void copyLaunchCommand()}
            />
          </div>

          <p className="settings-status">{guide.shellHint}</p>
          <pre ref={cmdBoxRef} className="browser-settings-cmd-box" tabIndex={0}>
            <code>{guide.command}</code>
          </pre>

          {copyFeedback && (
            <p className="settings-status" role={copyFeedback.isError ? 'alert' : 'status'}>
              {copyFeedback.text}
            </p>
          )}

          <p className="browser-settings-note">
            提醒：务必指定独立的 <code>--user-data-dir</code> 目录，否则 Chrome 会复用已有实例并忽略远程调试端口参数。
          </p>
        </div>
      </section>
    </>
  );
}
