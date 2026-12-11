import { useCallback, useEffect, useMemo, useRef, useState, type ReactNode } from 'react';
import { apiJson } from '../api.js';
import { errorInfo } from '../lib/errors.js';
import { toolLabel } from '../lib/tool-meta.js';
import { formatTime } from '../thread-utils.js';
import { Modal } from './Modal.js';
import { ActionButton } from './ui/ActionButton.js';
import { EmptyState } from './ui/EmptyState.js';
import { StatusPill, type StatusPillTone } from './ui/StatusPill.js';
import './AgentManagerModal.css';

type FilterTab = 'all' | 'running' | 'attention' | 'artifacts';
type StreamState = 'connecting' | 'live' | 'reconnecting';

interface OverviewSummary {
  totalWorkspaces: number; activeRuns: number; activeSubagents: number;
  pendingApprovals: number; pendingQuestions: number; recentArtifacts: number;
}
interface PendingApprovalItem {
  callId: string; sessionId: string; sessionTitle: string; agentId: string;
  toolName: string; argsSummary: string; safetyTier: string; reversibilityNote: string; requestedAt: string;
}
interface PendingQuestionItem {
  callId: string; sessionId: string; sessionTitle: string; question: string;
  options: string[]; recommendedIndex: number | null; stepHint: string; requestedAt: string;
}
interface ArtifactPreview {
  id: string; title: string; kind: string; status: string; updatedAt: string;
}
interface ManagedSessionView {
  sessionId: string; title: string; workspace: string; projectId: string; scratch: boolean;
  running: boolean; runId: string; mode: string; activeSubagents: number;
  pendingApprovals: PendingApprovalItem[]; pendingQuestions: PendingQuestionItem[];
  recentArtifacts: ArtifactPreview[]; updatedAt: string;
}
interface WorkspaceGroup {
  projectId: string; projectName: string; workspacePath: string; sessions: ManagedSessionView[];
}
interface AgentManagerOverview {
  summary: OverviewSummary; workspaces: WorkspaceGroup[];
  allPendingApprovals: PendingApprovalItem[]; allPendingQuestions: PendingQuestionItem[]; generatedAt: string;
}

const FILTER_TABS: ReadonlyArray<{ id: FilterTab; label: string }> = [
  { id: 'all', label: '全部' }, { id: 'running', label: '运行中' },
  { id: 'attention', label: '待处理' }, { id: 'artifacts', label: '产物审阅' }
];
const SAFETY_TIERS: Record<string, { label: string; tone: StatusPillTone; irreversible: boolean }> = {
  IN_SANDBOX: { label: '沙箱内', tone: 'ok', irreversible: false },
  OUT_OF_SANDBOX_REVERSIBLE: { label: '沙箱外 · 可逆', tone: 'warn', irreversible: false },
  OUT_OF_SANDBOX_IRREVERSIBLE: { label: '沙箱外 · 不可逆', tone: 'danger', irreversible: true }
};
const ARTIFACT_KIND_LABELS: Record<string, string> = {
  implementation_plan: '实施计划', walkthrough: '走查文档', task_list: '任务清单', general: '产物'
};

function tierMeta(tier?: string) {
  const key = String(tier || '').trim().toUpperCase();
  return SAFETY_TIERS[key] ?? { label: key || '待确认', tone: 'neutral' as StatusPillTone, irreversible: false };
}

function artifactTone(status: string): StatusPillTone {
  if (status === 'verified') return 'ok';
  if (status === 'stale') return 'warn';
  return 'neutral';
}

function artifactKindLabel(kind: string): string {
  return ARTIFACT_KIND_LABELS[kind] ?? '产物';
}

function sessionStatusMeta(session: ManagedSessionView): { label: string; tone: StatusPillTone; pulse: boolean } {
  const pendingCount = session.pendingApprovals.length + session.pendingQuestions.length;
  if (pendingCount > 0) return { label: `待处理 ${pendingCount}`, tone: 'warn', pulse: true };
  if (session.running) return { label: '运行中', tone: 'info', pulse: true };
  if (session.activeSubagents > 0) return { label: '子代理运行', tone: 'info', pulse: true };
  return { label: '空闲', tone: 'neutral', pulse: false };
}

