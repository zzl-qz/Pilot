import { useCallback, useEffect, useState, type FormEvent } from 'react';
import { ActionButton } from '../ui/ActionButton.js';
import { EmptyState } from '../ui/EmptyState.js';
import { PanelHeader } from '../ui/PanelHeader.js';
import { SelectField } from '../ui/SelectField.js';
import { SkeletonLines } from '../ui/Skeleton.js';
import { StatusPill } from '../ui/StatusPill.js';
import { apiFetch } from '../../api.js';
import './SshHostsSettings.css';

interface SshHostItem {
  id: string; name: string; host: string; port: number; username: string;
  identityFile: string; remoteWorkspace: string; strictHostKeyChecking: string;
  connectTimeoutSec: number; notes: string;
}

interface SshProbeState {
  hostId: string; reachable: boolean; latencyMs: number; remoteOs: string;
  remotePwd: string; workspaceStatus: string; message: string; hint: string;
}

interface SshExecState {
  exitCode: number; output: string; truncated: boolean; durationMs: number; timedOut: boolean; hint: string;
}

interface SshDirectoryState {
  path: string; entries: Array<{ name: string; kind: string; size: number }>;
}

interface SshHostDraft {
  id: string; name: string; host: string; port: string; username: string;
  identityFile: string; remoteWorkspace: string; strictHostKeyChecking: string;
  connectTimeoutSec: string; notes: string;
}

interface SshHostsSettingsProps {
  initialHosts?: SshHostItem[];
  initialProbes?: Record<string, SshProbeState>;
  initialDraft?: SshHostDraft | null;
  initialActiveRunnerHostId?: string;
  autoLoad?: boolean;
}

interface DraftFieldSpec {
  key: keyof SshHostDraft; id: string; label: string; placeholder: string;
  mono?: boolean; type?: 'text' | 'number'; min?: number; max?: number;
}

const SAFE_HOST_RE = /^(?:[A-Za-z0-9][A-Za-z0-9._-]{0,252}|[0-9A-Fa-f:]{2,64})$/;
const SAFE_USER_RE = /^[A-Za-z0-9_][A-Za-z0-9._-]{0,63}$/;
const CTRL_RE = /[\x00-\x1F\x7F]/;

const DRAFT_FIELDS: readonly DraftFieldSpec[] = [
  { key: 'name', id: 'ssh-field-name', label: '显示名称', placeholder: '例如 GPU 开发机' },
  { key: 'host', id: 'ssh-field-host', label: '主机地址（必填）', placeholder: '10.0.0.12 或 dev.example.com', mono: true },
  { key: 'port', id: 'ssh-field-port', label: '端口', placeholder: '22', mono: true, type: 'number', min: 1, max: 65535 },
  { key: 'username', id: 'ssh-field-user', label: '用户名（必填）', placeholder: 'ubuntu', mono: true },
  { key: 'identityFile', id: 'ssh-field-key', label: '私钥路径（支持 ~ 展开）', placeholder: '~/.ssh/id_ed25519', mono: true },
  { key: 'remoteWorkspace', id: 'ssh-field-ws', label: '远程工作目录', placeholder: '~/workspace', mono: true },
  { key: 'connectTimeoutSec', id: 'ssh-field-timeout', label: '连接超时（秒）', placeholder: '10', mono: true, type: 'number', min: 1, max: 120 }
];

export function createEmptySshDraft(): SshHostDraft {
  return {
    id: '', name: '', host: '', port: '22', username: '',
    identityFile: '~/.ssh/id_ed25519', remoteWorkspace: '~/workspace',
    strictHostKeyChecking: 'accept-new', connectTimeoutSec: '10', notes: ''
  };
}

function draftFromHost(item: SshHostItem): SshHostDraft {
  return {
    id: item.id, name: item.name, host: item.host, port: String(item.port || 22), username: item.username,
    identityFile: item.identityFile || '', remoteWorkspace: item.remoteWorkspace || '',
    strictHostKeyChecking: item.strictHostKeyChecking || 'accept-new',
    connectTimeoutSec: String(item.connectTimeoutSec || 10), notes: item.notes || ''
  };
}

