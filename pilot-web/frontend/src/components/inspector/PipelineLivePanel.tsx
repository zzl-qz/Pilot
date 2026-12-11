import { useCallback, useEffect, useMemo, useState } from 'react';
import { api } from '../../api.js';
import { ActionButton } from '../ui/ActionButton.js';
import { EmptyState } from '../ui/EmptyState.js';
import { PanelHeader } from '../ui/PanelHeader.js';
import { StatusPill, type StatusPillTone } from '../ui/StatusPill.js';
import './PipelineLivePanel.css';

interface PipelineUpdatedPayload {
  pipelineId: string;
  pipelineName: string;
  status: string;
  stepIndex: number;
  totalSteps: number;
  stepName: string;
  stepType: string;
  stepStatus: string;
  attempt: number;
  durationMs: number;
  summary: string;
  waitingApprovalCallId: string;
}

type PipelineEventInput =
  | PipelineUpdatedPayload
  | {
      type?: string;
      payload: PipelineUpdatedPayload;
      sequence?: number;
      timestamp?: string | number;
      sessionId?: string;
      runId?: string | null;
    };

interface PipelineStepSnapshot {
  stepIndex: number;
  stepId: string;
  stepName: string;
  stepType: string;
  status: string;
  attempt: number;
  durationMs: number;
  summary: string;
  waitingApprovalCallId: string;
}

interface PipelineRunSnapshot {
  pipelineId: string;
  pipelineName: string;
  sessionId?: string;
  runId?: string;
  status: string;
  currentStepIndex: number;
  totalSteps: number;
  startedAtEpochMs?: number;
  updatedAtEpochMs?: number;
  durationMs: number;
  summary: string;
  waitingApprovalCallId: string;
  steps: PipelineStepSnapshot[];
}

interface PipelineLivePanelProps {
  /** 实时收到的 pipeline.updated 事件列表（兼容纯载荷或 SSE EventEnvelope）。 */
  events?: ReadonlyArray<PipelineEventInput>;
  /** 可选：外部已聚合的运行快照列表。 */
  runs?: ReadonlyArray<PipelineRunSnapshot>;
  /** 当前会话 ID；用于过滤与断线重连后拉取 /api/pipelines/runs 快照。 */
  sessionId?: string | null;
  /** 就地审批回调；未传时默认调用 POST /api/approvals/{callId}。 */
  onApprove?: (callId: string, allow: boolean, reason?: string) => void | Promise<void>;
  /** 挂载或切换 sessionId 时是否自动从服务端恢复近期流水线快照（默认 true）。 */
  fetchActiveOnMount?: boolean;
}

type StatusKey = 'pending' | 'running' | 'waiting' | 'completed' | 'failed' | 'cancelled';
type StatusVisual = { key: StatusKey; label: string; tone: StatusPillTone; pulse: boolean };

const STEP_KIND_LABELS: Record<string, string> = {
  per_file_review: '逐文件审查',
  test_then_fix: '先测后修',
  subagent: '子代理',
  command: '命令执行',
  walkthrough: '走查文档',
  pipeline: '流水线'
};

function normalizeStatus(raw: string | undefined): string {
  return (raw ?? '').trim().toUpperCase();
}

function getStatusVisual(rawStatus: string | undefined): StatusVisual {
  switch (normalizeStatus(rawStatus)) {
    case 'RUNNING': return { key: 'running', label: '运行中', tone: 'info', pulse: true };
    case 'WAITING_APPROVAL': return { key: 'waiting', label: '待批准', tone: 'warn', pulse: true };
    case 'COMPLETED': return { key: 'completed', label: '已完成', tone: 'ok', pulse: false };
    case 'FAILED': return { key: 'failed', label: '失败', tone: 'danger', pulse: false };
    case 'CANCELLED': return { key: 'cancelled', label: '已中止', tone: 'neutral', pulse: false };
    default: return { key: 'pending', label: '排队中', tone: 'neutral', pulse: false };
  }
}

