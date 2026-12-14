import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { api, apiJson } from '../../api.js';
import { useStore } from '../../store.js';
import { errorInfo } from '../../lib/errors.js';
import { agentStatusLabel, agentTitle, cleanAgentTask, mergeReviewedWorktree, shortAgentId, spanText, splitSubagentResult } from '../../lib/agents.js';
import { toolLabel } from '../../lib/tool-meta.js';
import { formatTime } from '../../thread-utils.js';
import type * as S from '../../types/server.js';
import type { PendingApproval as StorePendingApproval } from '../../types/thread.js';
import { ActionButton } from '../ui/ActionButton.js';
import { EmptyState } from '../ui/EmptyState.js';
import { PanelHeader } from '../ui/PanelHeader.js';
import { StatusPill, type StatusPillTone } from '../ui/StatusPill.js';
import './SubagentConsolePanel.css';

type SubagentFilterTab = 'all' | 'running' | 'approval' | 'done';
interface PendingApprovalItem {
  callId: string; toolName: string; argsSummary: string;
  safetyTier?: string | null; reversibilityNote?: string | null; requestedAt?: string | null;
}
interface ConsoleSummary extends Omit<S.SubagentServiceSummary, 'pendingApprovals' | 'pendingApprovalCount' | 'currentStep'> {
  pendingApprovals?: PendingApprovalItem[]; pendingApprovalCount?: number; currentStep?: string | null;
}
interface ConsoleMessage extends S.SubagentServiceMessage {
  toolCalls?: Array<{ callId?: string; name: string; args?: Record<string, unknown> }>;
  reasoningContent?: string;
}
interface ConsoleDetail {
  agent: ConsoleSummary; messages: ConsoleMessage[];
  worktreePreview?: S.SubagentServiceDetail['worktreePreview'];
  pendingApprovals?: PendingApprovalItem[]; pendingApprovalCount?: number; currentStep?: string;
}
interface ApprovalResult {
  agentId: string; callId: string; approved: boolean; resolved: boolean; agent?: ConsoleSummary | null;
}

const FILTER_TABS: ReadonlyArray<{ id: SubagentFilterTab; label: string }> = [
  { id: 'all', label: '全部' }, { id: 'running', label: '运行中' },
  { id: 'approval', label: '待审批' }, { id: 'done', label: '已完成' }
];
const ROLE_LABELS: Record<string, string> = { user: '指令', assistant: '子代理', tool: '工具结果' };
const SAFETY_TIERS: Record<string, { label: string; tone: StatusPillTone; irreversible: boolean }> = {
  IN_SANDBOX: { label: '沙箱内 · 可回滚', tone: 'ok', irreversible: false },
  OUT_OF_SANDBOX_REVERSIBLE: { label: '沙箱外 · 可逆', tone: 'warn', irreversible: false },
  OUT_OF_SANDBOX_IRREVERSIBLE: { label: '沙箱外 · 不可逆', tone: 'danger', irreversible: true }
};
const LONG_CHARS = 600;
const LONG_LINES = 14;
const PREVIEW_CHARS = 420;
const PREVIEW_LINES = 12;
const POLL_MS = 2500;

const isRunning = (agent: ConsoleSummary) => Boolean(agent.live) || agent.status === 'running';
const pendingCount = (agent: ConsoleSummary) =>
  typeof agent.pendingApprovalCount === 'number' ? agent.pendingApprovalCount : (agent.pendingApprovals?.length ?? 0);

function statusMeta(agent: ConsoleSummary): { text: string; tone: StatusPillTone } {
  if (pendingCount(agent) > 0) return { text: '待审批', tone: 'warn' };
  if (isRunning(agent)) return { text: agentStatusLabel('running'), tone: 'info' };
  if (agent.status === 'done') return { text: agentStatusLabel('done'), tone: 'ok' };
  if (agent.status === 'partial') return { text: agentStatusLabel('partial'), tone: 'warn' };
  if (agent.status === 'failed') return { text: agentStatusLabel('failed'), tone: 'danger' };
  return { text: agentStatusLabel(agent.status), tone: 'neutral' };
}

function tierMeta(tier?: string) {
  const key = String(tier || '').trim().toUpperCase();
  return SAFETY_TIERS[key] ?? { label: key || '待确认操作', tone: 'neutral' as StatusPillTone, irreversible: false };
}