export function formatSshTarget(host: Pick<SshHostItem, 'username' | 'host' | 'port'>): string {
  const base = `${host.username}@${host.host}`;
  return host.port && host.port !== 22 ? `${base}:${host.port}` : base;
}

export function validateSshHostDraft(draft: SshHostDraft): string {
  const host = draft.host.trim();
  const username = draft.username.trim();
  if (!host) return '请填写 SSH 主机地址（IP 或域名）。';
  if (host.startsWith('-') || !SAFE_HOST_RE.test(host)) return '主机地址格式非法或包含禁止的选项/元字符。';
  if (!username) return '请填写 SSH 用户名。';
  if (username.startsWith('-') || !SAFE_USER_RE.test(username)) return '用户名格式非法或包含禁止的选项/元字符。';
  const portNum = Number(draft.port.trim() || '22');
  if (!Number.isInteger(portNum) || portNum < 1 || portNum > 65535) return 'SSH 端口必须是 1 到 65535 之间的整数。';
  const timeoutNum = Number(draft.connectTimeoutSec.trim() || '10');
  if (!Number.isInteger(timeoutNum) || timeoutNum < 1 || timeoutNum > 120) return '连接超时必须是 1 到 120 秒之间的整数。';
  const keyPath = draft.identityFile.trim();
  if (keyPath && (keyPath.startsWith('-') || CTRL_RE.test(keyPath))) return '私钥路径不能以 "-" 开头或包含控制字符。';
  const workspace = draft.remoteWorkspace.trim();
  if (workspace && (workspace.startsWith('-') || CTRL_RE.test(workspace))) return '远程工作目录不能以 "-" 开头或包含控制字符。';
  return '';
}

export function resolveProbeBadge(
  probe: SshProbeState | undefined,
  testing: boolean
): { tone: 'neutral' | 'ok' | 'danger' | 'info'; label: string; pulse: boolean } {
  if (testing) return { tone: 'info', label: '测试中…', pulse: true };
  if (!probe) return { tone: 'neutral', label: '未测试', pulse: false };
  if (probe.reachable) return { tone: 'ok', label: `在线 · ${probe.latencyMs} ms`, pulse: false };
  return { tone: 'danger', label: '不可达', pulse: false };
}

async function requestJson<T>(url: string, init?: RequestInit): Promise<T> {
  // 走 apiFetch：服务端轮换工作台令牌后，403 会自动刷新 Cookie 并重放，避免设置项保存静默失败。
  const response = await apiFetch(url, { ...init, headers: { 'Content-Type': 'application/json', ...(init?.headers ?? {}) } });
  const text = await response.text();
  let parsed: unknown = null;
  if (text) {
    try {
      parsed = JSON.parse(text);
    } catch {
      parsed = { message: text };
    }
  }
  if (!response.ok) {
    const msg = parsed && typeof parsed === 'object' && 'message' in parsed && typeof parsed.message === 'string'
      ? parsed.message : `请求失败（HTTP ${response.status}）`;
    throw new Error(msg);
  }
  return parsed as T;
}

function errorMessage(error: unknown, fallback: string): string {
  return error instanceof Error && error.message ? error.message : fallback;
}

function bannerClassName(kind: 'info' | 'ok' | 'error' | undefined): string {
  if (kind === 'error') return 'ssh-hosts-banner ssh-hosts-banner--error';
  if (kind === 'ok') return 'ssh-hosts-banner ssh-hosts-banner--ok';
  return 'ssh-hosts-banner';
}