function isActiveStatus(rawStatus: string | undefined): boolean {
  const norm = normalizeStatus(rawStatus);
  return norm === 'RUNNING' || norm === 'WAITING_APPROVAL';
}

function isTerminalStatus(rawStatus: string | undefined): boolean {
  const norm = normalizeStatus(rawStatus);
  return norm === 'COMPLETED' || norm === 'FAILED' || norm === 'CANCELLED';
}

function extractPayload(item: PipelineEventInput, sessionId?: string | null): PipelineUpdatedPayload | null {
  if (!item || typeof item !== 'object') return null;
  if ('payload' in item) {
    if (item.type && item.type !== 'pipeline.updated') return null;
    if (sessionId && item.sessionId && item.sessionId !== sessionId) return null;
    return item.payload && typeof item.payload.pipelineId === 'string' ? item.payload : null;
  }
  return typeof item.pipelineId === 'string' ? item : null;
}

function ensureStepSlots(steps: PipelineStepSnapshot[], totalSteps: number): PipelineStepSnapshot[] {
  const next = steps.map((s) => ({ ...s }));
  const target = Math.max(totalSteps, next.length);
  for (let idx = 1; idx <= target; idx += 1) {
    if (!next.some((s) => s.stepIndex === idx)) {
      next.push({
        stepIndex: idx,
        stepId: `step_${idx}`,
        stepName: `步骤 ${idx}`,
        stepType: '',
        status: 'PENDING',
        attempt: 0,
        durationMs: 0,
        summary: '',
        waitingApprovalCallId: ''
      });
    }
  }
  return next.sort((a, b) => a.stepIndex - b.stepIndex);
}

/** 将服务端快照与实时 SSE pipeline.updated 事件合并为有序流水线运行列表。 */
export function buildPipelineRuns(
  baseRuns: ReadonlyArray<PipelineRunSnapshot>,
  events: ReadonlyArray<PipelineEventInput>,
  sessionId?: string | null
): PipelineRunSnapshot[] {
  const map = new Map<string, PipelineRunSnapshot>();
  let orderCounter = 1;

  for (const run of baseRuns) {
    if (!run?.pipelineId) continue;
    if (sessionId && run.sessionId && run.sessionId !== sessionId) continue;
    map.set(run.pipelineId, { ...run, steps: ensureStepSlots(run.steps ?? [], run.totalSteps) });
  }

  for (const item of events) {
    const ev = extractPayload(item, sessionId);
    if (!ev?.pipelineId) continue;
    orderCounter += 1;
    const existing = map.get(ev.pipelineId);
    const total = Math.max(ev.totalSteps || 0, existing?.totalSteps || 0, ev.stepIndex || 0);
    const steps = ensureStepSlots(existing?.steps ?? [], total);
    const runStatus = normalizeStatus(ev.status) || existing?.status || 'RUNNING';
    const stepStatus = normalizeStatus(ev.stepStatus) || runStatus;
    const callId = ev.waitingApprovalCallId || '';

    if (ev.stepIndex >= 1 && ev.stepIndex <= steps.length) {
      const slot = steps[ev.stepIndex - 1];
      steps[ev.stepIndex - 1] = {
        ...slot,
        stepName: ev.stepName || slot.stepName,
        stepType: ev.stepType || slot.stepType,
        status: stepStatus,
        attempt: ev.attempt > 0 ? ev.attempt : slot.attempt,
        durationMs: ev.durationMs > 0 ? ev.durationMs : slot.durationMs,
        summary: ev.summary || slot.summary,
        waitingApprovalCallId: stepStatus === 'WAITING_APPROVAL' ? callId : ''
      };
    }

    if (isTerminalStatus(runStatus)) {
      for (let i = 0; i < steps.length; i += 1) {
        if (steps[i].waitingApprovalCallId) steps[i] = { ...steps[i], waitingApprovalCallId: '' };
      }
    }

    map.set(ev.pipelineId, {
      pipelineId: ev.pipelineId,
      pipelineName: ev.pipelineName || existing?.pipelineName || ev.pipelineId,
      sessionId: existing?.sessionId || sessionId || '',
      runId: existing?.runId || '',
      status: runStatus,
      currentStepIndex: ev.stepIndex > 0 ? ev.stepIndex : (existing?.currentStepIndex ?? 0),
      totalSteps: total,
      startedAtEpochMs: existing?.startedAtEpochMs,
      updatedAtEpochMs: Math.max(existing?.updatedAtEpochMs ?? 0, orderCounter),
      durationMs: ev.stepIndex === 0 || isTerminalStatus(runStatus)
        ? ev.durationMs
        : Math.max(existing?.durationMs ?? 0, ev.durationMs),
      summary: ev.summary || existing?.summary || '',
      waitingApprovalCallId: runStatus === 'WAITING_APPROVAL' ? callId : '',
      steps
    });
  }

  return Array.from(map.values()).sort((a, b) => {
    const activeDiff = Number(isActiveStatus(b.status)) - Number(isActiveStatus(a.status));
    return activeDiff !== 0 ? activeDiff : (b.updatedAtEpochMs ?? 0) - (a.updatedAtEpochMs ?? 0);
  });
}