function streamBadgeMeta(state: StreamState): { label: string; tone: StatusPillTone; pulse: boolean } {
  if (state === 'live') return { label: '实时同步', tone: 'ok', pulse: true };
  if (state === 'reconnecting') return { label: '重连中', tone: 'warn', pulse: true };
  return { label: '连接中', tone: 'neutral', pulse: false };
}

function matchesTab(session: ManagedSessionView, tab: FilterTab): boolean {
  if (tab === 'running') return session.running || session.activeSubagents > 0;
  if (tab === 'attention') return session.pendingApprovals.length > 0 || session.pendingQuestions.length > 0;
  if (tab === 'artifacts') return session.recentArtifacts.length > 0;
  return true;
}

function modeBadgeText(mode: string): string {
  if (mode === 'plan') return 'Plan';
  if (mode === 'write') return 'Act';
  return mode;
}

/** 跨工作区 Agent 编排总览弹层：统一聚合运行态、待审批/待回答收件箱与最新交付产物。 */
export function AgentManagerModal({
  onClose,
  onSelectSession
}: {
  onClose: () => void;
  onSelectSession: (sessionId: string) => void;
}) {
  const [overview, setOverview] = useState<AgentManagerOverview | null>(null);
  const [filter, setFilter] = useState<FilterTab>('all');
  const [loading, setLoading] = useState(true);
  const [streamState, setStreamState] = useState<StreamState>('connecting');
  const [error, setError] = useState('');
  const [notice, setNotice] = useState('');
  const [busyMap, setBusyMap] = useState<Record<string, boolean>>({});
  const abortRef = useRef<AbortController | null>(null);

  const fetchOverview = useCallback(async (silent = false) => {
    abortRef.current?.abort();
    const controller = new AbortController();
    abortRef.current = controller;
    if (!silent) setLoading(true);
    try {
      const data = await apiJson<AgentManagerOverview>('/api/agent-manager/overview', { signal: controller.signal });
      if (data && !controller.signal.aborted) {
        setOverview(data);
        setError('');
      }
    } catch (err) {
      if (errorInfo(err).name === 'AbortError') return;
      setError(errorInfo(err).message || '读取跨工作区编排总览失败');
    } finally {
      if (!silent && !controller.signal.aborted) setLoading(false);
    }
  }, []);

  useEffect(() => {
    void fetchOverview(false);
    if (typeof EventSource === 'undefined') {
      setStreamState('reconnecting');
      return () => { abortRef.current?.abort(); };
    }
    const source = new EventSource('/api/agent-manager/events');
    const handleOverview = (event: MessageEvent<string>) => {
      try {
        const parsed = JSON.parse(event.data) as AgentManagerOverview;
        setOverview(parsed);
        setStreamState('live');
        setLoading(false);
        setError('');
      } catch (parseErr) {
        setError(`解析实时快照失败：${errorInfo(parseErr).message}`);
      }
    };
    source.addEventListener('overview', handleOverview);
    source.onopen = () => { setStreamState('live'); };
    source.onerror = () => { setStreamState('reconnecting'); };
    return () => {
      source.removeEventListener('overview', handleOverview);
      source.close();
      abortRef.current?.abort();
    };
  }, [fetchOverview]);

  const setBusy = useCallback((key: string, value: boolean) => {
    setBusyMap((prev) => {
      if (value) return { ...prev, [key]: true };
      const next = { ...prev };
      delete next[key];
      return next;
    });
  }, []);

  const handleResolveApproval = useCallback(async (callId: string, approved: boolean, reason?: string) => {
    const busyKey = `approval:${callId}`;
    setBusy(busyKey, true);
    setError('');
    try {
      const body: { approved: boolean; reason?: string } = { approved };
      if (!approved && reason?.trim()) body.reason = reason.trim();
      await apiJson(`/api/agent-manager/approvals/${encodeURIComponent(callId)}`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(body)
      });
      setNotice(approved ? '已批准该待处理操作' : '已拒绝该待处理操作');
      await fetchOverview(true);
    } catch (err) {
      setError(errorInfo(err).message || '提交审批决策失败');
    } finally {
      setBusy(busyKey, false);
    }
  }, [fetchOverview, setBusy]);

  const handleAnswerQuestion = useCallback(async (callId: string, answer: string) => {
    const trimmed = answer.trim();
    if (!trimmed) return;
    const busyKey = `question:${callId}`;
    setBusy(busyKey, true);
    setError('');
    try {
      await apiJson(`/api/agent-manager/questions/${encodeURIComponent(callId)}`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ answer: trimmed })
      });
      setNotice('已提交回答并唤醒对应会话');
      await fetchOverview(true);
    } catch (err) {
      setError(errorInfo(err).message || '提交问题回答失败');
    } finally {
      setBusy(busyKey, false);
    }
  }, [fetchOverview, setBusy]);

  const handleCancelRun = useCallback(async (sessionId: string) => {
    const busyKey = `cancel:${sessionId}`;
    setBusy(busyKey, true);
    setError('');
    try {
      await apiJson(`/api/agent-manager/sessions/${encodeURIComponent(sessionId)}/cancel`, { method: 'POST' });
      setNotice('已发送中止指令');
      await fetchOverview(true);
    } catch (err) {
      setError(errorInfo(err).message || '中止任务失败');
    } finally {
      setBusy(busyKey, false);
    }
  }, [fetchOverview, setBusy]);

  const derived = useMemo(() => {
    const workspaces = overview?.workspaces ?? [];
    let totalSessions = 0;
    let runningCount = 0;
    let attentionCount = 0;
    let artifactCount = 0;
    for (const ws of workspaces) {
      for (const s of ws.sessions) {
        totalSessions += 1;
        if (matchesTab(s, 'running')) runningCount += 1;
        if (matchesTab(s, 'attention')) attentionCount += 1;
        if (matchesTab(s, 'artifacts')) artifactCount += 1;
      }
    }
    const filteredWorkspaces = workspaces
      .map((ws) => ({ ...ws, sessions: ws.sessions.filter((s) => matchesTab(s, filter)) }))
      .filter((ws) => filter === 'all' || ws.sessions.length > 0);
    return {
      counts: { all: totalSessions, running: runningCount, attention: attentionCount, artifacts: artifactCount },
      filteredWorkspaces
    };
  }, [overview, filter]);

  const summary = overview?.summary ?? {
    totalWorkspaces: 0, activeRuns: 0, activeSubagents: 0,
    pendingApprovals: 0, pendingQuestions: 0, recentArtifacts: 0
  };
  const pendingApprovals = overview?.allPendingApprovals ?? [];
  const pendingQuestions = overview?.allPendingQuestions ?? [];
  const hasAttention = pendingApprovals.length > 0 || pendingQuestions.length > 0;
  const showAttentionInbox = hasAttention && (filter === 'all' || filter === 'attention');
  const streamMeta = streamBadgeMeta(streamState);

  const modalTitle = (
    <span className="agent-manager-title-row">
      <span>Agent 编排总览</span>
      <StatusPill size="sm" dot pulse={streamMeta.pulse} tone={streamMeta.tone}>{streamMeta.label}</StatusPill>
    </span>
  );

  let workspaceSection: ReactNode;
  if (loading && !overview) {
    workspaceSection = (
      <EmptyState borderless title="正在汇聚跨工作区态势…" description="正在读取全部项目、活跃运行与待处理审批。" />
    );
  } else if (derived.filteredWorkspaces.length === 0) {
    const emptyDesc = filter === 'all'
      ? '新建或进入任意项目会话后，运行态与产物将统一汇聚于此。'
      : '切换上方分组标签查看其他工作区会话。';
    workspaceSection = <EmptyState borderless title="当前筛选下暂无会话" description={emptyDesc} />;
  } else {
    workspaceSection = (
      <div className="agent-manager-workspaces" data-testid="agent-manager-workspaces">
        {derived.filteredWorkspaces.map((ws) => (
          <section key={`${ws.projectId || ws.workspacePath || ws.projectName}`} className="agent-manager-ws">
            <header className="agent-manager-ws-head">
              <div className="agent-manager-ws-title-group">
                <h3 className="agent-manager-ws-name">{ws.projectName}</h3>
                {ws.workspacePath && <span className="agent-manager-mono" title={ws.workspacePath}>{ws.workspacePath}</span>}
              </div>
              <StatusPill size="sm" tone="neutral" mono>{ws.sessions.length} 会话</StatusPill>
            </header>
            {ws.sessions.length === 0 ? (
              <p className="agent-manager-ws-empty">该工作区暂无活跃会话</p>
            ) : (
              <div className="agent-manager-session-grid">
                {ws.sessions.map((session) => (
                  <SessionCard key={session.sessionId} session={session}
                    cancelling={Boolean(busyMap[`cancel:${session.sessionId}`])}
                    onOpen={() => onSelectSession(session.sessionId)}
                    onCancel={() => void handleCancelRun(session.sessionId)} />
                ))}
              </div>
            )}
          </section>
        ))}
      </div>
    );
  }

  return (
    <Modal id="agent-manager" title={modalTitle} onClose={onClose} wide width={980}>
      <div className="agent-manager" data-testid="agent-manager-modal">
        <div className="agent-manager-kpi-bar" aria-label="跨工作区运行指标">
          <KpiCard label="运行中任务" value={summary.activeRuns} tone={summary.activeRuns > 0 ? 'info' : 'neutral'} />
          <KpiCard label="活跃子代理" value={summary.activeSubagents} tone={summary.activeSubagents > 0 ? 'info' : 'neutral'} />
          <KpiCard label="待审批" value={summary.pendingApprovals} tone={summary.pendingApprovals > 0 ? 'warn' : 'neutral'} />
          <KpiCard label="待回答" value={summary.pendingQuestions} tone={summary.pendingQuestions > 0 ? 'warn' : 'neutral'} />
          <KpiCard label="最新产物" value={summary.recentArtifacts} tone={summary.recentArtifacts > 0 ? 'ok' : 'neutral'} />
        </div>

        <div className="agent-manager-toolbar">
          <div className="agent-manager-tabs" role="tablist" aria-label="会话筛选">
            {FILTER_TABS.map((tab) => {
              const selected = filter === tab.id;
              const count = derived.counts[tab.id];
              const isWarn = tab.id === 'attention' && (pendingApprovals.length + pendingQuestions.length) > 0;
              return (
                <ActionButton key={tab.id} size="xs" variant="ghost" role="tab" aria-selected={selected}
                  className={`agent-manager-tab${selected ? ' is-selected' : ''}`}
                  label={`${tab.label} ${count}`} onClick={() => setFilter(tab.id)}>
                  <span>{tab.label}</span>
                  <span className={`agent-manager-tab-count${isWarn ? ' is-warn' : ''}`}>{count}</span>
                </ActionButton>
              );
            })}
          </div>
          <div className="agent-manager-toolbar-right">
            <span className="agent-manager-meta-text">共 {summary.totalWorkspaces} 个工作区</span>
            <ActionButton size="xs" variant="ghost" label={loading ? '刷新中…' : '刷新'} disabled={loading}
              onClick={() => void fetchOverview(false)} />
          </div>
        </div>

        {error && <p className="agent-manager-banner is-error" role="alert">{error}</p>}
        {!error && notice && <p className="agent-manager-banner" role="status">{notice}</p>}

        <div className="agent-manager-body">
          {showAttentionInbox && (
            <section className="agent-manager-inbox" aria-label="跨工作区待处理队列" data-testid="agent-manager-inbox">
              <header className="agent-manager-section-head">
                <h2 className="agent-manager-section-title">统一待处理收件箱</h2>
                <StatusPill size="sm" tone="warn" dot pulse>
                  共 {pendingApprovals.length + pendingQuestions.length} 项待确认
                </StatusPill>
              </header>
              <div className="agent-manager-inbox-list">
                {pendingApprovals.map((item) => (
                  <ApprovalInboxCard key={item.callId} item={item} busy={Boolean(busyMap[`approval:${item.callId}`])}
                    onJump={onSelectSession}
                    onApprove={() => void handleResolveApproval(item.callId, true)}
                    onReject={(reason) => void handleResolveApproval(item.callId, false, reason)} />
                ))}
                {pendingQuestions.map((item) => (
                  <QuestionInboxCard key={item.callId} item={item} busy={Boolean(busyMap[`question:${item.callId}`])}
                    onJump={onSelectSession}
                    onAnswer={(ans) => void handleAnswerQuestion(item.callId, ans)} />
                ))}
              </div>
            </section>
          )}

          {workspaceSection}
        </div>
      </div>
    </Modal>
  );
}

