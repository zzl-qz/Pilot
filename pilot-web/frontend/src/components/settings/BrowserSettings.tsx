import { useCallback, useEffect, useRef, useState } from "react";
import { TextInput } from "@astryxdesign/core/TextInput";
import { SegmentedControl, SegmentedControlItem } from "@astryxdesign/core/SegmentedControl";
import { Switch } from "@astryxdesign/core/Switch";
import {
  api,
  type BrowserCdpCandidate,
  type BrowserCdpLaunchPayload,
  type BrowserCdpProbePayload,
  type BrowserEgoProbePayload,
  type BrowserSettingsPayload
} from "../../api.js";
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

export function isBrowserRuntimeTransitioning(
  view: Pick<BrowserSettingsPayload, 'available' | 'reason' | 'lazyDeferred'> | null
): boolean {
  if (!view || view.available || view.lazyDeferred) return false;
  return /正在|准备|连接中|切换/.test(view.reason || '');
}

/** 归一化外部站点放行域名列表（逗号/分号/换行分隔，自动去空与去重）。 */
export function normalizeCdpAllowHosts(raw: string): string {
  const seen = new Set<string>();
  const out: string[] = [];
  for (const part of String(raw || '').split(/[\s,;，；]+/)) {
    const trimmed = part.trim();
    if (!trimmed) continue;
    const key = trimmed.toLowerCase();
    if (seen.has(key)) continue;
    seen.add(key);
    out.push(trimmed);
  }
  return out.join(', ');
}

/** 将本机 CDP 自动发现的来源字段映射为可读中文标签。 */
export function formatCdpCandidateSource(source: string | null | undefined): string {
  const key = String(source || '').trim().toLowerCase();
  if (!key) return '本机探测';
  if (key.includes('port') && key.includes('scan')) return '端口扫描';
  if (key.includes('devtools') || key.includes('active-port') || key.includes('profile')) return 'Chrome 调试档案';
  if (key.includes('config') || key.includes('saved')) return '已保存配置';
  if (key.includes('env')) return '环境变量';
  return String(source).trim();
}

/** 根据一键启动本机 Chrome 的返回结果生成用户可读提示。 */
export function formatCdpLaunchFeedback(result: BrowserCdpLaunchPayload | null | undefined): {
  text: string;
  isError?: boolean;
} {
  if (!result || !result.ok || !result.endpoint) {
    return {
      text: result?.error || '未能自动启动本机 Chrome，可按下方命令行手动启动。',
      isError: true
    };
  }
  return {
    text: result.alreadyRunning
      ? `检测到本机 Chrome 已在运行并接入 (${result.endpoint})，无需重启即刻生效。`
      : `已启动并接入本机 Chrome (${result.endpoint})，无需重启即刻生效。`
  };
}