function formatDuration(ms: number | undefined): string {
  if (!ms || ms <= 0) return '0ms';
  if (ms < 1000) return `${Math.round(ms)}ms`;
  const totalSeconds = ms / 1000;
  if (totalSeconds < 60) return `${totalSeconds.toFixed(1)}s`;
  return `${Math.floor(totalSeconds / 60)}m ${Math.round(totalSeconds % 60)}s`;
}

function computeProgress(run: PipelineRunSnapshot): { completed: number; total: number; percent: number } {
  const total = Math.max(run.totalSteps || 0, run.steps.length);
  if (total === 0) return { completed: 0, total: 0, percent: 0 };
  const completed = run.steps.filter((s) => normalizeStatus(s.status) === 'COMPLETED').length;
  const percent = normalizeStatus(run.status) === 'COMPLETED'
    ? 100
    : Math.min(100, Math.round((completed / total) * 100));
  return { completed, total, percent };
}

function describeBottleneck(run: PipelineRunSnapshot): { tone: 'warn' | 'danger' | 'neutral'; text: string } | null {
  const status = normalizeStatus(run.status);
  if (status === 'WAITING_APPROVAL') {
    const waitingStep = run.steps.find((s) => normalizeStatus(s.status) === 'WAITING_APPROVAL');
    return {
      tone: 'warn',
      text: waitingStep
        ? `当前卡在第 ${waitingStep.stepIndex}/${run.totalSteps} 步「${waitingStep.stepName}」· 等待人工批准`
        : '当前卡在流水线运行前审批 · 批准后开始执行各步骤'
    };
  }
  if (status === 'FAILED') {
    const failedStep = run.steps.find((s) => normalizeStatus(s.status) === 'FAILED');
    if (failedStep) {
      const retryNote = failedStep.attempt > 1 ? `（已尝试 ${failedStep.attempt} 次）` : '';
      return { tone: 'danger', text: `在第 ${failedStep.stepIndex}/${run.totalSteps} 步「${failedStep.stepName}」失败${retryNote}` };
    }
    return { tone: 'danger', text: run.summary || '流水线执行失败' };
  }
  if (status === 'CANCELLED') return { tone: 'neutral', text: run.summary || '流水线已取消执行' };
  return null;
}