function elapsedMs(agent: ConsoleSummary, nowMs: number): number | null {
  const start = agent.createdAt ? Date.parse(agent.createdAt) : Number.NaN;
  if (!Number.isFinite(start)) return null;
  const end = agent.finishedAt ? Date.parse(agent.finishedAt) : Number.NaN;
  if (Number.isFinite(end) && end >= start) return end - start;
  if (isRunning(agent)) return Math.max(0, nowMs - start);
  const updated = agent.updatedAt ? Date.parse(agent.updatedAt) : Number.NaN;
  return Number.isFinite(updated) && updated >= start ? updated - start : null;
}

function stepSummary(agent: ConsoleSummary): string {
  const step = String(agent.currentStep || '').trim();
  if (step) return step;
  if (isRunning(agent)) return '正在执行任务…';
  const line = splitSubagentResult(agent.summary).text.split('\n').map((row) => row.trim()).find(Boolean);
  return line || cleanAgentTask(agent.task) || '暂无步骤摘要';
}

function formatArgs(args?: Record<string, unknown>): string {
  if (!args || Object.keys(args).length === 0) return '{}';
  try { return JSON.stringify(args, null, 2); } catch (err) { return String(err); }
}

const isLongBlock = (text: string) => text.length > LONG_CHARS || text.split('\n').length > LONG_LINES;

function previewBlock(text: string): string {
  const lines = text.split('\n');
  const sliced = lines.length > PREVIEW_LINES ? lines.slice(0, PREVIEW_LINES).join('\n') : text;
  if (sliced.length > PREVIEW_CHARS) return `${sliced.slice(0, PREVIEW_CHARS)}…`;
  return lines.length > PREVIEW_LINES ? `${sliced}\n…` : sliced;
}

function mergePending(agent: ConsoleSummary, storePending: Record<string, StorePendingApproval>): ConsoleSummary {
  const merged = new Map<string, PendingApprovalItem>();
  for (const item of agent.pendingApprovals || []) merged.set(item.callId, item);
  for (const entry of Object.values(storePending || {})) {
    const ext = entry as StorePendingApproval & { agentId?: string; safetyTier?: string; reversibilityNote?: string };
    const owner = ext.agentId || ext.agent || '';
    if ((owner !== agent.agentId && !entry.callId.startsWith(`${agent.agentId}:`)) || merged.has(entry.callId)) continue;
    merged.set(entry.callId, {
      callId: entry.callId, toolName: entry.name, argsSummary: entry.args,
      safetyTier: ext.safetyTier, reversibilityNote: ext.reversibilityNote,
      requestedAt: entry.requestedAt == null ? '' : String(entry.requestedAt)
    });
  }
  const list = [...merged.values()];
  return { ...agent, pendingApprovals: list, pendingApprovalCount: list.length };
}

