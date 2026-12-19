import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { apiJson } from '../../../api.js';
import { humanizeError } from '../../../lib/errors.js';
import { openExternalUrl } from '../../../lib/external-links.js';
import { ActionButton } from '../../ui/ActionButton.js';
import { IconActionButton } from '../../ui/IconActionButton.js';
import { SelectField } from '../../ui/SelectField.js';
import { StatusPill } from '../../ui/StatusPill.js';
import './BrowserHumanToolbar.css';

type BrowserHumanToolbarProps = {
  sessionId: string | null;
  currentUrl: string;
  activeHandoff?: { id: string; reason?: string; kind?: string; url?: string } | null;
  onOpenExternal?: (url: string) => void;
  onOpenBackground?: (url: string) => void;
  onHandoffResumed?: () => void;
};
type CertPayload = {
  available?: boolean; origin?: string; isSecure?: boolean; state?: string;
  subjectName?: string; issuer?: string; validTo?: string | null; protocol?: string; note?: string;
};
type BrowserProfileItem = { id: string; label: string; hasStorageState?: boolean };
type ProfilesPayload = { profiles?: BrowserProfileItem[]; activeProfileId?: string; siteBindings?: Record<string, string> };
type DownloadItem = { id: string; filename: string; savedPath?: string; bytes?: number; securityStatus?: string; securityReason?: string };
type ActionResultPayload = { ok?: boolean; error?: string; filename?: string };
type PopoverKind = 'cert' | 'profiles' | 'downloads' | 'menu' | null;

function parseUrlParts(raw: string) {
  try {
    const parsed = new URL(raw);
    if (parsed.protocol !== 'http:' && parsed.protocol !== 'https:') return { origin: '', host: '', protocol: parsed.protocol };
    return { origin: parsed.origin, host: parsed.hostname.toLowerCase(), protocol: parsed.protocol };
  } catch (ignored) {
    void ignored;
    return { origin: '', host: '', protocol: '' };
  }
}

function formatBytes(bytes?: number) {
  const n = Number(bytes || 0);
  if (!Number.isFinite(n) || n <= 0) return '0 B';
  if (n < 1024) return `${n} B`;
  if (n < 1024 * 1024) return `${(n / 1024).toFixed(1)} KB`;
  return `${(n / (1024 * 1024)).toFixed(1)} MB`;
}

function resolveBoundProfile(host: string, bindings: Record<string, string>, fallback: string) {
  if (!host) return fallback;
  if (bindings[host]) return bindings[host];
  const parts = host.split('.');
  for (let i = 1; i < parts.length - 1; i += 1) {
    const parent = parts.slice(i).join('.');
    if (bindings[parent]) return bindings[parent];
  }
  return fallback;
}

function downloadVerdict(status?: string): { tone: 'ok' | 'danger' | 'warn'; label: string } {
  if (status === 'blocked') return { tone: 'danger', label: '已拦截' };
  if (status === 'warning') return { tone: 'warn', label: '警告' };
  return { tone: 'ok', label: '已放行' };
}

function certBadge(cert: CertPayload | null): { tone: 'ok' | 'warn' | 'neutral'; label: string } {
  if (cert?.isSecure) return { tone: 'ok', label: '安全连接' };
  if (cert?.state === 'local-http') return { tone: 'neutral', label: '本机开发' };
  if (cert?.state === 'insecure') return { tone: 'warn', label: '非加密 HTTP' };
  return { tone: 'neutral', label: '未激活' };
}

function SecurityIcon({ state }: { state: 'secure' | 'warn' | 'neutral' }) {
  if (state === 'secure') {
    return (
      <svg width="14" height="14" viewBox="0 0 16 16" fill="none" stroke="currentColor" strokeWidth="1.4" aria-hidden="true">
        <rect x="3.5" y="7" width="9" height="6.5" rx="1.5" /><path d="M5.5 7V5a2.5 2.5 0 0 1 5 0v2" />
      </svg>
    );
  }
  if (state === 'warn') {
    return (
      <svg width="14" height="14" viewBox="0 0 16 16" fill="none" stroke="currentColor" strokeWidth="1.4" aria-hidden="true">
        <path d="M8 2.5 14 13H2L8 2.5Z" /><path d="M8 6.5v3M8 11.2h.01" />
      </svg>
    );
  }
  return (
    <svg width="14" height="14" viewBox="0 0 16 16" fill="none" stroke="currentColor" strokeWidth="1.4" aria-hidden="true">
      <circle cx="8" cy="8" r="5.5" /><path d="M8 7v3.5M8 4.8h.01" />
    </svg>
  );
}