function KpiCard({ label, value, tone }: { label: string; value: number; tone: StatusPillTone }) {
  return (
    <div className={`agent-manager-kpi is-${tone}`}>
      <span className="agent-manager-kpi-value">{value}</span>
      <span className="agent-manager-kpi-label">{label}</span>
    </div>
  );
}

function ApprovalInboxCard({ item, busy, onJump, onApprove, onReject }: {
  item: PendingApprovalItem;
  busy: boolean;
  onJump: (sessionId: string) => void;
  onApprove: () => void;
  onReject: (reason?: string) => void;
}) {
  const [rejectOpen, setRejectOpen] = useState(false);
  const [reason, setReason] = useState('');
  const tier = tierMeta(item.safetyTier);
  return (
    <article className={`agent-manager-inbox-card${tier.irreversible ? ' is-irreversible' : ''}`} data-call-id={item.callId}>
      <header className="agent-manager-inbox-head">
        <div className="agent-manager-inline-row">
          <StatusPill size="sm" tone={tier.tone}>{tier.label}</StatusPill>
          <span className="agent-manager-inbox-tool">{toolLabel(item.toolName)}</span>
          <span className="agent-manager-mono">{item.toolName}</span>
          {item.agentId && <StatusPill size="sm" tone="info" mono>{item.agentId}</StatusPill>}
        </div>
        <div className="agent-manager-inline-row">
          {item.sessionTitle && <span className="agent-manager-meta-text">{item.sessionTitle}</span>}
          {item.requestedAt && <span className="agent-manager-mono">{formatTime(item.requestedAt)}</span>}
        </div>
      </header>
      {item.reversibilityNote && <p className="agent-manager-note">{item.reversibilityNote}</p>}
      {item.argsSummary && <pre className="agent-manager-pre">{item.argsSummary}</pre>}
      {rejectOpen && (
        <form className="agent-manager-inline-form" onSubmit={(event) => { event.preventDefault(); onReject(reason); }}>
          <input type="text" className="agent-manager-input" placeholder="可选：说明拒绝理由或替代方案…"
            aria-label="拒绝理由" value={reason} disabled={busy} onChange={(e) => setReason(e.target.value)} />
          <ActionButton type="submit" size="xs" variant="danger" label="确认拒绝" disabled={busy} />
        </form>
      )}
      <div className="agent-manager-card-actions">
        <div className="agent-manager-inline-row">
          <ActionButton size="xs" variant="ghost" label={rejectOpen ? '收起理由' : '拒绝并说明'} disabled={busy}
            onClick={() => setRejectOpen((open) => !open)} />
          {item.sessionId && (
            <ActionButton size="xs" variant="ghost" label="定位会话" onClick={() => onJump(item.sessionId)} />
          )}
        </div>
        <div className="agent-manager-inline-row">
          <ActionButton size="sm" variant="danger" label="拒绝" disabled={busy} onClick={() => onReject(reason)} />
          <ActionButton size="sm" variant="primary" label={busy ? '处理中…' : '批准'} disabled={busy} onClick={onApprove} />
        </div>
      </div>
    </article>
  );
}