export function SshHostsSettings({
  initialHosts = [],
  initialProbes = {},
  initialDraft = null,
  initialActiveRunnerHostId = '',
  autoLoad = true
}: SshHostsSettingsProps = {}) {
  const [hosts, setHosts] = useState<SshHostItem[]>(initialHosts);
  const [probes, setProbes] = useState<Record<string, SshProbeState>>(initialProbes);
  const [testingId, setTestingId] = useState('');
  const [loading, setLoading] = useState(autoLoad && initialHosts.length === 0);
  const [busy, setBusy] = useState(false);
  const [banner, setBanner] = useState<{ kind: 'info' | 'ok' | 'error'; text: string } | null>(null);
  const [draft, setDraft] = useState<SshHostDraft | null>(initialDraft);
  const [confirmDeleteId, setConfirmDeleteId] = useState('');
  const [runnerHostId, setRunnerHostId] = useState(initialActiveRunnerHostId);
  const [execCommand, setExecCommand] = useState('uname -a && git status -s');
  const [execWorkdir, setExecWorkdir] = useState('');
  const [execBusy, setExecBusy] = useState(false);
  const [execResults, setExecResults] = useState<Record<string, SshExecState>>({});
  const [dirResults, setDirResults] = useState<Record<string, SshDirectoryState>>({});

  const loadHosts = useCallback(async () => {
    setLoading(true);
    try {
      const data = await requestJson<SshHostItem[]>('/api/ssh/hosts');
      setHosts(Array.isArray(data) ? data : []);
    } catch (error) {
      setBanner({ kind: 'error', text: `读取 SSH 主机列表失败：${errorMessage(error, '网络错误')}` });
    } finally {
      setLoading(false);
    }
  }, []);

  useEffect(() => {
    if (autoLoad) void loadHosts();
  }, [autoLoad, loadHosts]);

  function updateDraftField(key: keyof SshHostDraft, value: string) {
    setDraft(cur => (cur ? { ...cur, [key]: value } : cur));
  }

  async function runBusyAction(action: () => Promise<void>, failPrefix: string) {
    setBusy(true);
    setBanner(null);
    try {
      await action();
    } catch (error) {
      setBanner({ kind: 'error', text: `${failPrefix}：${errorMessage(error, '未知错误')}` });
    } finally {
      setBusy(false);
    }
  }

  async function handleSave(event: FormEvent) {
    event.preventDefault();
    if (!draft || busy) return;
    const problem = validateSshHostDraft(draft);
    if (problem) { setBanner({ kind: 'error', text: problem }); return; }
    await runBusyAction(async () => {
      const saved = await requestJson<SshHostItem>('/api/ssh/hosts', {
        method: 'POST',
        body: JSON.stringify({
          id: draft.id || null, name: draft.name.trim(), host: draft.host.trim(),
          port: Number(draft.port.trim() || '22'), username: draft.username.trim(),
          identityFile: draft.identityFile.trim(), remoteWorkspace: draft.remoteWorkspace.trim(),
          strictHostKeyChecking: draft.strictHostKeyChecking,
          connectTimeoutSec: Number(draft.connectTimeoutSec.trim() || '10'), notes: draft.notes.trim()
        })
      });
      setHosts(prev => (prev.some(i => i.id === saved.id) ? prev.map(i => (i.id === saved.id ? saved : i)) : [...prev, saved]));
      setDraft(null);
      setBanner({ kind: 'ok', text: `已保存远程主机「${saved.name || formatSshTarget(saved)}」。` });
    }, '保存失败');
  }

  async function handleTest(host: SshHostItem) {
    setTestingId(host.id);
    setBanner(null);
    try {
      const result = await requestJson<SshProbeState>(`/api/ssh/hosts/${encodeURIComponent(host.id)}/test`, { method: 'POST' });
      setProbes(prev => ({ ...prev, [host.id]: result }));
    } catch (error) {
      setProbes(prev => ({
        ...prev,
        [host.id]: {
          hostId: host.id, reachable: false, latencyMs: 0, remoteOs: '', remotePwd: '',
          workspaceStatus: 'UNKNOWN', message: errorMessage(error, '连接探测请求失败'),
          hint: '请检查 Pilot 服务端连接状态与目标主机的 SSH 配置。'
        }
      }));
    } finally {
      setTestingId('');
    }
  }

  async function handleDelete(host: SshHostItem) {
    await runBusyAction(async () => {
      await requestJson<{ id: string; deleted: boolean }>(`/api/ssh/hosts/${encodeURIComponent(host.id)}`, { method: 'DELETE' });
      setHosts(prev => prev.filter(item => item.id !== host.id));
      setConfirmDeleteId('');
      if (runnerHostId === host.id) setRunnerHostId('');
      setBanner({ kind: 'ok', text: `已删除远程主机「${host.name || formatSshTarget(host)}」。` });
    }, '删除失败');
  }

  async function handleExec(host: SshHostItem) {
    const cmd = execCommand.trim();
    if (!cmd || execBusy) return;
    setExecBusy(true);
    setBanner(null);
    try {
      const result = await requestJson<SshExecState>(`/api/ssh/hosts/${encodeURIComponent(host.id)}/exec`, {
        method: 'POST',
        body: JSON.stringify({ command: cmd, workdir: execWorkdir.trim() || null, timeoutSec: 30 })
      });
      setExecResults(prev => ({ ...prev, [host.id]: result }));
    } catch (error) {
      setBanner({ kind: 'error', text: `远程命令执行失败：${errorMessage(error, '未知错误')}` });
    } finally {
      setExecBusy(false);
    }
  }

  async function handleListDir(host: SshHostItem) {
    setExecBusy(true);
    setBanner(null);
    try {
      const query = execWorkdir.trim() ? `?path=${encodeURIComponent(execWorkdir.trim())}` : '';
      const result = await requestJson<SshDirectoryState>(`/api/ssh/hosts/${encodeURIComponent(host.id)}/ls${query}`);
      setDirResults(prev => ({ ...prev, [host.id]: result }));
    } catch (error) {
      setBanner({ kind: 'error', text: `读取远程目录失败：${errorMessage(error, '未知错误')}` });
    } finally {
      setExecBusy(false);
    }
  }

  async function handleOpenTerminal(host: SshHostItem) {
    await runBusyAction(async () => {
      const res = await requestJson<{ started: boolean; terminalId: string; shellCommand: string; message: string }>(
        `/api/ssh/hosts/${encodeURIComponent(host.id)}/terminal`,
        { method: 'POST', body: JSON.stringify({}) }
      );
      const detail = res.started ? `${res.message}（终端 ID：${res.terminalId}）` : `${res.message}：${res.shellCommand}`;
      setBanner({ kind: 'ok', text: detail });
    }, '打开远程终端失败');
  }

  const showLoading = loading && hosts.length === 0;
  const showEmpty = !loading && hosts.length === 0;

  return (
    <section className="ssh-hosts-panel" aria-label="SSH 远程 Linux 开发机管理">
      <PanelHeader
        className="ssh-hosts-panel__header"
        title="SSH 远程 Linux 开发机"
        subtitle="基于标准 OpenSSH（支持 Windows / macOS / Linux）管理远程主机、连通探测与安全命令执行。"
        count={hosts.length}
        actions={
          <div className="ssh-hosts-panel__toolbar">
            <ActionButton size="sm" variant="ghost" disabled={loading || busy} onClick={() => void loadHosts()}>刷新</ActionButton>
            <ActionButton id="ssh-host-add-btn" size="sm" variant="primary" disabled={busy}
              onClick={() => { setDraft(createEmptySshDraft()); setBanner(null); }}>新增主机</ActionButton>
          </div>
        }
      />

      {banner && <div className={bannerClassName(banner.kind)} role={banner.kind === 'error' ? 'alert' : 'status'}>{banner.text}</div>}

      {draft && (
        <form className="ssh-host-form" id="ssh-host-form" onSubmit={event => void handleSave(event)}>
          <h4 className="ssh-host-form__title">{draft.id ? '编辑 SSH 远程主机' : '新增 SSH 远程主机'}</h4>
          <div className="ssh-host-form__grid">
            {DRAFT_FIELDS.map(field => (
              <label key={field.key} className="ssh-field" htmlFor={field.id}>
                <span className="ssh-field__label">{field.label}</span>
                <input id={field.id} type={field.type ?? 'text'} min={field.min} max={field.max}
                  className={`ssh-field__input${field.mono ? ' ssh-field__input--mono' : ''}`}
                  value={draft[field.key]} placeholder={field.placeholder}
                  onChange={e => updateDraftField(field.key, e.target.value)} />
              </label>
            ))}
            <SelectField
              id="ssh-field-strict"
              label="主机密钥策略"
              size="md"
              wrapperClassName="ssh-field"
              value={draft.strictHostKeyChecking}
              onChange={e => updateDraftField('strictHostKeyChecking', e.target.value)}
            >
              <option value="accept-new">accept-new（首次自动信任）</option>
              <option value="yes">yes（严格校验 known_hosts）</option>
              <option value="no">no（仅内网临时调试）</option>
            </SelectField>
          </div>
          <label className="ssh-field" htmlFor="ssh-field-notes">
            <span className="ssh-field__label">备注</span>
            <input id="ssh-field-notes" className="ssh-field__input" value={draft.notes} placeholder="可选：硬件配置或用途说明"
              onChange={e => updateDraftField('notes', e.target.value)} />
          </label>
          <div className="ssh-host-form__actions">
            <ActionButton size="sm" variant="secondary" disabled={busy} onClick={() => setDraft(null)}>取消</ActionButton>
            <ActionButton id="ssh-host-save-btn" type="submit" size="sm" variant="primary" loading={busy} loadingLabel="保存中…">
              保存主机
            </ActionButton>
          </div>
        </form>
      )}

      {showLoading && <div className="ssh-hosts-banner"><SkeletonLines lines={3} compact label="正在加载 SSH 远程主机配置…" /></div>}
      {showEmpty && (
        <EmptyState
          title="尚未配置远程 Linux 开发机"
          description="添加 SSH 主机后可直接测试延迟与系统信息、浏览远程目录、执行快捷命令或一键桥接交互式终端。"
          action={<ActionButton size="sm" variant="primary" onClick={() => setDraft(createEmptySshDraft())}>新增第一台主机</ActionButton>}
        />
      )}

      {hosts.length > 0 && (
        <ul className="ssh-hosts-list">
          {hosts.map(host => {
            const probe = probes[host.id];
            const badge = resolveProbeBadge(probe, testingId === host.id);
            const runnerOpen = runnerHostId === host.id;
            const execState = execResults[host.id];
            const dirState = dirResults[host.id];
            const confirmingDelete = confirmDeleteId === host.id;
            return (
              <li key={host.id} className="ssh-host-card" data-host-id={host.id}>
                <div className="ssh-host-card__head">
                  <div className="ssh-host-card__identity">
                    <div className="ssh-host-card__title-row">
                      <h4 className="ssh-host-card__name">{host.name || formatSshTarget(host)}</h4>
                      <StatusPill tone={badge.tone} dot pulse={badge.pulse} mono>{badge.label}</StatusPill>
                    </div>
                    <span className="ssh-host-card__target">{formatSshTarget(host)}</span>
                    <div className="ssh-host-card__meta">
                      {host.remoteWorkspace && <span>目录：<code>{host.remoteWorkspace}</code></span>}
                      {host.identityFile && <span>密钥：<code>{host.identityFile}</code></span>}
                      <span>策略：<code>{host.strictHostKeyChecking}</code></span>
                      {host.notes && <span>{host.notes}</span>}
                    </div>
                  </div>
                  <div className="ssh-host-card__actions">
                    <ActionButton size="xs" variant="secondary" disabled={testingId === host.id || busy} onClick={() => void handleTest(host)}>测试连接</ActionButton>
                    <ActionButton size="xs" variant="ghost" active={runnerOpen} onClick={() => setRunnerHostId(runnerOpen ? '' : host.id)}>远程命令</ActionButton>
                    <ActionButton size="xs" variant="ghost" disabled={busy} onClick={() => void handleOpenTerminal(host)}>终端</ActionButton>
                    <ActionButton size="xs" variant="ghost" disabled={busy} onClick={() => setDraft(draftFromHost(host))}>编辑</ActionButton>
                    {confirmingDelete ? (
                      <>
                        <ActionButton size="xs" variant="danger" disabled={busy} onClick={() => void handleDelete(host)}>确认删除</ActionButton>
                        <ActionButton size="xs" variant="ghost" disabled={busy} onClick={() => setConfirmDeleteId('')}>取消</ActionButton>
                      </>
                    ) : (
                      <ActionButton size="xs" variant="danger" disabled={busy} onClick={() => setConfirmDeleteId(host.id)}>删除</ActionButton>
                    )}
                  </div>
                </div>

                {probe && (
                  <div className={`ssh-host-probe ${probe.reachable ? 'ssh-host-probe--ok' : 'ssh-host-probe--error'}`}>
                    <div>{probe.message}</div>
                    {probe.remoteOs && <div className="ssh-host-probe__os">{probe.remoteOs}</div>}
                    {probe.remotePwd && <div className="ssh-host-probe__os">登录目录：{probe.remotePwd} · 工作区状态：{probe.workspaceStatus}</div>}
                    {probe.hint && <p className="ssh-host-probe__hint">建议：{probe.hint}</p>}
                  </div>
                )}

                {runnerOpen && (
                  <div className="ssh-host-runner">
                    <div className="ssh-host-runner__controls">
                      <label className="ssh-field" htmlFor={`ssh-cmd-${host.id}`}>
                        <span className="ssh-field__label">快捷远程命令</span>
                        <input id={`ssh-cmd-${host.id}`} className="ssh-field__input ssh-field__input--mono"
                          value={execCommand} onChange={e => setExecCommand(e.target.value)} placeholder="例如 uname -a && ls -la" />
                      </label>
                      <label className="ssh-field" htmlFor={`ssh-wd-${host.id}`}>
                        <span className="ssh-field__label">工作目录（可选）</span>
                        <input id={`ssh-wd-${host.id}`} className="ssh-field__input ssh-field__input--mono"
                          value={execWorkdir} onChange={e => setExecWorkdir(e.target.value)} placeholder={host.remoteWorkspace || '~'} />
                      </label>
                      <div className="ssh-hosts-panel__toolbar">
                        <ActionButton size="sm" variant="primary" disabled={execBusy || !execCommand.trim()} onClick={() => void handleExec(host)}>
                          {execBusy ? '执行中…' : '执行'}
                        </ActionButton>
                        <ActionButton size="sm" variant="secondary" disabled={execBusy} onClick={() => void handleListDir(host)}>列举目录</ActionButton>
                      </div>
                    </div>

                    {execState && (
                      <>
                        <div className="ssh-host-runner__meta">
                          <StatusPill tone={execState.exitCode === 0 && !execState.timedOut ? 'ok' : 'danger'} mono>exit {execState.exitCode}</StatusPill>
                          <span>耗时 {execState.durationMs} ms</span>
                          {execState.truncated && <span>（输出已按 128 KB 截断）</span>}
                          {execState.timedOut && <span>（已超时中止）</span>}
                        </div>
                        {execState.output && <pre className="ssh-host-runner__output">{execState.output}</pre>}
                        {execState.hint && <p className="ssh-host-probe__hint">排查建议：{execState.hint}</p>}
                      </>
                    )}

                    {dirState && (
                      <>
                        <div className="ssh-host-runner__meta"><span>远程目录：{dirState.path}（{dirState.entries.length} 项）</span></div>
                        <ul className="ssh-dir-list">
                          {dirState.entries.map(entry => (
                            <li key={entry.name} className={entry.kind === 'dir' ? 'ssh-dir-list__item--dir' : ''}>
                              {entry.kind === 'dir' ? `${entry.name}/` : entry.name}
                            </li>
                          ))}
                        </ul>
                      </>
                    )}
                  </div>
                )}
              </li>
            );
          })}
        </ul>
      )}
    </section>
  );
}