/** 统一子代理操控台：子代理维度列表筛选、就地审批卡片、完整无截断对话流与实时操控。 */
export function SubagentConsolePanel({
  sessionId: sessionIdProp, initialAgentId, initialFilter = 'all', onSelectAgent, onApprovalResolved
}: {
  sessionId?: string | null;
  initialAgentId?: string | null;
  initialFilter?: SubagentFilterTab;
  onSelectAgent?: (agentId: string | null) => void;
  onApprovalResolved?: (agentId: string, callId: string, approved: boolean) => void;
} = {}) {
  const storeSessionId = useStore((state) => state.sessionId);
  const storePending = useStore((state) => state.pendingApprovals);
  const storeSignal = useStore((state) =>
    `${Object.keys(state.agents || {}).length}:${Object.keys(state.pendingApprovals || {}).length}:${state.running ? 1 : 0}`
  );
  const sessionId = sessionIdProp ?? storeSessionId;

  const [filter, setFilter] = useState<SubagentFilterTab>(initialFilter);
  const [agents, setAgents] = useState<ConsoleSummary[]>([]);
  const [selectedId, setSelectedId] = useState<string | null>(initialAgentId ?? null);
  const [detail, setDetail] = useState<ConsoleDetail | null>(null);
  const [loadingList, setLoadingList] = useState(false);
  const [loadingDetail, setLoadingDetail] = useState(false);
  const [error, setError] = useState('');
  const [notice, setNotice] = useState('');
  const [busyAction, setBusyAction] = useState('');
  const [resolving, setResolving] = useState<Record<string, boolean>>({});
  const [steerText, setSteerText] = useState('');
  const [expandAllLong, setExpandAllLong] = useState(false);
  const [nowMs, setNowMs] = useState(() => Date.now());
  const composingRef = useRef(false);
  // 异步列表/详情请求的代次：切会话或换选中项后，旧请求晚返回不能覆盖新内容。
  const listSeqRef = useRef(0);
  const detailSeqRef = useRef(0);

  const selectAgent = useCallback((agentId: string | null) => {
    setSelectedId(agentId);
    onSelectAgent?.(agentId);
  }, [onSelectAgent]);

  const loadList = useCallback(async (silent = false) => {
    if (!sessionId) { setAgents([]); setDetail(null); return; }
    const seq = ++listSeqRef.current;
    if (!silent) setLoadingList(true);
    try {
      const loaded = await apiJson<ConsoleSummary[]>(`/api/sessions/${encodeURIComponent(sessionId)}/subagents`);
      if (seq !== listSeqRef.current) return;
      setAgents(Array.isArray(loaded) ? loaded : []); setError('');
    } catch (loadError) {
      if (seq !== listSeqRef.current) return;
      setError(errorInfo(loadError).message || '读取子代理列表失败');
    } finally { if (!silent && seq === listSeqRef.current) setLoadingList(false); }
  }, [sessionId]);

  const loadDetail = useCallback(async (agentId: string, silent = false) => {
    if (!sessionId || !agentId) return;
    const seq = ++detailSeqRef.current;
    if (!silent) setLoadingDetail(true);
    try {
      const url = `/api/sessions/${encodeURIComponent(sessionId)}/subagents/${encodeURIComponent(agentId)}?full=true`;
      const loaded = await apiJson<ConsoleDetail>(url);
      // 轮询与切选中项可能交错：只接受当前选中子代理的最新响应。
      if (seq !== detailSeqRef.current || loaded?.agent?.agentId !== agentId) return;
      if (loaded) setDetail(loaded);
    } catch (loadError) {
      if (seq !== detailSeqRef.current) return;
      setError(errorInfo(loadError).message || '读取子代理详情失败');
    } finally { if (!silent && seq === detailSeqRef.current) setLoadingDetail(false); }
  }, [sessionId]);

  const initialAgentRef = useRef(initialAgentId);
  initialAgentRef.current = initialAgentId;

  useEffect(() => {
    // 会话变了：旧会话的列表/详情响应已作废。
    listSeqRef.current += 1;
    detailSeqRef.current += 1;
    setSelectedId(initialAgentRef.current ?? null);
    setDetail(null);
    setNotice('');
    setError('');
    void loadList(false);
  }, [sessionId, loadList]);

  useEffect(() => {
    if (!initialAgentId) return;
    setSelectedId(initialAgentId);
    setFilter((current) => (current === 'all' ? current : 'all'));
  }, [initialAgentId]);

  useEffect(() => {
    if (!sessionId) return;
    const timer = setTimeout(() => { void loadList(true); if (selectedId) void loadDetail(selectedId, true); }, 180);
    return () => clearTimeout(timer);
  }, [sessionId, storeSignal, selectedId, loadList, loadDetail]);

  const derived = useMemo(() => {
    const enriched = agents.map((agent) => mergePending(agent, storePending));
    let running = 0; let approval = 0; let done = 0; let totalPending = 0;
    for (const agent of enriched) {
      const count = pendingCount(agent);
      totalPending += count;
      if (count > 0) approval += 1;
      if (isRunning(agent)) running += 1;
      else done += 1;
    }
    const visible = enriched.filter((agent) => {
      if (filter === 'running') return isRunning(agent);
      if (filter === 'approval') return pendingCount(agent) > 0;
      if (filter === 'done') return !isRunning(agent);
      return true;
    });
    return { enriched, visible, counts: { all: enriched.length, running, approval, done }, totalPending, hasActive: running > 0 || totalPending > 0 };
  }, [agents, storePending, filter]);

  useEffect(() => {
    if (!sessionId || !derived.hasActive) return;
    const poll = setInterval(() => { void loadList(true); if (selectedId) void loadDetail(selectedId, true); }, POLL_MS);
    const tick = setInterval(() => setNowMs(Date.now()), 1000);
    return () => { clearInterval(poll); clearInterval(tick); };
  }, [sessionId, derived.hasActive, selectedId, loadList, loadDetail]);

  useEffect(() => {
    if (!derived.visible.length) return;
    if (selectedId && derived.visible.some((agent) => agent.agentId === selectedId)) return;
    const preferred = derived.visible.find((agent) => pendingCount(agent) > 0) || derived.visible[0];
    selectAgent(preferred.agentId);
  }, [derived.visible, selectedId, selectAgent]);

  useEffect(() => { if (selectedId) void loadDetail(selectedId, false); }, [selectedId, loadDetail]);

  const detailMatches = detail && detail.agent?.agentId === selectedId ? detail : null;
  const selectedSummary = derived.enriched.find((agent) => agent.agentId === selectedId) ?? null;
  const activeAgent = detailMatches ? mergePending(detailMatches.agent, storePending) : selectedSummary;

  const pendingList = useMemo(() => {
    const map = new Map<string, PendingApprovalItem>();
    for (const item of detailMatches?.pendingApprovals || []) map.set(item.callId, item);
    for (const item of activeAgent?.pendingApprovals || []) if (!map.has(item.callId)) map.set(item.callId, item);
    return [...map.values()];
  }, [detailMatches, activeAgent]);

  const runAction = async (kind: string, label: string, work: () => Promise<string | null>) => {
    if (!sessionId || !activeAgent || busyAction) return;
    setBusyAction(kind); setError('');
    try {
      const feedback = await work();
      if (feedback) { setNotice(feedback); useStore.getState().showNotice(feedback); }
      await Promise.all([loadList(true), loadDetail(activeAgent.agentId, true)]);
    } catch (actionError) {
      const msg = errorInfo(actionError).message || `${label}失败`;
      setError(msg); useStore.getState().showNotice(`${label}失败：${msg}`);
    } finally { setBusyAction(''); }
  };

  const handleResolveApproval = async (agentId: string, callId: string, approved: boolean, reason?: string) => {
    if (!sessionId || resolving[callId]) return;
    setResolving((prev) => ({ ...prev, [callId]: true })); setError('');
    try {
      const payload: { approved: boolean; reason?: string } = { approved };
      if (!approved && reason?.trim()) payload.reason = reason.trim();
      const url = `/api/sessions/${encodeURIComponent(sessionId)}/subagents/${encodeURIComponent(agentId)}/approvals/${encodeURIComponent(callId)}`;
      const res = await apiJson<ApprovalResult>(url, {
        method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(payload)
      });
      if (res?.agent) setAgents((prev) => prev.map((item) => (item.agentId === agentId ? res.agent! : item)));
      const msg = approved ? '已就地批准该子代理操作' : '已拒绝该子代理操作';
      setNotice(msg); useStore.getState().showNotice(msg);
      onApprovalResolved?.(agentId, callId, approved);
      await Promise.all([loadList(true), loadDetail(agentId, true)]);
    } catch (resolveError) {
      const msg = errorInfo(resolveError).message || '审批提交失败';
      setError(msg); useStore.getState().showNotice(`审批失败：${msg}`);
    } finally { setResolving((prev) => { const next = { ...prev }; delete next[callId]; return next; }); }
  };

  const handleSteer = () => {
    const trimmed = steerText.trim();
    if (!trimmed || !sessionId || !activeAgent) return;
    void runAction('steer', '纠偏', async () => {
      const res = await api.subagentSteer(sessionId, activeAgent.agentId, trimmed);
      setSteerText(''); return res?.message || '已发送实时纠偏消息';
    });
  };

  const handleCancel = () => {
    if (!sessionId || !activeAgent) return;
    void runAction('cancel', '中止', async () => (await api.subagentCancel(sessionId, activeAgent.agentId, false))?.message || '已中止子代理');
  };

  const handleMerge = () => {
    if (!sessionId || !activeAgent) return;
    void runAction('merge', '合入', async () => {
      try {
        const merged = await mergeReviewedWorktree(
          detailMatches?.worktreePreview?.revision,
          options => api.subagentMerge(sessionId, activeAgent.agentId, options),
          useStore.getState().askConfirm
        );
        if (!merged) return null;
        void useStore.getState().loadChanges();
        return merged.note || '已合入主工作区，请重新验证';
      } catch (mergeError) {
        if (errorInfo(mergeError).status === 409) await loadDetail(activeAgent.agentId, true);
        throw mergeError;
      }
    });
  };

  const handleDiscard = async () => {
    if (!sessionId || !activeAgent || busyAction) return;
    const ok = await useStore.getState().askConfirm({
      title: '丢弃子代理 Worktree',
      message: `将删除分支 ${activeAgent.worktreeBranch || activeAgent.agentId} 及其未合入改动，不会影响主工作区。确认丢弃吗？`,
      confirmText: '确认丢弃', danger: true
    });
    if (!ok) return;
    void runAction('discard', '丢弃', async () => { await api.subagentDiscard(sessionId, activeAgent.agentId); return '已丢弃子代理 Worktree 分支'; });
  };

  if (!sessionId) {
    return (
      <div className="subagent-console" data-testid="subagent-console">
        <EmptyState borderless title="尚未进入会话" description="选择或新建一个会话后，可在此查看并操控全部子代理与待审批项。" />
      </div>
    );
  }

  const transcriptMessages = (detailMatches?.messages || []).filter((msg) => msg.role !== 'system');
  const activeMeta = activeAgent ? statusMeta(activeAgent) : null;

  return (
    <div className="subagent-console" data-testid="subagent-console">
      <PanelHeader compact headingAs="div" title="子代理" count={derived.enriched.length}
        meta={derived.totalPending > 0 ? (
          <StatusPill size="sm" tone="warn" dot pulse data-testid="subagent-console-total-pending">待审批 {derived.totalPending} 项</StatusPill>
        ) : undefined}
        actions={(
          <ActionButton size="xs" variant="ghost" label={loadingList ? '刷新中…' : '刷新'} disabled={loadingList}
            onClick={() => { void loadList(false); if (selectedId) void loadDetail(selectedId, false); }} />
        )}
      />

      <div className="subagent-console-filters" role="tablist" aria-label="子代理状态过滤">
        {FILTER_TABS.map((tab) => {
          const selected = filter === tab.id;
          const count = derived.counts[tab.id];
          return (
            <ActionButton key={tab.id} size="xs" variant="ghost" role="tab" aria-selected={selected}
              className={`subagent-console-filter${selected ? ' is-selected' : ''}`} label={`${tab.label} ${count}`}
              onClick={() => setFilter(tab.id)}>
              <span>{tab.label}</span>
              <span className={`subagent-console-filter-count${tab.id === 'approval' && count > 0 ? ' is-warn' : ''}`}>{count}</span>
            </ActionButton>
          );
        })}
      </div>

      {error && <p className="subagent-console-banner is-error" role="alert">{error}</p>}
      {!error && notice && <p className="subagent-console-banner" role="status">{notice}</p>}

      {derived.enriched.length === 0 ? (
        <EmptyState borderless title={loadingList ? '正在加载子代理…' : '当前会话暂无子代理'}
          description="当主代理派生调研、验证或并行编码子代理时，运行态势与待审批项会汇总在这里。" />
      ) : (
        <div className="subagent-console-split">
          <div className="subagent-console-list" role="listbox" aria-label="子代理列表">
            {derived.visible.length === 0 ? (
              <EmptyState borderless title="该分组下暂无子代理" description="切换上方过滤条件查看其他状态的子代理。" />
            ) : derived.visible.map((agent) => {
              const selected = agent.agentId === selectedId;
              const pending = pendingCount(agent);
              const meta = statusMeta(agent);
              const displayName = agent.name || agentTitle(agent.task) || shortAgentId(agent.agentId);
              const stepText = stepSummary(agent);
              return (
                <div key={agent.agentId} role="option" tabIndex={0} aria-selected={selected} data-agent-id={agent.agentId}
                  className={`subagent-console-item${selected ? ' is-selected' : ''}${pending > 0 ? ' has-approval' : ''}`}
                  onClick={() => selectAgent(agent.agentId)}
                  onKeyDown={(event) => { if (event.key === 'Enter' || event.key === ' ') { event.preventDefault(); selectAgent(agent.agentId); } }}>
                  <div className="subagent-console-item-top">
                    <span className="subagent-console-item-title">
                      <span className="subagent-console-item-name" title={displayName}>{displayName}</span>
                      {agent.role && <span className="subagent-console-role">{agent.role}</span>}
                    </span>
                    <StatusPill size="sm" dot pulse={isRunning(agent) || pending > 0} tone={meta.tone}>{meta.text}</StatusPill>
                  </div>
                  <p className="subagent-console-step" title={stepText}>{stepText}</p>
                  <div className="subagent-console-item-meta">
                    <span className="subagent-console-meta-group">
                      <span>{spanText(elapsedMs(agent, nowMs)) || '刚启动'}</span>
                      <span>改动 {agent.changedFiles?.length ?? 0} 文件</span>
                      {agent.background && <span>后台</span>}
                    </span>
                    {pending > 0 && (
                      <StatusPill size="sm" tone="warn" dot pulse data-testid={`agent-pending-${agent.agentId}`}>待审批 {pending} 项</StatusPill>
                    )}
                  </div>
                </div>
              );
            })}
          </div>

          <section className="subagent-console-detail" aria-label="子代理详情">
            {!activeAgent || !activeMeta ? (
              <EmptyState borderless title="请选择一个子代理" description="点击列表中的任意子代理查看待审批项与完整对话流。" />
            ) : (
              <>
                <header className="subagent-console-detail-head">
                  <div className="subagent-console-detail-row">
                    <div className="subagent-console-btn-row">
                      <h4 className="subagent-console-detail-title">{activeAgent.name || agentTitle(activeAgent.task) || activeAgent.agentId}</h4>
                      <span className="subagent-console-detail-id">{shortAgentId(activeAgent.agentId)}</span>
                      {activeAgent.role && <span className="subagent-console-role">{activeAgent.role}</span>}
                      {activeAgent.background && <StatusPill size="sm" tone="neutral">后台</StatusPill>}
                    </div>
                    <StatusPill size="sm" dot pulse={isRunning(activeAgent) || pendingList.length > 0} tone={activeMeta.tone}>{activeMeta.text}</StatusPill>
                  </div>
                  <p className="subagent-console-detail-task">{cleanAgentTask(activeAgent.task)}</p>
                  <div className="subagent-console-item-meta">
                    <span className="subagent-console-meta-group">
                      <span>耗时：{spanText(elapsedMs(activeAgent, nowMs)) || '—'}</span>
                      <span>改动文件：{activeAgent.changedFiles?.length ?? 0}</span>
                      {activeAgent.currentStep && <span>当前：{activeAgent.currentStep}</span>}
                    </span>
                    {Boolean(activeAgent.ownedPaths?.length) && <span className="subagent-console-mono">范围：{activeAgent.ownedPaths?.join('、')}</span>}
                  </div>
                </header>

                {pendingList.length > 0 && (
                  <div className="subagent-console-section" data-testid="subagent-pending-approvals">
                    <div className="subagent-console-section-head">
                      <h5 className="subagent-console-section-title">待审批操作（{pendingList.length}）</h5>
                    </div>
                    {pendingList.map((item) => (
                      <PendingApprovalCard key={item.callId} item={item} busy={Boolean(resolving[item.callId])}
                        onApprove={() => void handleResolveApproval(activeAgent.agentId, item.callId, true)}
                        onReject={(reason) => void handleResolveApproval(activeAgent.agentId, item.callId, false, reason)} />
                    ))}
                  </div>
                )}

                <div className="subagent-console-control-bar" data-testid="subagent-control-bar">
                  {isRunning(activeAgent) && (
                    <form className="subagent-console-form" onSubmit={(event) => { event.preventDefault(); if (!composingRef.current) handleSteer(); }}>
                      <input type="text" className="subagent-console-input" placeholder="发送实时纠偏指令（将在子代理下一步生效）…"
                        aria-label="实时纠偏指令" value={steerText} disabled={busyAction === 'steer'}
                        onCompositionStart={() => { composingRef.current = true; }} onCompositionEnd={() => { composingRef.current = false; }}
                        onChange={(event) => setSteerText(event.target.value)} />
                      <ActionButton type="submit" size="sm" variant="secondary" label={busyAction === 'steer' ? '发送中…' : '发送纠偏'} disabled={Boolean(busyAction) || !steerText.trim()} />
                      <ActionButton size="sm" variant="danger" label={busyAction === 'cancel' ? '中止中…' : '中止运行'} disabled={Boolean(busyAction)} onClick={handleCancel} />
                    </form>
                  )}

                  {activeAgent.hasUnmergedWorktree && (
                    <>
                      <div className="subagent-console-worktree-row">
                        <span>
                          独立分支 <code className="subagent-console-mono">{activeAgent.worktreeBranch || 'worktree'}</code>
                          {' · '}{detailMatches?.worktreePreview?.files?.length ?? activeAgent.changedFiles?.length ?? 0} 个文件待审阅
                        </span>
                        <div className="subagent-console-btn-row">
                          <ActionButton size="sm" variant="primary" label={busyAction === 'merge' ? '合入中…' : '合入 Worktree'} disabled={Boolean(busyAction) || isRunning(activeAgent) || !detailMatches?.worktreePreview?.revision} onClick={handleMerge} />
                          <ActionButton size="sm" variant="ghost" label={busyAction === 'discard' ? '丢弃中…' : '丢弃 Worktree'} disabled={Boolean(busyAction) || isRunning(activeAgent)} onClick={() => void handleDiscard()} />
                        </div>
                      </div>
                      {detailMatches && !detailMatches.worktreePreview?.revision && !loadingDetail && (
                        <p role="status">无法读取合入预览，请检查独立工作区并刷新详情。</p>
                      )}
                      {detailMatches?.worktreePreview?.diff && (
                        <details className="subagent-console-diff-details">
                          <summary>查看 Worktree Diff（{detailMatches.worktreePreview.files.join('、')}）</summary>
                          <pre className="subagent-console-pre">{detailMatches.worktreePreview.diff}</pre>
                        </details>
                      )}
                    </>
                  )}

                  {!isRunning(activeAgent) && !activeAgent.hasUnmergedWorktree && (
                    <div className="subagent-console-worktree-row">
                      <span>子代理已结束（{activeAgent.stopReason || activeAgent.status}）</span>
                      <ActionButton size="xs" variant="ghost" label={loadingDetail ? '加载中…' : '刷新对话'} disabled={loadingDetail}
                        onClick={() => void loadDetail(activeAgent.agentId, false)} />
                    </div>
                  )}
                </div>

                <TranscriptSection messages={transcriptMessages} loading={loadingDetail} expandAll={expandAllLong}
                  onToggleExpandAll={() => setExpandAllLong((current) => !current)} />
              </>
            )}
          </section>
        </div>
      )}
    </div>
  );
}

