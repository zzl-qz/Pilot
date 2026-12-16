import { useEffect, useState } from 'react';
import {
  cancelSessionDelegation,
  delegationStatusLabel,
  delegationStatusTone,
  fetchSessionDelegations,
  fetchWatchdogStatus,
  formatWatchdogInterval,
  isActiveDelegation,
  steerSessionDelegation,
  triggerWatchdogPatrol,
  type SessionDelegationsResult
} from '../../lib/coordination/delegation.js';
import { formatDateTime } from '../../lib/date-format.js';
import type {
  SessionDelegationView,
  WatchdogPatrolRecord,
  WatchdogStatusPayload
} from '../../types/coordination.js';
import { ActionButton } from '../ui/ActionButton.js';
import { StatusPill } from '../ui/StatusPill.js';
import './DelegationWatchdogSection.css';

interface DelegationWatchdogSectionProps {
  workspace: string;
  sessionId: string | null;
  refreshToken: number;
  onJumpSession: (targetSessionId: string) => void;
  onChanged?: () => void;
  initialWatchdog?: WatchdogStatusPayload | null;
  initialDelegations?: SessionDelegationsResult;
  disableAutoFetch?: boolean;
}

interface DelegationCardProps {
  item: SessionDelegationView;
  role: 'master' | 'worker';
  currentSessionId: string | null;
  busy: boolean;
  steeringId: string;
  steerText: string;
  onJumpSession: (targetSessionId: string) => void;
  onStartSteer: (delegationId: string) => void;
  onSteerTextChange: (value: string) => void;
  onSubmitSteer: (delegationId: string) => void;
  onCancelSteer: () => void;
  onCancelDelegation: (delegationId: string) => void;
}

const EMPTY_DELEGATIONS: SessionDelegationsResult = {
  masterDelegations: [],
  workerDelegations: [],
  unavailable: false,
  error: ''
};

function delegationCardClass(status: string): string {
  if (status === 'STALLED' || status === 'WAITING_APPROVAL') return 'delegation-item is-stalled';
  if (status === 'FAILED' || status === 'INTERRUPTED') return 'delegation-item is-failed';
  return 'delegation-item';
}

function watchdogStatusLabel(watchdog: WatchdogStatusPayload | null): string {
  if (watchdog === null) return '未就绪';
  return watchdog.enabled ? '运行中' : '已关闭';
}

function DelegationCard({
  item,
  role,
  currentSessionId,
  busy,
  steeringId,
  steerText,
  onJumpSession,
  onStartSteer,
  onSteerTextChange,
  onSubmitSteer,
  onCancelSteer,
  onCancelDelegation
}: DelegationCardProps) {
  const peerSessionId = role === 'master' ? item.workerSessionId : item.masterSessionId;
  const peerTitle = role === 'master' ? (item.workerTitle || item.workerSessionId) : (item.masterTitle || item.masterSessionId);
  const peerPrefix = role === 'master' ? '执行会话' : '上级会话';
  const active = isActiveDelegation(item.status);
  const canControl = role === 'master' && active && Boolean(currentSessionId);
  const isSteering = steeringId === item.id;
  const lastActivity = formatDateTime(item.lastActivityAt);

  return (
    <li className={delegationCardClass(item.status)} data-testid={`delegation-item-${item.id}`}>
      <div className="delegation-item-head">
        <span className="delegation-item-title" title={item.title}>{item.title}</span>
        <span className="overview-tags">
          <StatusPill size="sm" tone={delegationStatusTone(item.status)}>
            {delegationStatusLabel(item.status)}
          </StatusPill>
          {item.worktreeIsolated && <StatusPill size="sm" tone="neutral">独立工作树</StatusPill>}
        </span>
      </div>
      <div className="delegation-item-peer">
        <span className="delegation-item-peer-name" title={peerSessionId}>
          {peerPrefix}：{peerTitle || '未分配'}
        </span>
        {peerSessionId && peerSessionId !== currentSessionId && (
          <ActionButton
            size="xs"
            variant="ghost"
            label="跳转会话"
            disabled={busy}
            onClick={() => onJumpSession(peerSessionId)}
          />
        )}
      </div>
      {item.errorDetail && (
        <p className="delegation-item-summary is-error">异常：{item.errorDetail}</p>
      )}
      {!item.errorDetail && item.resultSummary && (
        <p className="delegation-item-summary">摘要：{item.resultSummary}</p>
      )}
      {!item.errorDetail && !item.resultSummary && item.objective && (
        <p className="delegation-item-summary">目标：{item.objective}</p>
      )}
      <div className="delegation-item-counters">
        <span>催办 {item.nudgeCount}/{item.maxNudges}</span>
        <span>重试 {item.retryCount}/{item.maxRetries}{item.autoRetry ? '（自动）' : ''}</span>
        {lastActivity && <span>活动 {lastActivity}</span>}
      </div>
      {canControl && (
        <div className="delegation-item-actions">
          <ActionButton
            size="xs"
            variant="secondary"
            label={isSteering ? '收起纠偏' : '纠偏'}
            disabled={busy}
            onClick={() => (isSteering ? onCancelSteer() : onStartSteer(item.id))}
          />
          <ActionButton
            size="xs"
            variant="danger"
            label="取消"
            disabled={busy}
            onClick={() => onCancelDelegation(item.id)}
          />
        </div>
      )}
      {canControl && isSteering && (
        <div
          className="delegation-steer-form"
          onKeyDown={(event) => {
            if (event.key !== 'Escape') return;
            event.stopPropagation();
            if (event.nativeEvent.isComposing || event.keyCode === 229) return;
            event.preventDefault();
            onCancelSteer();
          }}
        >
          <input
            className="overview-input"
            aria-label="纠偏指令"
            value={steerText}
            onChange={(event) => onSteerTextChange(event.target.value)}
            placeholder="输入纠偏说明并立即投递到执行会话"
            autoFocus
          />
          <div className="overview-form-actions">
            <ActionButton size="xs" variant="ghost" label="关闭" onClick={onCancelSteer} />
            <ActionButton
              size="xs"
              variant="primary"
              label="发送纠偏"
              disabled={busy || !steerText.trim()}
              onClick={() => onSubmitSteer(item.id)}
            />
          </div>
        </div>
      )}
    </li>
  );
}