function QuestionInboxCard({ item, busy, onJump, onAnswer }: {
  item: PendingQuestionItem;
  busy: boolean;
  onJump: (sessionId: string) => void;
  onAnswer: (answer: string) => void;
}) {
  const [customAnswer, setCustomAnswer] = useState('');
  return (
    <article className="agent-manager-inbox-card is-question" data-call-id={item.callId}>
      <header className="agent-manager-inbox-head">
        <div className="agent-manager-inline-row">
          <StatusPill size="sm" tone="info">待回答</StatusPill>
          {item.stepHint && <StatusPill size="sm" tone="neutral">{item.stepHint}</StatusPill>}
        </div>
        <div className="agent-manager-inline-row">
          {item.sessionTitle && <span className="agent-manager-meta-text">{item.sessionTitle}</span>}
          {item.requestedAt && <span className="agent-manager-mono">{formatTime(item.requestedAt)}</span>}
        </div>
      </header>
      <p className="agent-manager-question-text">{item.question}</p>
      {item.options.length > 0 && (
        <div className="agent-manager-option-row">
          {item.options.map((opt, index) => {
            const isRecommended = item.recommendedIndex === index;
            return (
              <ActionButton key={`${opt}-${index}`} size="sm" variant={isRecommended ? 'primary' : 'secondary'}
                disabled={busy} className="agent-manager-option-btn" label={isRecommended ? `${opt}（推荐）` : opt}
                onClick={() => onAnswer(opt)}>
                <span>{opt}</span>
                {isRecommended && <StatusPill size="sm" tone="ok">推荐</StatusPill>}
              </ActionButton>
            );
          })}
        </div>
      )}
      <form className="agent-manager-inline-form" onSubmit={(event) => {
        event.preventDefault();
        if (customAnswer.trim()) {
          onAnswer(customAnswer);
          setCustomAnswer('');
        }
      }}>
        <input type="text" className="agent-manager-input" placeholder="输入自定义回答…" aria-label="自定义回答"
          value={customAnswer} disabled={busy} onChange={(e) => setCustomAnswer(e.target.value)} />
        <ActionButton type="submit" size="xs" variant="secondary" label={busy ? '提交中…' : '提交'}
          disabled={busy || !customAnswer.trim()} />
        {item.sessionId && (
          <ActionButton size="xs" variant="ghost" label="定位会话" onClick={() => onJump(item.sessionId)} />
        )}
      </form>
    </article>
  );
}