function TranscriptSection({ messages, loading, expandAll, onToggleExpandAll }: {
  messages: ConsoleMessage[]; loading: boolean; expandAll: boolean; onToggleExpandAll: () => void;
}) {
  const hasLong = messages.some((msg) => isLongBlock(msg.content || ''));
  let body = null;
  if (loading && messages.length === 0) body = <EmptyState borderless title="正在加载完整对话记录…" />;
  else if (messages.length === 0) body = <EmptyState borderless title="暂无对话记录" description="子代理完成首步推理或工具调用后，完整消息将实时展示于此。" />;
  else {
    body = (
      <div className="subagent-console-transcript">
        {messages.map((msg, index) => (
          <article key={`${msg.role}-${msg.toolCallId || index}`} className={`subagent-console-msg is-${msg.role}`}>
            <header className="subagent-console-msg-head">
              <StatusPill size="sm" tone={msg.role === 'user' ? 'info' : 'neutral'}>{ROLE_LABELS[msg.role] || msg.role}</StatusPill>
              {msg.toolCallId && <span className="subagent-console-mono">call: {msg.toolCallId}</span>}
            </header>
            {msg.reasoningContent && (
              <details className="subagent-console-diff-details">
                <summary>思考过程（{msg.reasoningContent.length} 字）</summary>
                <pre className="subagent-console-pre">{msg.reasoningContent}</pre>
              </details>
            )}
            {msg.content && <ExpandableTextBlock text={msg.content} forceExpanded={expandAll} />}
            {Boolean(msg.toolCalls?.length) && (
              <div className="subagent-console-tool-calls">
                {(msg.toolCalls || []).map((call, callIndex) => (
                  <div key={call.callId || `${call.name}-${callIndex}`} className="subagent-console-tool-call">
                    <div className="subagent-console-tool-call-head">
                      <span>调用工具：{toolLabel(call.name)}</span>
                      <span className="subagent-console-mono">{call.name}{call.callId ? ` · ${call.callId}` : ''}</span>
                    </div>
                    <ExpandableTextBlock text={formatArgs(call.args)} forceExpanded={expandAll} mono />
                  </div>
                ))}
              </div>
            )}
          </article>
        ))}
      </div>
    );
  }
  return (
    <div className="subagent-console-section" data-testid="subagent-transcript">
      <div className="subagent-console-section-head">
        <h5 className="subagent-console-section-title">完整对话流（{messages.length} 条）</h5>
        {hasLong && <ActionButton size="xs" variant="ghost" label={expandAll ? '折叠长块' : '全部展开'} onClick={onToggleExpandAll} />}
      </div>
      {body}
    </div>
  );
}