function StepStatusIcon({ status }: { status: string }) {
  const { key } = getStatusVisual(status);
  if (key === 'running') {
    return (
      <svg className="pipeline-step-svg pipeline-step-svg--spin" viewBox="0 0 16 16" fill="none" stroke="currentColor" strokeWidth="1.6" strokeLinecap="round" aria-hidden="true">
        <circle cx="8" cy="8" r="6" strokeOpacity="0.25" />
        <path d="M8 2a6 6 0 0 1 6 6" />
      </svg>
    );
  }
  if (key === 'pending') {
    return (
      <svg className="pipeline-step-svg" viewBox="0 0 16 16" fill="none" stroke="currentColor" strokeWidth="1.5" aria-hidden="true">
        <circle cx="8" cy="8" r="5.5" strokeDasharray="2.5 2.5" />
      </svg>
    );
  }
  const iconPaths: Record<Exclude<StatusKey, 'running' | 'pending'>, string> = {
    completed: 'M8 1.8a6.2 6.2 0 1 1 0 12.4 6.2 6.2 0 0 1 0-12.4ZM5.2 8.2l1.9 1.9 3.8-4.1',
    failed: 'M8 1.8a6.2 6.2 0 1 1 0 12.4 6.2 6.2 0 0 1 0-12.4ZM5.6 5.6l4.8 4.8M10.4 5.6l-4.8 4.8',
    waiting: 'M8 2 3 4v4c0 3 5 6 5 6s5-3 5-6V4ZM8 5.4v2.8M8 10.6h.01',
    cancelled: 'M8 1.8a6.2 6.2 0 1 1 0 12.4 6.2 6.2 0 0 1 0-12.4ZM5 8h6'
  };
  return (
    <svg className="pipeline-step-svg" viewBox="0 0 16 16" fill="none" stroke="currentColor" strokeWidth="1.6" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">
      <path d={iconPaths[key]} />
    </svg>
  );
}

function ApprovalActions({
  callId,
  targetLabel,
  busyState,
  onDecision
}: {
  callId: string;
  targetLabel: string;
  busyState?: 'approve' | 'reject';
  onDecision: (callId: string, allow: boolean) => void;
}) {
  return (
    <div className="pipeline-approval-actions">
      <ActionButton
        size="sm"
        variant="primary"
        disabled={Boolean(busyState)}
        label={`批准继续${targetLabel}`}
        onClick={() => onDecision(callId, true)}
      >
        {busyState === 'approve' ? '正在批准…' : '批准继续'}
      </ActionButton>
      <ActionButton
        size="sm"
        variant="danger"
        disabled={Boolean(busyState)}
        label={`拒绝中止${targetLabel}`}
        onClick={() => onDecision(callId, false)}
      >
        {busyState === 'reject' ? '正在拒绝…' : '拒绝中止'}
      </ActionButton>
    </div>
  );
}