export function BrowserSettings() {
  const [view, setView] = useState<BrowserSettingsPayload | null>(null);
  const [loading, setLoading] = useState(true);
  const [loadError, setLoadError] = useState('');
  const [endpoint, setEndpoint] = useState('');
  const [allowHosts, setAllowHosts] = useState('');
  const [trustedDomainInput, setTrustedDomainInput] = useState('');
  const [persistentProfile, setPersistentProfile] = useState(false);
  const [profileSaving, setProfileSaving] = useState(false);
  const [profileFeedback, setProfileFeedback] = useState<{ text: string; isError?: boolean } | null>(null);
  const [saving, setSaving] = useState(false);
  const [probing, setProbing] = useState(false);
  const [discovering, setDiscovering] = useState(false);
  const [discoverSearched, setDiscoverSearched] = useState(false);
  const [candidates, setCandidates] = useState<BrowserCdpCandidate[]>([]);
  const [discoverError, setDiscoverError] = useState('');
  const [launching, setLaunching] = useState(false);
  const [preparing, setPreparing] = useState(false);
  const [probingEgo, setProbingEgo] = useState(false);
  const [egoProbe, setEgoProbe] = useState<BrowserEgoProbePayload | null>(null);
  const [probeResult, setProbeResult] = useState<BrowserCdpProbePayload | null>(null);
  const [probeError, setProbeError] = useState('');
  const [feedback, setFeedback] = useState<{ text: string; isError?: boolean } | null>(null);
  const [platform, setPlatform] = useState<BrowserGuidePlatform>(() => detectBrowserGuidePlatform());
  const [copied, setCopied] = useState(false);
  const [copyFeedback, setCopyFeedback] = useState<{ text: string; isError?: boolean } | null>(null);

  const sequenceRef = useRef(0);
  const dirtyRef = useRef(false);
  const dirtyAllowHostsRef = useRef(false);
  const copyTimerRef = useRef<ReturnType<typeof setTimeout> | null>(null);
  const cmdBoxRef = useRef<HTMLPreElement>(null);

  const applyView = useCallback((data: BrowserSettingsPayload, forceSync = false) => {
    setView(data);
    setPersistentProfile(Boolean(data.persistentProfile));
    if (forceSync || !dirtyRef.current) {
      setEndpoint(data.cdpEndpoint || '');
      dirtyRef.current = false;
    }
    if (forceSync || !dirtyAllowHostsRef.current) {
      setAllowHosts(data.cdpAllowHosts || '');
      dirtyAllowHostsRef.current = false;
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
    if (probing || saving || launching) return;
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

  async function persistCdpConfig(
    nextEndpoint: string,
    options?: { includeAllowHosts?: boolean; engineMode?: 'builtin' | 'cdp' | 'ego'; successText?: string }
  ) {
    const trimmed = nextEndpoint.trim();
    if (!isLoopbackCdpEndpoint(trimmed)) {
      setFeedback({
        text: '仅允许本机回环地址（127.0.0.1、localhost 或 [::1]），留空则使用内置 Chromium。',
        isError: true
      });
      return false;
    }
    setSaving(true);
    setFeedback(null);
    try {
      const payload: {
        cdpEndpoint?: string;
        cdpAllowHosts?: string;
        engineMode?: 'builtin' | 'cdp' | 'ego';
      } = { cdpEndpoint: trimmed };
      if (options?.includeAllowHosts) {
        payload.cdpAllowHosts = normalizeCdpAllowHosts(allowHosts);
      }
      if (options?.engineMode) {
        payload.engineMode = options.engineMode;
      } else if (options?.includeAllowHosts && view?.activeMode && trimmed === (view.cdpEndpoint || '').trim()) {
        // 仅修改放行域名而未改动 CDP 端点时，保持用户当前引擎模式（如 builtin / ego），避免意外切回 CDP。
        payload.engineMode = view.activeMode;
      }
      const saved = await api.saveBrowserSettings(payload);
      if (saved) applyView(saved, true);
      if (!trimmed) {
        setProbeResult(null);
        setProbeError('');
      }
      syncSessionBrowserStatus();
      const keptNonCdp = payload.engineMode && payload.engineMode !== 'cdp';
      let defaultSuccessText = '已切回内置 Chromium 浏览器，无需重启服务即刻生效。';
      if (keptNonCdp) {
        defaultSuccessText = '已保存浏览器放行配置，无需重启服务即刻生效。';
      } else if (trimmed) {
        defaultSuccessText = '已保存并切换至本机 Chrome (CDP)，无需重启服务即刻生效。';
      }
      setFeedback({ text: options?.successText || defaultSuccessText });
      return true;
    } catch (failure) {
      setFeedback({
        text: errorInfo(failure).message || '保存浏览器配置失败，请检查端点格式。',
        isError: true
      });
      return false;
    } finally {
      setSaving(false);
    }
  }

  async function addTrustedDomain() {
    if (saving || probing || launching) return;
    const normalized = normalizeCdpAllowHosts(trustedDomainInput);
    if (!normalized) return;
    setSaving(true);
    setFeedback(null);
    try {
      const existing = Array.isArray(view?.trustedDomains) ? view.trustedDomains : [];
      const merged = normalizeCdpAllowHosts([...existing, normalized].join(','));
      const saved = await api.saveBrowserSettings({ trustedDomains: merged });
      if (saved) applyView(saved, false);
      setTrustedDomainInput('');
      setFeedback({ text: `已将 ${normalized} 加入永久允许域名，无需重启即刻生效。` });
    } catch (failure) {
      setFeedback({
        text: errorInfo(failure).message || '添加永久允许域名失败，请检查域名格式。',
        isError: true
      });
    } finally {
      setSaving(false);
    }
  }

  async function saveEndpoint(nextEndpoint: string, includeAllowHosts = true) {
    if (saving || probing || launching) return;
    await persistCdpConfig(nextEndpoint, { includeAllowHosts });
  }

  async function togglePersistentProfile(next: boolean) {
    if (profileSaving || saving || loading || !view) return;
    const previous = persistentProfile;
    setPersistentProfile(next);
    setProfileSaving(true);
    setProfileFeedback(null);
    try {
      const saved = await api.saveBrowserSettings({ persistentProfile: next });
      if (saved) applyView(saved, false);
      syncSessionBrowserStatus();
      setProfileFeedback({
        text: next
          ? '已开启持久化浏览器档案，无需重启即刻生效。'
          : '已关闭持久化浏览器档案（切回会话级临时档案），无需重启即刻生效。'
      });
    } catch (failure) {
      setPersistentProfile(previous);
      setProfileFeedback({
        text: errorInfo(failure).message || '更新浏览器档案设置失败，请重试。',
        isError: true
      });
    } finally {
      setProfileSaving(false);
    }
  }

  async function runDiscover() {
    if (discovering || saving || probing || launching) return;
    setDiscovering(true);
    setDiscoverError('');
    try {
      const res = await api.discoverBrowserCdp();
      setCandidates(Array.isArray(res?.candidates) ? res.candidates : []);
      setDiscoverSearched(true);
    } catch (failure) {
      setDiscoverSearched(true);
      setCandidates([]);
      setDiscoverError(errorInfo(failure).message || '扫描本机 Chrome 调试端口失败，请重试。');
    } finally {
      setDiscovering(false);
    }
  }

  async function connectCandidate(candidate: BrowserCdpCandidate) {
    if (saving || probing || launching) return;
    setEndpoint(candidate.endpoint);
    dirtyRef.current = false;
    setProbeError('');
    await persistCdpConfig(candidate.endpoint, {
      includeAllowHosts: true,
      engineMode: 'cdp',
      successText: `已接入本机浏览器 (${candidate.endpoint})，无需重启即刻生效。`
    });
  }

  async function runLaunch() {
    if (launching || saving || probing || discovering || view?.desktopAvailable === false) return;
    setLaunching(true);
    setFeedback(null);
    setProbeError('');
    try {
      const res = await api.launchBrowserCdp();
      const launchMsg = formatCdpLaunchFeedback(res);
      if (!res?.ok || !res.endpoint) {
        setFeedback(launchMsg);
        return;
      }
      setEndpoint(res.endpoint);
      dirtyRef.current = false;
      await persistCdpConfig(res.endpoint, {
        includeAllowHosts: true,
        engineMode: 'cdp',
        successText: launchMsg.text
      });
    } catch (failure) {
      setFeedback({
        text: errorInfo(failure).message || '一键启动本机 Chrome 失败，可改用下方命令手动启动。',
        isError: true
      });
    } finally {
      setLaunching(false);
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

  async function runProbeEgo() {
    if (probingEgo || saving || launching) return;
    setProbingEgo(true);
    setFeedback(null);
    try {
      const res = await api.probeBrowserEgo();
      if (res) setEgoProbe(res);
      await load();
    } catch (failure) {
      setEgoProbe({
        ok: false,
        executable: '',
        version: '',
        error: errorInfo(failure).message || '探测本机 Ego Lite 失败，请确认是否已安装。'
      });
    } finally {
      setProbingEgo(false);
    }
  }

  async function switchEngineMode(nextMode: 'builtin' | 'cdp' | 'ego') {
    if (saving || probing || launching || !view || view.activeMode === nextMode) return;
    if (nextMode === 'cdp') {
      const target = endpoint.trim() || view.cdpEndpoint || DEFAULT_CDP_ENDPOINT;
      setEndpoint(target);
      await persistCdpConfig(target, {
        includeAllowHosts: true,
        engineMode: 'cdp',
        successText: `已切换至本机 Chrome (CDP) 模式（${target}），无需重启即刻生效。`
      });
      return;
    }
    setSaving(true);
    setFeedback(null);
    try {
      const saved = await api.saveBrowserSettings({ engineMode: nextMode });
      if (saved) applyView(saved, false);
      syncSessionBrowserStatus();
      setFeedback({
        text: nextMode === 'ego'
          ? '已切换至 Ego Lite 外部桥接引擎，保留 Pilot 安全守卫与事实证据通道。'
          : '已切换至 Pilot 内置 Stealth 引擎（零外置依赖），无需重启即刻生效。'
      });
    } catch (failure) {
      setFeedback({
        text: errorInfo(failure).message || '切换浏览器引擎模式失败，请稍后重试。',
        isError: true
      });
    } finally {
      setSaving(false);
    }
  }

  async function runPrepareBuiltin() {
    if (preparing || saving || launching) return;
    setPreparing(true);
    setFeedback(null);
    try {
      const next = await api.prepareBrowserRuntime();
      if (next) applyView(next);
      syncSessionBrowserStatus();
      setFeedback({ text: '已触发内置浏览器后台准备，首次下载 Chromium 完成后将自动就绪。' });
    } catch (failure) {
      setFeedback({ text: errorInfo(failure).message || '触发内置浏览器准备失败，请稍后重试。', isError: true });
    } finally {
      setPreparing(false);
    }
  }

  const isCdpActive = view?.activeMode === 'cdp';
  const isEgoActive = view?.activeMode === 'ego';
  const hasSavedCdp = Boolean(view?.cdpEndpoint || isCdpActive);
  const desktopUnavailable = view?.desktopAvailable === false;
  const isLazyDeferred = Boolean(view && !view.available && view.lazyDeferred);
  const isTransitioning = isBrowserRuntimeTransitioning(view);
  const guide = CDP_LAUNCH_COMMANDS[platform];
  let modePillLabel = '内置 Stealth 引擎';
  let modePillTone: 'ok' | 'info' | 'neutral' = 'neutral';
  if (isCdpActive) {
    modePillLabel = '已接管本机 Chrome (CDP)';
    modePillTone = 'ok';
  } else if (isEgoActive) {
    modePillLabel = 'Ego Lite 桥接';
    modePillTone = 'info';
  }
  let defaultStatusSummary = '浏览器运行时当前未就绪，可尝试刷新、切换引擎或接入本机 Chrome (CDP)。';
  if (view?.available) {
    if (isCdpActive) {
      defaultStatusSummary = '已接入本机 Chrome，智能体将复用该浏览器的页面与登录态。';
    } else if (isEgoActive) {
      defaultStatusSummary = '已接入本机 Ego Lite 引擎，继续受 Pilot 安全护栏与证据审计保护。';
    } else {
      defaultStatusSummary = `当前使用内置 Stealth Chromium 运行${view.headless ? '（无头模式）' : ''}。`;
    }
  }
  const egoReady = egoProbe ? egoProbe.ok : Boolean(view?.egoAvailable);
  const egoVersionText = egoProbe?.version || view?.egoVersion || '';
  const egoPathText = egoProbe?.executable || view?.egoPath || '';
  let egoSummaryText = egoProbe?.error || '本机未安装 Ego Lite 时可直接使用内置 Stealth 引擎，全部核心能力无需外部依赖。';
  if (egoReady) {
    const pathSuffix = egoPathText ? ` · ${egoPathText}` : '';
    egoSummaryText = `本机已检测到 Ego Lite（${egoVersionText || '可用'}）${pathSuffix}`;
  }
  let statusPillTone: 'ok' | 'info' | 'warn' | 'neutral' = 'warn';
  let statusPillLabel = '运行时不可用';
  if (view?.available) {
    statusPillTone = 'ok';
    statusPillLabel = '运行时可用';
  } else if (isLazyDeferred) {
    statusPillTone = 'neutral';
    statusPillLabel = '按需待命';
  } else if (isTransitioning) {
    statusPillTone = 'info';
    statusPillLabel = '准备中…';
  }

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
                  tone={modePillTone}
                  size="sm"
                  dot={(isCdpActive || isEgoActive) && view.available}
                >
                  {modePillLabel}
                </StatusPill>
                <StatusPill
                  tone={statusPillTone}
                  size="sm"
                  pulse={isTransitioning}
                >
                  {statusPillLabel}
                </StatusPill>
              </>
            )}
          </div>
          <p>支持免重启在 Pilot 内置 Stealth 引擎、本机 Chrome (CDP) 与 Ego Lite 桥接之间热切换。</p>
        </div>

        {view && (
          <div className="browser-settings-profile-card">
            <div className="browser-settings-guide-head">
              <SegmentedControl
                id="browser-engine-mode"
                label="选择浏览器引擎模式"
                value={view.activeMode}
                onChange={(value) => { void switchEngineMode(value as 'builtin' | 'cdp' | 'ego'); }}
              >
                <SegmentedControlItem value="builtin" label="内置 Stealth" />
                <SegmentedControlItem value="cdp" label="本机 Chrome (CDP)" />
                <SegmentedControlItem value="ego" label="Ego Lite 桥接" />
              </SegmentedControl>
              <ActionButton
                id="browser-ego-probe"
                type="button"
                variant="ghost"
                size="xs"
                label={probingEgo ? '检测中…' : '检测 Ego Lite'}
                disabled={probingEgo || saving || launching}
                onClick={() => void runProbeEgo()}
              />
            </div>
            <p className="settings-status" role="status">
              {egoSummaryText}
            </p>
          </div>
        )}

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
                {view.reason || defaultStatusSummary}
              </p>
              {view.cdpEndpoint && (
                <p className="settings-status">
                  当前 CDP 端点：<code className="browser-settings-endpoint-code">{view.cdpEndpoint}</code>
                </p>
              )}
            </div>
            <div className="settings-inline-actions">
              {isLazyDeferred && (
                <ActionButton
                  id="browser-prepare-builtin"
                  variant="primary"
                  size="sm"
                  label={preparing ? '正在启动准备…' : '立即启用内置浏览器'}
                  disabled={preparing || loading || saving || launching}
                  onClick={() => void runPrepareBuiltin()}
                />
              )}
              <ActionButton
                variant="ghost"
                size="sm"
                label={loading ? '刷新中…' : '刷新状态'}
                disabled={loading || saving || launching || preparing}
                onClick={() => void load()}
              />
            </div>
          </div>
        )}

        <div className="browser-settings-profile-card">
          <Switch
            id="browser-persistent-profile"
            label="持久化浏览器档案（跨会话保留 Cookie 与登录态）"
            description={isCdpActive
              ? '外部 Chrome 已直接使用自身档案；此开关仅对内置 Chromium 生效。'
              : '开启后，内置 Chromium 会在本机独立档案目录中持久化保留 Cookie 与登录态。'}
            labelPosition="start"
            labelSpacing="spread"
            width="100%"
            value={persistentProfile}
            isLoading={profileSaving}
            isDisabled={profileSaving || loading || saving || !view}
            onChange={(checked) => { void togglePersistentProfile(checked); }}
          />
          {profileFeedback && (
            <p className="settings-status" role={profileFeedback.isError ? 'alert' : 'status'}>
              {profileFeedback.text}
            </p>
          )}
        </div>
      </section>

      <section className="settings-group" aria-labelledby="browser-cdp-heading">
        <div className="settings-group-heading">
          <h3 id="browser-cdp-heading">本机 Chrome (CDP) 端点配置</h3>
          <p>
            接入本机已开启调试端口的 Chrome，可复用已有登录态、Cookie 与证书。出于安全限制，仅允许本机回环地址（<code>127.0.0.1</code> / <code>localhost</code> / <code>[::1]</code>），不暴露外网。
          </p>
        </div>

        <div className="browser-cdp-quick-panel">
          <div className="browser-cdp-quick-bar">
            <ActionButton
              id="browser-cdp-discover"
              type="button"
              variant="secondary"
              size="sm"
              icon={<Icon name="search" />}
              label={discovering ? '扫描中…' : '扫描本机端口'}
              disabled={discovering || launching || saving || probing}
              aria-busy={discovering}
              onClick={() => void runDiscover()}
            />
            <ActionButton
              id="browser-cdp-launch"
              type="button"
              variant="primary"
              size="sm"
              icon={<Icon name="globe" />}
              label={launching ? '启动中…' : '一键启动本机 Chrome'}
              disabled={launching || saving || probing || discovering || desktopUnavailable}
              title={desktopUnavailable
                ? '当前无交互桌面，暂不支持一键启动本机 Chrome'
                : '自动查找本机 Chrome/Edge 并以独立调试端口启动后接入'}
              aria-busy={launching}
              onClick={() => void runLaunch()}
            />
          </div>
          {desktopUnavailable && (
            <p className="settings-status" role="status">
              当前环境无交互桌面，无法一键拉起 Chrome 窗口；可继续使用内置 Chromium 或通过手动命令启动。
            </p>
          )}
          {discoverError && (
            <p className="settings-status" role="alert">{discoverError}</p>
          )}
          {discoverSearched && !discoverError && (
            candidates.length > 0
              ? (
                <ul className="browser-cdp-candidates" aria-label="已发现的本机调试浏览器">
                  {candidates.map((item) => (
                    <li key={item.endpoint} className="browser-cdp-candidate">
                      <div className="browser-cdp-candidate-info">
                        <div className="browser-cdp-candidate-head">
                          <strong>{item.browser || '本机 Chrome / Edge'}</strong>
                          <StatusPill tone="neutral" size="sm">
                            {formatCdpCandidateSource(item.source)}
                          </StatusPill>
                        </div>
                        <p className="settings-status">
                          <code className="browser-settings-endpoint-code">{item.endpoint}</code>
                          {` · ${item.tabCount} 个打开标签`}
                          {item.protocolVersion ? ` · 协议 ${item.protocolVersion}` : ''}
                        </p>
                      </div>
                      <ActionButton
                        type="button"
                        variant="secondary"
                        size="xs"
                        label="一键接入"
                        disabled={saving || probing || launching}
                        onClick={() => void connectCandidate(item)}
                      />
                    </li>
                  ))}
                </ul>
              )
              : (
                <p className="settings-status" role="status">
                  未发现已开启调试端口的本机浏览器，可直接点击「一键启动本机 Chrome」。
                </p>
              )
          )}
        </div>

        <form
          className="settings-form"
          onSubmit={event => {
            event.preventDefault();
            if (!saving && !probing && !launching) void saveEndpoint(endpoint, true);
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
            isDisabled={saving || probing || launching}
            onChange={value => {
              dirtyRef.current = true;
              setEndpoint(value);
              setProbeError('');
            }}
          />
          <p className="settings-status">
            仅限本机回环地址（如 <code>http://127.0.0.1:9222</code>、<code>http://localhost:9222</code> 或 <code>http://[::1]:9222</code>）；留空保存将使用内置 Chromium。
          </p>

          <TextInput
            id="browser-cdp-allow-hosts"
            label="外部站点放行域名（可选）"
            size="lg"
            width="100%"
            hasSpellCheck={false}
            autoComplete="off"
            placeholder="例如 github.com, *.example.com"
            value={allowHosts}
            isDisabled={saving || probing || launching}
            onChange={value => {
              dirtyAllowHostsRef.current = true;
              setAllowHosts(value);
            }}
          />
          <p className="settings-status">
            本机回环地址（localhost / 127.0.0.1）默认放行；外部站点在审批时点击「始终允许」会自动加入永久白名单，也可在此手动增删。
          </p>
          <div className="settings-inline-actions is-field-row">
            <TextInput
              id="browser-trusted-domain-input"
              label="添加永久允许域名"
              size="sm"
              hasSpellCheck={false}
              autoComplete="off"
              placeholder="例如 docs.github.com"
              value={trustedDomainInput}
              isDisabled={saving || probing || launching}
              onChange={setTrustedDomainInput}
            />
            <ActionButton
              id="browser-trusted-domain-add"
              type="button"
              size="sm"
              variant="secondary"
              label="添加"
              disabled={saving || probing || launching || !trustedDomainInput.trim()}
              onClick={() => void addTrustedDomain()}
            />
          </div>
          {Array.isArray(view?.trustedDomains) && view.trustedDomains.length > 0 && (
            <div className="settings-template-bar" role="region" aria-label="已永久允许的浏览器域名">
              <span className="settings-template-label">已永久允许的域名：</span>
              {view.trustedDomains.map((domain) => (
                <ActionButton
                  key={domain}
                  type="button"
                  size="xs"
                  variant="subtle"
                  label={`${domain} ×`}
                  disabled={saving || probing || launching}
                  title={`从永久白名单移除 ${domain}`}
                  onClick={async () => {
                    const remaining = (view.trustedDomains || []).filter((item) => item !== domain).join(',');
                    const saved = await api.saveBrowserSettings({ trustedDomains: remaining });
                    if (saved) applyView(saved, false);
                  }}
                />
              ))}
            </div>
          )}

          <div className="settings-form-actions">
            {hasSavedCdp && (
              <ActionButton
                id="browser-cdp-reset"
                type="button"
                variant="secondary"
                className="browser-cdp-reset-btn"
                label="切回内置浏览器"
                disabled={saving || probing || launching}
                onClick={() => void saveEndpoint('', false)}
              />
            )}
            <div>
              <ActionButton
                id="browser-cdp-probe"
                type="button"
                variant="secondary"
                label={probing ? '探测中…' : '测试连接'}
                disabled={saving || probing || launching}
                aria-busy={probing}
                onClick={() => void runProbe()}
              />
              <ActionButton
                id="browser-cdp-save"
                type="submit"
                variant="primary"
                label="保存并生效"
                loadingLabel="保存中…"
                loading={saving}
                disabled={probing || launching}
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