function PendingApprovalCard({ item, busy, onApprove, onReject }: {
  item: PendingApprovalItem; busy: boolean; onApprove: () => void; onReject: (reason?: string) => void;
}) {
  const [rejectOpen, setRejectOpen] = useState(false);
  const [reason, setReason] = useState('');
  const tier = tierMeta(item.safetyTier ?? undefined);
  return (
    <article className={`subagent-console-approval-card${tier.irreversible ? ' is-irreversible' : ''}`} data-call-id={item.callId}>
      <header className="subagent-console-approval-head">
        <span className="subagent-console-approval-tool">
          <span>{toolLabel(item.toolName)}</span>
          <span className="subagent-console-mono">{item.toolName}</span>
        </span>
        <div className="subagent-console-btn-row">
          <StatusPill size="sm" tone={tier.tone}>{tier.label}</StatusPill>
          {item.requestedAt && <span className="subagent-console-mono">{formatTime(item.requestedAt)}</span>}
        </div>
      </header>
      {item.reversibilityNote && <p className="subagent-console-note">{item.reversibilityNote}</p>}
      {item.argsSummary && <pre className="subagent-console-pre">{item.argsSummary}</pre>}
      {rejectOpen && (
        <form className="subagent-console-form" onSubmit={(event) => { event.preventDefault(); onReject(reason); }}>
          <input type="text" className="subagent-console-input" placeholder="可选：说明拒绝理由或替代方案…"
            aria-label="拒绝理由" value={reason} disabled={busy} onChange={(event) => setReason(event.target.value)} />
          <ActionButton type="submit" size="xs" variant="danger" label="确认拒绝" disabled={busy} />
        </form>
      )}
      <div className="subagent-console-approval-actions">
        <ActionButton size="xs" variant="ghost" label={rejectOpen ? '收起理由' : '拒绝并说明'} disabled={busy} onClick={() => setRejectOpen((open) => !open)} />
        <div className="subagent-console-btn-row">
          <ActionButton size="sm" variant="danger" label="拒绝" disabled={busy} onClick={() => onReject(reason)} />
          <ActionButton size="sm" variant="primary" label={busy ? '处理中…' : '批准'} disabled={busy} onClick={onApprove} />
        </div>
      </div>
    </article>
  );
}

function ExpandableTextBlock({ text, forceExpanded, mono = false }: { text: string; forceExpanded: boolean; mono?: boolean }) {
  const [expanded, setExpanded] = useState(false);
  const longBlock = isLongBlock(text);
  const displayed = (!longBlock || forceExpanded || expanded) ? text : previewBlock(text);
  return (
    <>
      {mono ? <pre className="subagent-console-pre">{displayed}</pre> : <p className="subagent-console-msg-body">{displayed}</p>}
      {longBlock && !forceExpanded && (
        <div className="subagent-console-expand-row">
          <ActionButton size="xs" variant="ghost" label={expanded ? '收起内容' : `展开完整内容（${text.length} 字）`} onClick={() => setExpanded((current) => !current)} />
        </div>
      )}
    </>
  );
}