export function PipelineLivePanel({
  events = [],
  runs = [],
  sessionId,
  onApprove,
  fetchActiveOnMount = true
}: PipelineLivePanelProps) {
  const [fetchedRuns, setFetchedRuns] = useState<PipelineRunSnapshot[]>([]);
  const [loading, setLoading] = useState(false);
  const [errorMessage, setErrorMessage] = useState('');
  const [selectedId, setSelectedId] = useState('');
  const [submitting, setSubmitting] = useState<Record<string, 'approve' | 'reject'>>({});

  const loadSnapshots = useCallback(async (signal?: AbortSignal) => {
    setLoading(true);
    setErrorMessage('');
    try {
      const query = sessionId ? `?sessionId=${encodeURIComponent(sessionId)}` : '';
      const response = await fetch(`/api/pipelines/runs${query}`, { signal });
      if (!response.ok) throw new Error(`拉取流水线进度失败（HTTP ${response.status}）`);
      const data: unknown = await response.json();
      if (!signal?.aborted && Array.isArray(data)) setFetchedRuns(data as PipelineRunSnapshot[]);
    } catch (err) {
      if (signal?.aborted) return;
      setErrorMessage(err instanceof Error ? err.message : '拉取流水线快照失败');
    } finally {
      if (!signal?.aborted) setLoading(false);
    }
  }, [sessionId]);

  useEffect(() => {
    setSelectedId('');
    if (!fetchActiveOnMount) return;
    const controller = new AbortController();
    void loadSnapshots(controller.signal);
    return () => controller.abort();
  }, [fetchActiveOnMount, loadSnapshots]);

  const combinedBase = useMemo(() => [...fetchedRuns, ...runs], [fetchedRuns, runs]);
  const mergedRuns = useMemo(() => buildPipelineRuns(combinedBase, events, sessionId), [combinedBase, events, sessionId]);
  const activeRun = useMemo(() => {
    if (!mergedRuns.length) return null;
    return (selectedId && mergedRuns.find((r) => r.pipelineId === selectedId)) || mergedRuns[0];
  }, [mergedRuns, selectedId]);

  const handleDecision = useCallback(async (callId: string, allow: boolean) => {
    if (!callId || submitting[callId]) return;
    setErrorMessage('');
    setSubmitting((prev) => ({ ...prev, [callId]: allow ? 'approve' : 'reject' }));
    try {
      if (onApprove) await onApprove(callId, allow);
      else await api.approval(callId, allow);
    } catch (err) {
      setErrorMessage(err instanceof Error ? err.message : '提交审批决策失败');
    } finally {
      setSubmitting((prev) => {
        const next = { ...prev };
        delete next[callId];
        return next;
      });
    }
  }, [onApprove, submitting]);

  const activeRunVisual = activeRun ? getStatusVisual(activeRun.status) : null;
  const progress = activeRun ? computeProgress(activeRun) : null;
  const bottleneck = activeRun ? describeBottleneck(activeRun) : null;
  const stepHasWaitingCall = Boolean(
    activeRun?.steps.some((s) => normalizeStatus(s.status) === 'WAITING_APPROVAL' && Boolean(s.waitingApprovalCallId))
  );
  const preRunCallId = activeRun && normalizeStatus(activeRun.status) === 'WAITING_APPROVAL' && !stepHasWaitingCall
    ? activeRun.waitingApprovalCallId
    : '';

  return (
    <section className="pipeline-live-panel" role="region" aria-label="流水线实时进度">
      <PanelHeader
        compact
        title="流水线直播"
        count={mergedRuns.length > 0 ? mergedRuns.length : undefined}
        meta={activeRunVisual ? (
          <StatusPill tone={activeRunVisual.tone} dot pulse={activeRunVisual.pulse}>{activeRunVisual.label}</StatusPill>
        ) : undefined}
        actions={(
          <ActionButton
            size="xs"
            variant="ghost"
            disabled={loading}
            label="刷新流水线状态"
            title="从服务端同步当前流水线进度"
            onClick={() => void loadSnapshots()}
          >
            {loading ? '同步中…' : '刷新'}
          </ActionButton>
        )}
      />

      {errorMessage && <div className="pipeline-live-error" role="alert">{errorMessage}</div>}

      {!activeRun ? (
        <div className="pipeline-live-empty">
          <EmptyState
            borderless
            title="暂无运行中的流水线"
            description="使用 /pipeline 或调用 run_pipeline 后，阶段进度、重试次数与审批卡点将实时显示在这里。"
          />
        </div>
      ) : (
        <div className="pipeline-live-body">
          {mergedRuns.length > 1 && (
            <div className="pipeline-run-switcher" role="tablist" aria-label="切换流水线运行记录">
              {mergedRuns.map((run) => {
                const visual = getStatusVisual(run.status);
                const isSelected = run.pipelineId === activeRun.pipelineId;
                return (
                  <ActionButton
                    key={run.pipelineId}
                    size="xs"
                    variant="ghost"
                    role="tab"
                    aria-selected={isSelected}
                    className={isSelected ? 'pipeline-run-tab is-active' : 'pipeline-run-tab'}
                    label={`${run.pipelineName}（${visual.label}）`}
                    onClick={() => setSelectedId(run.pipelineId)}
                  >
                    <span className={`pipeline-run-tab__dot pipeline-run-tab__dot--${visual.key}`} aria-hidden="true" />
                    <span className="pipeline-run-tab__name">{run.pipelineName}</span>
                  </ActionButton>
                );
              })}
            </div>
          )}

          <div className="pipeline-overview-card" data-status={activeRunVisual?.key}>
            <div className="pipeline-overview-top">
              <div className="pipeline-overview-title-group">
                <h4 className="pipeline-overview-name">{activeRun.pipelineName}</h4>
                <span className="pipeline-overview-id">{activeRun.pipelineId}</span>
              </div>
              <span className="pipeline-overview-duration">{formatDuration(activeRun.durationMs)}</span>
            </div>

            {progress && (
              <div className="pipeline-progress-block">
                <div className="pipeline-progress-meta">
                  <span>已完成 {progress.completed} / {progress.total} 步</span>
                  <span className="pipeline-progress-pct">{progress.percent}%</span>
                </div>
                <div
                  className="pipeline-progress-track"
                  role="progressbar"
                  aria-label="流水线总进度"
                  aria-valuemin={0}
                  aria-valuemax={100}
                  aria-valuenow={progress.percent}
                >
                  <div
                    className={`pipeline-progress-fill pipeline-progress-fill--${activeRunVisual?.key ?? 'pending'}`}
                    style={{ width: `${progress.percent}%` }}
                  />
                </div>
              </div>
            )}

            {bottleneck && (
              <div className={`pipeline-bottleneck pipeline-bottleneck--${bottleneck.tone}`} aria-live="polite">
                <span className="pipeline-bottleneck__text">{bottleneck.text}</span>
                {preRunCallId && (
                  <div className="pipeline-approval-box">
                    {activeRun.summary && <p className="pipeline-approval-prompt">{activeRun.summary}</p>}
                    <ApprovalActions
                      callId={preRunCallId}
                      targetLabel="流水线"
                      busyState={submitting[preRunCallId]}
                      onDecision={(id, allow) => void handleDecision(id, allow)}
                    />
                  </div>
                )}
              </div>
            )}
          </div>

          <ol className="pipeline-step-list" aria-label="流水线步骤列表">
            {activeRun.steps.map((step, idx) => {
              const visual = getStatusVisual(step.status);
              const isWaiting = visual.key === 'waiting' && Boolean(step.waitingApprovalCallId);
              const isLast = idx === activeRun.steps.length - 1;
              const callId = step.waitingApprovalCallId;

              return (
                <li key={`${activeRun.pipelineId}-${step.stepIndex}`} className="pipeline-step-item" data-status={visual.key}>
                  <div className="pipeline-step-rail" aria-hidden="true">
                    <span className={`pipeline-step-icon pipeline-step-icon--${visual.key}`}>
                      <StepStatusIcon status={step.status} />
                    </span>
                    {!isLast && <span className={`pipeline-step-connector pipeline-step-connector--${visual.key}`} />}
                  </div>

                  <div className={`pipeline-step-card pipeline-step-card--${visual.key}`}>
                    <div className="pipeline-step-head">
                      <div className="pipeline-step-title-row">
                        <span className="pipeline-step-index">#{step.stepIndex}</span>
                        <span className="pipeline-step-name">{step.stepName}</span>
                        {step.stepType && (
                          <span className="pipeline-step-kind">{STEP_KIND_LABELS[step.stepType] ?? step.stepType}</span>
                        )}
                      </div>
                      <StatusPill tone={visual.tone} dot pulse={visual.pulse}>{visual.label}</StatusPill>
                    </div>

                    {(step.attempt > 0 || step.durationMs > 0) && (
                      <div className="pipeline-step-metrics">
                        {step.attempt > 1 ? (
                          <span className="pipeline-step-metric pipeline-step-metric--retry">
                            第 {step.attempt} 次尝试（已重试 {step.attempt - 1} 次）
                          </span>
                        ) : (
                          step.attempt === 1 && <span className="pipeline-step-metric">尝试 1 次</span>
                        )}
                        {step.durationMs > 0 && (
                          <span className="pipeline-step-metric">耗时 {formatDuration(step.durationMs)}</span>
                        )}
                      </div>
                    )}

                    {step.summary && <p className="pipeline-step-summary">{step.summary}</p>}

                    {isWaiting && (
                      <ApprovalActions
                        callId={callId}
                        targetLabel={`步骤 ${step.stepName}`}
                        busyState={submitting[callId]}
                        onDecision={(id, allow) => void handleDecision(id, allow)}
                      />
                    )}
                  </div>
                </li>
              );
            })}
          </ol>
        </div>
      )}
    </section>
  );
}

export default PipelineLivePanel;