/**
 * 多会话委派与看门狗巡检区块：
 * 顶部展示看门狗实时状态与「立即巡检」；下方分主会话与执行会话视图展示委派任务、进度计数与纠偏/取消/跳转操作。
 */
export function DelegationWatchdogSection({
  workspace,
  sessionId,
  refreshToken,
  onJumpSession,
  onChanged,
  initialWatchdog = null,
  initialDelegations = EMPTY_DELEGATIONS,
  disableAutoFetch = false
}: DelegationWatchdogSectionProps) {
  const [watchdog, setWatchdog] = useState<WatchdogStatusPayload | null>(initialWatchdog);
  const [delegations, setDelegations] = useState<SessionDelegationsResult>(initialDelegations);
  const [latestPatrol, setLatestPatrol] = useState<WatchdogPatrolRecord | null>(
    initialWatchdog?.recentPatrols?.[0] ?? null
  );
  const [loading, setLoading] = useState(false);
  const [patrolling, setPatrolling] = useState(false);
  const [busy, setBusy] = useState(false);
  const [localEpoch, setLocalEpoch] = useState(0);
  const [actionError, setActionError] = useState('');
  const [notice, setNotice] = useState('');
  const [steeringId, setSteeringId] = useState('');
  const [steerText, setSteerText] = useState('');

  useEffect(() => {
    setSteeringId('');
    setSteerText('');
    setActionError('');
    setNotice('');
  }, [sessionId]);

  useEffect(() => {
    if (disableAutoFetch || !workspace) return;
    let alive = true;
    setLoading(true);
    const loadDelegations = sessionId
      ? fetchSessionDelegations(sessionId)
      : Promise.resolve(EMPTY_DELEGATIONS);
    Promise.all([fetchWatchdogStatus(), loadDelegations])
      .then(([statusResult, delegationResult]) => {
        if (!alive) return;
        setWatchdog(statusResult);
        setDelegations(delegationResult);
        if (statusResult === null) {
          setLatestPatrol(null);
        } else if (statusResult.recentPatrols.length > 0) {
          setLatestPatrol(statusResult.recentPatrols[0]);
        }
      })
      .finally(() => {
        if (alive) setLoading(false);
      });
    return () => { alive = false; };
  }, [workspace, sessionId, refreshToken, localEpoch, disableAutoFetch]);

  const handlePatrol = async () => {
    setPatrolling(true);
    setActionError('');
    setNotice('');
    try {
      const record = await triggerWatchdogPatrol();
      setLatestPatrol(record);
      setNotice(record.summary || '已完成即时巡检');
      setLocalEpoch((value) => value + 1);
      onChanged?.();
    } catch (failure) {
      setActionError(failure instanceof Error ? failure.message : String(failure));
    } finally {
      setPatrolling(false);
    }
  };

  const handleSteer = async (delegationId: string) => {
    if (!sessionId || !steerText.trim()) return;
    setBusy(true);
    setActionError('');
    setNotice('');
    try {
      const result = await steerSessionDelegation(sessionId, delegationId, steerText.trim());
      setSteeringId('');
      setSteerText('');
      setNotice(result.delivered ? '纠偏指令已投递至执行会话' : '纠偏指令已记录，等待执行会话接收');
      setLocalEpoch((value) => value + 1);
      onChanged?.();
    } catch (failure) {
      setActionError(failure instanceof Error ? failure.message : String(failure));
    } finally {
      setBusy(false);
    }
  };

  const handleCancel = async (delegationId: string) => {
    if (!sessionId) return;
    setBusy(true);
    setActionError('');
    setNotice('');
    try {
      await cancelSessionDelegation(sessionId, delegationId, '用户从协调面板手动取消');
      if (steeringId === delegationId) {
        setSteeringId('');
        setSteerText('');
      }
      setNotice('已取消该委派任务');
      setLocalEpoch((value) => value + 1);
      onChanged?.();
    } catch (failure) {
      setActionError(failure instanceof Error ? failure.message : String(failure));
    } finally {
      setBusy(false);
    }
  };

  const effectivePatrol = latestPatrol ?? watchdog?.recentPatrols?.[0] ?? null;
  const lastPatrolText = formatDateTime(effectivePatrol?.timestamp || watchdog?.lastPatrolAt, { fallback: '尚未巡检' });
  const masterList = delegations.masterDelegations;
  const workerList = delegations.workerDelegations;
  const hasStalled = Boolean(watchdog && watchdog.stalledDelegations > 0);
  const watchdogLabel = watchdogStatusLabel(watchdog);
  const watchdogTone = watchdog?.enabled ? 'ok' : 'neutral';

  const renderGroup = (
    items: SessionDelegationView[],
    role: 'master' | 'worker',
    heading: string,
    testId: string
  ) => (
    <section className="overview-coord-block" data-testid={testId}>
      <h4>{heading}（{items.length}）</h4>
      <ul className="delegation-list">
        {items.map((item) => (
          <DelegationCard
            key={item.id}
            item={item}
            role={role}
            currentSessionId={sessionId}
            busy={busy || patrolling}
            steeringId={steeringId}
            steerText={steerText}
            onJumpSession={onJumpSession}
            onStartSteer={(id) => { setSteeringId(id); setSteerText(''); }}
            onSteerTextChange={setSteerText}
            onSubmitSteer={(id) => void handleSteer(id)}
            onCancelSteer={() => { setSteeringId(''); setSteerText(''); }}
            onCancelDelegation={(id) => void handleCancel(id)}
          />
        ))}
      </ul>
    </section>
  );

  return (
    <div className="watchdog-section" data-testid="delegation-watchdog-section">
      <section className={hasStalled ? 'watchdog-card has-stalled' : 'watchdog-card'} data-testid="watchdog-status-card">
        <div className="watchdog-head">
          <div className="watchdog-title-group">
            <h4>看门狗巡检</h4>
            <StatusPill size="sm" dot={Boolean(watchdog?.enabled)} tone={watchdogTone}>
              {watchdogLabel}
            </StatusPill>
            {hasStalled && watchdog && (
              <StatusPill size="sm" tone="warn">停滞 {watchdog.stalledDelegations}</StatusPill>
            )}
          </div>
          <ActionButton
            size="xs"
            variant="secondary"
            label="立即巡检"
            loading={patrolling}
            loadingLabel="巡检中…"
            disabled={busy}
            onClick={() => void handlePatrol()}
          />
        </div>
        {watchdog ? (
          <>
            <div className="watchdog-metrics">
              <div className="watchdog-metric">
                <span className="watchdog-metric-label">巡检间隔</span>
                <span className="watchdog-metric-value">
                  {formatWatchdogInterval(watchdog.intervalMs)}
                </span>
              </div>
              <div className="watchdog-metric">
                <span className="watchdog-metric-label">活跃 / 累计巡检</span>
                <span className="watchdog-metric-value">
                  {watchdog.activeDelegations} / {watchdog.totalPatrols}
                </span>
              </div>
              <div className="watchdog-metric">
                <span className="watchdog-metric-label">催办 / 自愈</span>
                <span className="watchdog-metric-value">
                  {watchdog.totalNudges} / {watchdog.totalAutoRetries}
                </span>
              </div>
              <div className="watchdog-metric">
                <span className="watchdog-metric-label">主会话唤醒</span>
                <span className="watchdog-metric-value">{watchdog.totalMasterWakeups}</span>
              </div>
            </div>
            <div className="watchdog-patrol-summary" data-testid="watchdog-latest-summary">
              <span className="watchdog-patrol-meta">
                最近巡检：{lastPatrolText}
                {effectivePatrol && effectivePatrol.durationMs > 0 ? ` · ${effectivePatrol.durationMs}ms` : ''}
              </span>
              <span>{effectivePatrol?.summary || '暂无巡检摘要'}</span>
            </div>
          </>
        ) : (
          <p className="overview-line">
            {loading ? '正在读取看门狗状态…' : '看门狗巡检接口未就绪或暂不可用，不影响常规协作面板。'}
          </p>
        )}
        {notice && <p className="watchdog-notice" role="status">{notice}</p>}
        {actionError && <p className="overview-error" role="alert">{actionError}</p>}
      </section>

      {delegations.error && (
        <p className="overview-line is-warn" role="status">委派列表暂不可用：{delegations.error}</p>
      )}

      {masterList.length > 0 && renderGroup(masterList, 'master', '派出的子会话任务', 'delegation-master-list')}
      {workerList.length > 0 && renderGroup(workerList, 'worker', '收到的上级委派', 'delegation-worker-list')}

      {!loading && masterList.length === 0 && workerList.length === 0 && (
        <section className="overview-coord-block" data-testid="delegation-empty-state">
          <h4>主从会话委派</h4>
          <p className="overview-line">
            {sessionId ? '当前会话暂无派出或收到的委派任务。' : '选定或新建会话后可查看主从委派任务。'}
          </p>
        </section>
      )}
    </div>
  );
}