const sendJson = <T,>(url: string, body: Record<string, unknown>, method: 'POST' | 'PUT' = 'POST') =>
  apiJson<T>(url, { method, headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body) });

export function BrowserHumanToolbar({
  sessionId, currentUrl, activeHandoff = null, onOpenExternal, onOpenBackground, onHandoffResumed
}: BrowserHumanToolbarProps) {
  const rootRef = useRef<HTMLDivElement>(null);
  const [openPop, setOpenPop] = useState<PopoverKind>(null);
  const [cert, setCert] = useState<CertPayload | null>(null);
  const [certLoading, setCertLoading] = useState(false);
  const [confirmClear, setConfirmClear] = useState(false);
  const [profiles, setProfiles] = useState<BrowserProfileItem[]>([{ id: 'default', label: '默认' }]);
  const [activeProfileId, setActiveProfileId] = useState('default');
  const [siteBindings, setSiteBindings] = useState<Record<string, string>>({});
  const [newProfileId, setNewProfileId] = useState('');
  const [newProfileLabel, setNewProfileLabel] = useState('');
  const [creatingProfile, setCreatingProfile] = useState(false);
  const [downloads, setDownloads] = useState<DownloadItem[]>([]);
  const [imageUrl, setImageUrl] = useState('');
  const [handoffProfile, setHandoffProfile] = useState('default');
  const [rememberSite, setRememberSite] = useState(true);
  const [busy, setBusy] = useState(false);
  const [feedback, setFeedback] = useState<{ text: string; isError: boolean } | null>(null);

  const urlParts = useMemo(() => parseUrlParts(currentUrl), [currentUrl]);
  const handoffHost = useMemo(() => parseUrlParts(activeHandoff?.url || currentUrl).host, [activeHandoff?.url, currentUrl]);
  const recommendedProfile = useMemo(
    () => resolveBoundProfile(urlParts.host, siteBindings, activeProfileId),
    [urlParts.host, siteBindings, activeProfileId]
  );

  const notify = useCallback((text: string, isError = false) => setFeedback({ text, isError }), []);
  const applyProfiles = useCallback((data: ProfilesPayload | null) => {
    if (data?.profiles?.length) setProfiles(data.profiles);
    if (data?.activeProfileId) setActiveProfileId(data.activeProfileId);
    if (data?.siteBindings) setSiteBindings(data.siteBindings);
  }, []);

  const loadProfiles = useCallback(async () => {
    try { applyProfiles(await apiJson<ProfilesPayload>('/api/browser/profiles')); }
    catch (failure) { notify(humanizeError(failure, { fallback: '加载账号档案失败' }).message, true); }
  }, [applyProfiles, notify]);

  const loadDownloads = useCallback(async () => {
    if (!sessionId) return;
    try {
      const data = await apiJson<{ downloads?: DownloadItem[] }>(`/api/sessions/${encodeURIComponent(sessionId)}/browser/downloads`);
      setDownloads(Array.isArray(data?.downloads) ? data.downloads : []);
    } catch (failure) {
      notify(humanizeError(failure, { fallback: '加载下载列表失败' }).message, true);
    }
  }, [sessionId, notify]);

  const loadCert = useCallback(async () => {
    if (!sessionId) {
      setCert({ available: false, isSecure: false, state: 'unavailable', note: '当前无活动会话，无法读取证书。' });
      return;
    }
    setCertLoading(true);
    try {
      const data = await apiJson<CertPayload>(`/api/sessions/${encodeURIComponent(sessionId)}/browser/cert`);
      setCert(data || { available: false, isSecure: false, state: 'unavailable' });
    } catch (failure) {
      notify(humanizeError(failure, { fallback: '读取证书详情失败' }).message, true);
    } finally {
      setCertLoading(false);
    }
  }, [sessionId, notify]);

  useEffect(() => { void loadProfiles(); }, [loadProfiles]);
  useEffect(() => { if (sessionId) void loadDownloads(); }, [sessionId, loadDownloads]);
  useEffect(() => { setHandoffProfile(resolveBoundProfile(handoffHost, siteBindings, activeProfileId)); }, [handoffHost, siteBindings, activeProfileId]);

  useEffect(() => {
    if (!openPop) return;
    const onKeyDown = (event: KeyboardEvent) => { if (event.key === 'Escape') setOpenPop(null); };
    const onPointerDown = (event: MouseEvent) => {
      if (rootRef.current && !rootRef.current.contains(event.target as Node)) setOpenPop(null);
    };
    window.addEventListener('keydown', onKeyDown);
    window.addEventListener('mousedown', onPointerDown);
    return () => { window.removeEventListener('keydown', onKeyDown); window.removeEventListener('mousedown', onPointerDown); };
  }, [openPop]);

  async function runBusy(fallback: string, task: () => Promise<void>) {
    if (busy) return;
    setBusy(true);
    try { await task(); }
    catch (failure) { notify(humanizeError(failure, { fallback }).message, true); }
    finally { setBusy(false); }
  }

  async function copyText(text: string, label: string) {
    if (!text) { notify(`当前没有可复制的${label}`, true); return; }
    if (typeof navigator === 'undefined' || !navigator.clipboard?.writeText) {
      notify(`当前浏览器不支持自动复制${label}，请手动选中复制`, true);
      return;
    }
    try { await navigator.clipboard.writeText(text); notify(`已复制${label}`); }
    catch (failure) { notify(humanizeError(failure, { fallback: `复制${label}失败，请手动复制` }).message, true); }
  }

  function togglePopover(kind: Exclude<PopoverKind, null>) {
    if (openPop === kind) { setOpenPop(null); return; }
    setConfirmClear(false);
    setOpenPop(kind);
    if (kind === 'cert') void loadCert();
    if (kind === 'profiles') void loadProfiles();
    if (kind === 'downloads') void loadDownloads();
  }

  const handleClearSiteData = () => {
    if (!sessionId || !urlParts.origin) return;
    void runBusy('清除站点数据失败', async () => {
      const res = await sendJson<ActionResultPayload>(`/api/sessions/${encodeURIComponent(sessionId)}/browser/clear-site-data`, { origin: urlParts.origin });
      if (!res?.ok) { notify(res?.error || '清除站点数据失败', true); return; }
      setConfirmClear(false);
      notify(`已清除 ${urlParts.origin} 的 Cookie 与站点缓存`);
    });
  };

  const handleCreateProfile = () => {
    const id = newProfileId.trim().toLowerCase();
    if (!id) return;
    void runBusy('创建账号档案失败', async () => {
      applyProfiles(await sendJson<ProfilesPayload>('/api/browser/profiles', { id, label: newProfileLabel.trim() || id }));
      setActiveProfileId(id);
      setNewProfileId('');
      setNewProfileLabel('');
      setCreatingProfile(false);
      notify(`已创建账号档案：${id}`);
    });
  };

  const handleBindSite = (profileId: string) => {
    if (!urlParts.host) return;
    void runBusy('绑定站点档案失败', async () => {
      applyProfiles(await sendJson<ProfilesPayload>(`/api/browser/profiles/${encodeURIComponent(profileId)}/bind-site`, { host: urlParts.host }, 'PUT'));
      setActiveProfileId(profileId);
      notify(`已将 ${urlParts.host} 绑定至档案「${profileId}」`);
    });
  };

  const handleDeleteProfile = (profileId: string) => {
    if (profileId === 'default') return;
    void runBusy('删除账号档案失败', async () => {
      applyProfiles(await apiJson<ProfilesPayload>(`/api/browser/profiles/${encodeURIComponent(profileId)}`, { method: 'DELETE' }));
      notify(`已删除账号档案：${profileId}`);
    });
  };

  const handleSaveImage = () => {
    const src = imageUrl.trim();
    if (!sessionId || !src) return;
    void runBusy('保存图片失败', async () => {
      const res = await sendJson<ActionResultPayload>(`/api/sessions/${encodeURIComponent(sessionId)}/browser/save-image`, { imageUrl: src });
      if (!res?.ok) { notify(res?.error || '保存图片失败', true); return; }
      setImageUrl('');
      await loadDownloads();
      setOpenPop('downloads');
      notify(`已安全保存图片：${res.filename || 'image'}`);
    });
  };

  const handleOpenBackground = () => {
    if (!urlParts.origin) return;
    if (onOpenBackground) { onOpenBackground(currentUrl); setOpenPop(null); return; }
    if (!sessionId) return;
    void runBusy('后台打开标签失败', async () => {
      await sendJson(`/api/sessions/${encodeURIComponent(sessionId)}/browser/tabs/new`, { url: currentUrl });
      setOpenPop(null);
      notify('已在新标签打开当前地址');
    });
  };

  const handleOpenExternal = () => {
    if (!urlParts.origin) return;
    if (onOpenExternal) onOpenExternal(currentUrl);
    else void openExternalUrl(currentUrl).then((result) => {
      if (!result.ok) notify(result.message, true);
    });
    setOpenPop(null);
  };

  const handleResumeWithProfile = () => {
    if (!sessionId || !activeHandoff) return;
    void runBusy('保存档案并继续失败', async () => {
      const res = await sendJson<ActionResultPayload>(
        `/api/sessions/${encodeURIComponent(sessionId)}/browser/handoffs/${encodeURIComponent(activeHandoff.id)}/resume-with-profile`,
        { profileId: handoffProfile, bindSite: rememberSite, host: handoffHost }
      );
      if (!res?.ok) { notify(res?.error || '继续当前标签失败', true); return; }
      await loadProfiles();
      notify(`已保存至档案「${handoffProfile}」并交回当前标签`);
      onHandoffResumed?.();
    });
  };

  const isHttps = urlParts.protocol === 'https:';
  const isLocalHttp = urlParts.protocol === 'http:' && /^(localhost|127\.0\.0\.1|\[::1\])$/i.test(urlParts.host);
  const isInsecureHttp = urlParts.protocol === 'http:' && !isLocalHttp;
  const tlsState: 'secure' | 'warn' | 'neutral' = isHttps ? 'secure' : (isInsecureHttp ? 'warn' : 'neutral');
  const currentProfileObj = profiles.find((p) => p.id === recommendedProfile) || profiles[0];
  const badge = certBadge(cert);

  return (
    <div ref={rootRef} className="browser-human-wrap">
      <div className="browser-human-bar" role="toolbar" aria-label="浏览器安全与账号工具条">
        <IconActionButton
          variant="ghost" size="xs"
          className={tlsState === 'secure' ? 'browser-human-tls-btn is-secure' : (tlsState === 'warn' ? 'browser-human-tls-btn is-warn' : 'browser-human-tls-btn')}
          label="证书与站点数据"
          title={tlsState === 'secure' ? '查看 TLS 证书与站点数据' : (tlsState === 'warn' ? '非 HTTPS 连接，查看站点数据' : (isLocalHttp ? '本机开发连接，查看站点数据' : '查看站点数据'))}
          active={openPop === 'cert'}
          icon={<SecurityIcon state={tlsState} />}
          onClick={() => togglePopover('cert')}
        />
        <ActionButton variant="ghost" size="xs" className="browser-human-pill-btn" active={openPop === 'profiles'} onClick={() => togglePopover('profiles')}>
          <span className="browser-human-pill-content">{`档案: ${currentProfileObj?.label || activeProfileId}`}</span>
        </ActionButton>
        <div className="browser-human-spacer" />
        <ActionButton variant="ghost" size="xs" className="browser-human-pill-btn" active={openPop === 'downloads'} onClick={() => togglePopover('downloads')}>
          <span className="browser-human-pill-content">
            <span>下载</span>
            {downloads.length > 0 && <span className="browser-human-count">{downloads.length}</span>}
          </span>
        </ActionButton>
        <ActionButton variant="ghost" size="xs" className="browser-human-pill-btn" active={openPop === 'menu'} onClick={() => togglePopover('menu')}>
          快捷菜单
        </ActionButton>
      </div>

      {openPop === 'cert' && (
        <div className="browser-human-popover" role="dialog" aria-label="证书与站点数据">
          <div className="browser-human-pop-head">
            <span className="browser-human-pop-title">证书与站点数据</span>
            <StatusPill tone={badge.tone} size="sm">{certLoading ? '查询中…' : badge.label}</StatusPill>
          </div>
          {cert && (
            <dl className="browser-human-kv">
              <dt>站点</dt><dd>{cert.origin || urlParts.origin || '—'}</dd>
              <dt>主体</dt><dd>{cert.subjectName || '—'}</dd>
              <dt>签发者</dt><dd>{cert.issuer || '—'}</dd>
              <dt>有效期至</dt><dd>{cert.validTo || '—'}</dd>
              <dt>协议</dt><dd>{cert.protocol || '—'}</dd>
            </dl>
          )}
          {cert?.note && <p className="browser-human-note">{cert.note}</p>}
          {confirmClear ? (
            <div className="browser-human-row">
              <span className="browser-human-note">仅清除当前站点数据？</span>
              <div className="browser-human-group">
                <ActionButton variant="secondary" size="xs" disabled={busy} onClick={() => setConfirmClear(false)}>取消</ActionButton>
                <ActionButton variant="danger" size="xs" disabled={busy} onClick={handleClearSiteData}>确认清除</ActionButton>
              </div>
            </div>
          ) : (
            <ActionButton variant="secondary" size="xs" disabled={!sessionId || !urlParts.origin || busy} onClick={() => setConfirmClear(true)}>
              清除此站点 Cookie 与缓存
            </ActionButton>
          )}
        </div>
      )}

      {openPop === 'profiles' && (
        <div className="browser-human-popover" role="dialog" aria-label="账号档案">
          <div className="browser-human-pop-head">
            <span className="browser-human-pop-title">多账号隔离档案</span>
            <ActionButton variant="ghost" size="xs" onClick={() => setCreatingProfile((v) => !v)}>+ 新建档案</ActionButton>
          </div>
          <div className="browser-human-list">
            {profiles.map((item) => (
              <div key={item.id} className={item.id === recommendedProfile ? 'browser-human-item is-selected' : 'browser-human-item'}>
                <div className="browser-human-item-main">
                  <span className="browser-human-item-name">{item.label}</span>
                  <span className="browser-human-item-meta">{item.hasStorageState ? `${item.id} · 已存登录态` : item.id}</span>
                </div>
                <div className="browser-human-group">
                  <ActionButton variant="ghost" size="xs" onClick={() => setActiveProfileId(item.id)}>切换</ActionButton>
                  {item.id !== 'default' && (
                    <ActionButton variant="danger" size="xs" disabled={busy} onClick={() => handleDeleteProfile(item.id)}>删除</ActionButton>
                  )}
                </div>
              </div>
            ))}
          </div>
          {urlParts.host && (
            <ActionButton variant="secondary" size="xs" disabled={busy} onClick={() => handleBindSite(activeProfileId)}>
              {`绑定 ${urlParts.host} 到此档案`}
            </ActionButton>
          )}
          {creatingProfile && (
            <div className="browser-human-form">
              <input type="text" className="browser-human-input" aria-label="新档案 ID" placeholder="档案 ID（如 work、personal）" value={newProfileId} onChange={(e) => setNewProfileId(e.target.value)} />
              <input type="text" className="browser-human-input" aria-label="新档案名称" placeholder="显示名称（如 工作号）" value={newProfileLabel} onChange={(e) => setNewProfileLabel(e.target.value)} />
              <ActionButton variant="primary" size="xs" disabled={!newProfileId.trim() || busy} onClick={handleCreateProfile}>创建档案</ActionButton>
            </div>
          )}
        </div>
      )}

      {openPop === 'downloads' && (
        <div className="browser-human-popover" role="dialog" aria-label="下载抽屉">
          <div className="browser-human-pop-head">
            <span className="browser-human-pop-title">下载抽屉</span>
            <ActionButton variant="ghost" size="xs" disabled={!sessionId} onClick={() => { void loadDownloads(); }}>刷新</ActionButton>
          </div>
          <div className="browser-human-list">
            {downloads.length === 0 ? <p className="browser-human-note">当前会话暂无下载记录。</p> : downloads.map((item) => {
              const verdict = downloadVerdict(item.securityStatus);
              return (
                <div key={item.id} className="browser-human-item">
                  <div className="browser-human-item-main">
                    <span className="browser-human-item-name" title={item.filename}>{item.filename}</span>
                    <span className="browser-human-item-meta" title={item.securityReason || item.savedPath || ''}>
                      {`${formatBytes(item.bytes)}${item.securityReason ? ` · ${item.securityReason}` : ''}`}
                    </span>
                  </div>
                  <StatusPill tone={verdict.tone} size="sm">{verdict.label}</StatusPill>
                  {item.savedPath && (
                    <ActionButton variant="ghost" size="xs" onClick={() => { void copyText(item.savedPath || '', '文件路径'); }}>复制路径</ActionButton>
                  )}
                </div>
              );
            })}
          </div>
        </div>
      )}

      {openPop === 'menu' && (
        <div className="browser-human-popover" role="dialog" aria-label="快捷菜单">
          <div className="browser-human-pop-head"><span className="browser-human-pop-title">快捷操作</span></div>
          <div className="browser-human-list">
            <ActionButton variant="secondary" size="xs" disabled={!urlParts.origin} onClick={handleOpenBackground}>后台新标签打开</ActionButton>
            <ActionButton variant="secondary" size="xs" disabled={!urlParts.origin} onClick={handleOpenExternal}>系统浏览器打开</ActionButton>
            <ActionButton variant="secondary" size="xs" disabled={!currentUrl} onClick={() => { void copyText(currentUrl, '链接'); }}>复制链接</ActionButton>
          </div>
          <div className="browser-human-form">
            <input type="url" className="browser-human-input" aria-label="页面图片地址" placeholder="输入页面图片 URL（仅 http/https）" value={imageUrl} onChange={(e) => setImageUrl(e.target.value)} />
            <ActionButton variant="primary" size="xs" disabled={!sessionId || !imageUrl.trim() || busy} onClick={handleSaveImage}>保存页面图片</ActionButton>
          </div>
        </div>
      )}

      {activeHandoff && (
        <div className="browser-human-handoff" role="region" aria-label="人工接管一步续跑">
          <div className="browser-human-row">
            <StatusPill tone="warn" size="sm">{activeHandoff.kind || '人工接管'}</StatusPill>
            <span className="browser-human-note">{activeHandoff.reason || '完成登录或验证后，可一键保存档案并续跑'}</span>
          </div>
          <div className="browser-human-handoff-controls">
            <SelectField size="xs" className="browser-human-select" aria-label="选择保存登录态的账号档案" value={handoffProfile} disabled={busy} onChange={(e) => setHandoffProfile(e.target.value)}>
              {profiles.map((p) => <option key={p.id} value={p.id}>{`${p.label} (${p.id})`}</option>)}
            </SelectField>
            <label className="browser-human-check">
              <input type="checkbox" checked={rememberSite} disabled={busy || !handoffHost} onChange={(e) => setRememberSite(e.target.checked)} />
              <span>记住该站点使用此档案</span>
            </label>
            <ActionButton variant="primary" size="xs" loading={busy} loadingLabel="保存并恢复中…" disabled={!sessionId} onClick={handleResumeWithProfile}>
              我已完成登录/验证，保存档案并继续当前标签
            </ActionButton>
          </div>
        </div>
      )}

      {feedback && (
        <div className={feedback.isError ? 'browser-human-feedback is-error' : 'browser-human-feedback'} role="status">
          <span>{feedback.text}</span>
          <ActionButton variant="ghost" size="xs" onClick={() => setFeedback(null)}>关闭</ActionButton>
        </div>
      )}
    </div>
  );
}