function SessionCard({ session, cancelling, onOpen, onCancel }: {
  session: ManagedSessionView;
  cancelling: boolean;
  onOpen: () => void;
  onCancel: () => void;
}) {
  const status = sessionStatusMeta(session);
  const modeLabel = modeBadgeText(session.mode);
  return (
    <article className={`agent-manager-session${session.running ? ' is-running' : ''}`} data-session-id={session.sessionId}>
      <div className="agent-manager-session-top">
        <div className="agent-manager-session-title-row">
          <span className="agent-manager-session-title" title={session.title}>{session.title}</span>
          {session.scratch && <StatusPill size="sm" tone="neutral">临时</StatusPill>}
          {session.running && modeLabel && <StatusPill size="sm" tone="info" mono>{modeLabel}</StatusPill>}
        </div>
        <StatusPill size="sm" dot pulse={status.pulse} tone={status.tone}>{status.label}</StatusPill>
      </div>

      <div className="agent-manager-session-badges">
        {session.activeSubagents > 0 && (
          <StatusPill size="sm" tone="info" mono>子代理 {session.activeSubagents}</StatusPill>
        )}
        {session.pendingApprovals.length > 0 && (
          <StatusPill size="sm" tone="warn" mono>待审批 {session.pendingApprovals.length}</StatusPill>
        )}
        {session.pendingQuestions.length > 0 && (
          <StatusPill size="sm" tone="warn" mono>待回答 {session.pendingQuestions.length}</StatusPill>
        )}
        {session.recentArtifacts.map((art) => (
          <StatusPill key={art.id} size="sm" tone={artifactTone(art.status)} title={`${artifactKindLabel(art.kind)} · ${art.title}`}>
            {artifactKindLabel(art.kind)}：{art.title}
          </StatusPill>
        ))}
      </div>

      <footer className="agent-manager-session-foot">
        <span className="agent-manager-mono">{session.updatedAt ? formatTime(session.updatedAt) : '—'}</span>
        <div className="agent-manager-inline-row">
          {session.running && (
            <ActionButton size="xs" variant="ghost" label={cancelling ? '中止中…' : '中止'}
              disabled={cancelling} onClick={onCancel} />
          )}
          <ActionButton size="xs" variant="secondary" label="打开会话" onClick={onOpen} />
        </div>
      </footer>
    </article>
  );
}
