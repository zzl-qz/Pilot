import { useEffect, useRef, useState } from 'react';
import { api } from '../../api.js';
import { useStore } from '../../store.js';
import { createCoordinationFeed, type CoordinationFeedState } from '../../lib/coordination/feed.js';
import {
  alertKindLabel, connectionLabel, handoffStatusLabel, openFor, readBoard,
  requestStatusLabel, sessionStatusLabel
} from '../../lib/coordination/board.js';
import { isDelegationOrWatchdogEvent } from '../../lib/coordination/delegation.js';
import type { CoordinationBoard, CoordinationSessionView } from '../../types/coordination.js';
import { ActionButton } from '../ui/ActionButton.js';
import { EmptyState } from '../ui/EmptyState.js';
import { PanelHeader } from '../ui/PanelHeader.js';
import { StatusPill, type StatusPillTone } from '../ui/StatusPill.js';
import { DelegationWatchdogSection } from './DelegationWatchdogSection.js';
import { E2eReportPanel } from './E2eReportPanel.js';
import './inspector.css';

/** 一批事件合成一次重读：短时间内的多次改动不该每次都整块拉取看板。 */
const EVENT_REFRESH_MS = 200;

function feedPillTone(status: string): StatusPillTone {
  if (status === 'live') return 'ok';
  if (status === 'reconnecting' || status === 'connecting') return 'warn';
  if (status === 'error' || status === 'closed') return 'danger';
  return 'neutral';
}

function sessionPillTone(status?: string): StatusPillTone {
  const s = String(status || '').toUpperCase();
  if (s === 'RUNNING' || s === 'ACTIVE') return 'info';
  if (s === 'COMPLETED') return 'ok';
  if (s === 'FAILED' || s === 'BLOCKED') return 'danger';
  return 'neutral';
}

/**
 * 工作区看板：同一协调范围内所有会话在做什么、谁占着文件、谁还在等回应或仲裁。
 *
 * <p>自动接收工作区事件流（游标续传、断线重连），手动刷新留作兜底。
 * 对其他会话只提供查看、请求协作、请求交接；接受或放弃改动始终由拥有沙箱的会话自己做。
 */
export function WorkspaceOverviewPanel() {
  const workspace = useStore((state) => state.workspace);
  const sessionId = useStore((state) => state.sessionId);
  const [board, setBoard] = useState<CoordinationBoard | null>(null);
  const [error, setError] = useState('');
  const [actionError, setActionError] = useState('');
  const [loading, setLoading] = useState(false);
  const [busy, setBusy] = useState(false);
  const [epoch, setEpoch] = useState(0);
  const [delegationEpoch, setDelegationEpoch] = useState(0);
  const [feed, setFeed] = useState<CoordinationFeedState | null>(null);
  const [target, setTarget] = useState('');
  const [reason, setReason] = useState('');
  const [handoffTarget, setHandoffTarget] = useState('');
  const [handoffTask, setHandoffTask] = useState('');
  const [handoffSummary, setHandoffSummary] = useState('');
  const [expanded, setExpanded] = useState('');
  const feedRef = useRef<ReturnType<typeof createCoordinationFeed> | null>(null);

  useEffect(() => {
    if (!workspace) {
      setBoard(null);
      setError('');
      return;
    }
    let alive = true;
    setLoading(true);
    // 没有会话时退回旧概览接口：协调动作都要以某个会话发起方身份执行。
    const request = sessionId ? api.coordinationBoard(sessionId) : api.workspaceOverview(workspace);
    request.then((result) => {
      if (!alive) return;
      const next = readBoard(result);
      setBoard(next);
      setError(next ? '' : '看板响应无法识别');
    }).catch((failure: unknown) => {
      if (!alive) return;
      setBoard(null);
      setError(failure instanceof Error ? failure.message : String(failure));
    }).finally(() => {
      if (alive) setLoading(false);
    });
    return () => { alive = false; };
  }, [workspace, sessionId, epoch]);

  useEffect(() => {
    if (!workspace) return;
    let refreshTimer: ReturnType<typeof setTimeout> | null = null;
    let delegationTimer: ReturnType<typeof setTimeout> | null = null;
    const refreshSoon = () => {
      if (refreshTimer) clearTimeout(refreshTimer);
      refreshTimer = setTimeout(() => {
        refreshTimer = null;
        setEpoch((value) => value + 1);
      }, EVENT_REFRESH_MS);
    };
    const refreshDelegationSoon = () => {
      if (delegationTimer) clearTimeout(delegationTimer);
      delegationTimer = setTimeout(() => {
        delegationTimer = null;
        setDelegationEpoch((value) => value + 1);
      }, EVENT_REFRESH_MS);
    };
    const stream = createCoordinationFeed({
      url: (cursor) => `/api/workspace/events?workspace=${encodeURIComponent(workspace)}`
        + (sessionId ? `&session=${encodeURIComponent(sessionId)}` : '') + `&after=${cursor}`,
      createSource: (url) => new EventSource(url),
      onEvent: (frame) => {
        refreshSoon();
        if (isDelegationOrWatchdogEvent(frame.type)) refreshDelegationSoon();
      },
      onReset: () => {
        refreshSoon();
        refreshDelegationSoon();
      },
      onState: (state) => setFeed({ ...state })
    });
    feedRef.current = stream;
    stream.start();
    setFeed({ ...stream.state() });
    return () => {
      if (refreshTimer) clearTimeout(refreshTimer);
      if (delegationTimer) clearTimeout(delegationTimer);
      stream.stop();
      feedRef.current = null;
    };
  }, [workspace, sessionId]);

  const run = async (action: () => Promise<unknown>) => {
    setBusy(true);
    setActionError('');
    try {
      await action();
      setEpoch((value) => value + 1);
      return true;
    } catch (failure) {
      setActionError(failure instanceof Error ? failure.message : String(failure));
      return false;
    } finally {
      setBusy(false);
    }
  };

  if (!workspace) {
    return (
      <div className="overview-empty">
        <EmptyState borderless title="尚未选定工作区" description="先选定一个工作区目录以查看并发会话与协作状态。" />
      </div>
    );
  }

  const snapshot = board?.snapshot ?? null;
  const me = sessionId || '';
  // 未创建会话时只读工作区概览：没有协调快照时按概览里的会话列表展示。
  const sessions: CoordinationSessionView[] = snapshot?.sessions.length
    ? snapshot.sessions
    : (board?.overview?.sessions || []).map((item) => ({
      sessionId: item.sessionId, title: item.title, status: item.running ? 'RUNNING' : 'PAUSED',
      workspace: board?.overview?.workspace || '', online: false, archived: false
    }));
  const claims = snapshot?.claims || [];
  const alerts = snapshot?.alerts || [];
  const incoming = snapshot ? openFor(snapshot.requests, me, 'incoming') : [];
  const outgoing = snapshot ? openFor(snapshot.requests, me, 'outgoing') : [];
  const incomingTasks = snapshot ? openFor(snapshot.handoffs, me, 'incoming') : [];
  const outgoingTasks = snapshot ? openFor(snapshot.handoffs, me, 'outgoing') : [];
  const activeLocks = board?.overview?.activeLocks || [];
  const worktrees = board?.overview?.worktrees || [];
  const orphanWorktrees = worktrees.filter((item) => item.orphan);
  const detailOf = (id: string) => board?.overview?.sessions.find((item) => item.sessionId === id);
  const sessionNameOf = (id: string) => {
    if (!id) return '未知会话';
    if (id === me) return '本会话';
    return sessions.find((item) => item.sessionId === id)?.title || id;
  };
  const feedStatus = feed?.status || 'idle';

  return (
    <div className="overview-panel" data-testid="workspace-overview">
      <PanelHeader
        compact
        headingAs="div"
        title={<span className="overview-count">{loading ? '读取中…' : `${sessions.length} 个会话`}</span>}
        meta={
          <StatusPill
            size="sm"
            mono
            dot
            pulse={feedStatus === 'live'}
            tone={feedPillTone(feedStatus)}
            className={`overview-feed is-${feedStatus}`}
            title={`事件流状态：${feedStatus} · 游标 ${feed?.cursor || 0}`}
            data-testid="overview-feed"
          >
            {connectionLabel(feedStatus, feed?.cursor || 0, feed?.attempts || 0)}
          </StatusPill>
        }
        actions={
          <span className="overview-bar-actions">
            {feed && feed.status !== 'live' && feed.status !== 'idle' && (
              <ActionButton size="xs" variant="secondary" label="重连" disabled={busy} onClick={() => feedRef.current?.retry()} />
            )}
            <ActionButton
              size="xs"
              variant="ghost"
              label="刷新"
              disabled={loading}
              onClick={() => {
                setEpoch((value) => value + 1);
                setDelegationEpoch((value) => value + 1);
              }}
            />
          </span>
        }
      />
      {feed?.lastError && <p className="overview-line is-warn" role="status">{feed.lastError}</p>}
      {error && <p className="overview-error" role="alert">看板读取失败：{error}</p>}
      {actionError && <p className="overview-error" role="alert">协调失败：{actionError}</p>}
      {!error && alerts.length > 0 && (
        <section className="overview-alerts" role="alert" data-testid="overview-alerts">
          <h4>协作异常告警（{alerts.length}）</h4>
          <ul>
            {alerts.map((alert, idx) => (
              <li key={`${alert.kind}-${alert.sessionIds.join('-')}-${idx}`}
                className={alert.kind === 'DEADLOCK' ? 'is-deadlock' : 'is-stalled'}>
                <div className="overview-alert-head">
                  <StatusPill size="sm" tone={alert.kind === 'DEADLOCK' ? 'danger' : 'warn'}>
                    {alertKindLabel(alert.kind)}
                  </StatusPill>
                  <span className="overview-alert-chain">
                    {alert.sessionIds.map((id) => sessionNameOf(id)).join(alert.kind === 'DEADLOCK' ? ' ↔ ' : ' → ')}
                  </span>
                </div>
                {alert.summary && <p className="overview-alert-summary">{alert.summary}</p>}
              </li>
            ))}
          </ul>
        </section>
      )}
      <DelegationWatchdogSection
        workspace={workspace}
        sessionId={sessionId}
        refreshToken={delegationEpoch}
        availableSessions={sessions}
        onJumpSession={(targetId) => void useStore.getState().activate(targetId)}
        onChanged={() => setEpoch((value) => value + 1)}
      />
      <E2eReportPanel
        sessionId={sessionId}
        refreshToken={epoch + delegationEpoch}
      />
      {!error && (
        <section className="overview-coord-block" data-testid="overview-locks">
          <h4>工作区写入锁</h4>
          {activeLocks.length === 0 ? (
            <p className="overview-line">当前目录空闲，可直接写入。</p>
          ) : (
            <ul className="overview-coord-list">
              {activeLocks.map((lock) => (
                <li key={lock.runId}>
                  <div className="overview-coord-copy">
                    <strong title={lock.sessionId}>{sessionNameOf(lock.sessionId) || lock.sessionTitle}</strong>
                    <span>{lock.mode === 'plan' ? '只读分析（可并行）' : '独占写锁（同目录其他写会话需隔离或排队）'}</span>
                  </div>
                </li>
              ))}
            </ul>
          )}
        </section>
      )}
      {!error && worktrees.length > 0 && (
        <section className="overview-coord-block" data-testid="overview-worktrees">
          <div className="overview-head">
            <h4>并行工作树分支（{worktrees.length}）</h4>
            {orphanWorktrees.length > 0 && (
              <ActionButton
                size="xs"
                variant="secondary"
                disabled={busy}
                label={`清理 ${orphanWorktrees.length} 个残留工作树`}
                onClick={() => void run(() => api.worktreePrune(true))}
              />
            )}
          </div>
          <ul className="overview-coord-list">
            {worktrees.map((wt) => (
              <li key={wt.id}>
                <div className="overview-coord-copy">
                  <code title={wt.path}>{wt.worktreeBranch || wt.id}</code>
                  <span>
                    {wt.orphan ? '残留工作树' : (wt.sessionTitle || wt.sessionId)}
                    {wt.changedFiles.length > 0 ? ` · ${wt.changedFiles.length} 个改动文件` : ' · 暂无改动'}
                  </span>
                </div>
                {wt.sessionId && wt.sessionId !== sessionId && (
                  <ActionButton size="xs" variant="secondary" label="跳转" onClick={() => void useStore.getState().activate(wt.sessionId)} />
                )}
              </li>
            ))}
          </ul>
        </section>
      )}
      {!error && !loading && sessions.length === 0 && (
        <div className="overview-empty">
          <EmptyState borderless title="还没有会话" description="这个目录下还没有会话记录。" />
        </div>
      )}
      <ul className="overview-sessions">
        {sessions.map((session) => {
          const detail = detailOf(session.sessionId);
          const isCurrent = session.sessionId === sessionId;
          return (
            <li key={session.sessionId} className={isCurrent ? 'is-current' : ''}>
              <div className="overview-head">
                <strong title={session.title || session.sessionId}>{session.title || session.sessionId}</strong>
                <span className="overview-tags">
                  <StatusPill size="sm" tone={sessionPillTone(session.status)}>{sessionStatusLabel(session.status)}</StatusPill>
                  {session.stalled && (
                    <StatusPill size="sm" tone="warn" title={session.lastActivityAt ? `最近活动：${session.lastActivityAt}` : '长时间无新活动'}>
                      疑似停滞
                    </StatusPill>
                  )}
                  {session.online && <StatusPill size="sm" tone="ok" dot>在线</StatusPill>}
                  {detail?.worktree && (
                    <StatusPill size="sm" mono tone="neutral" title={detail.worktreeBranch || '独立工作树'}>
                      {detail.worktreeBranch || '独立工作树'}
                    </StatusPill>
                  )}
                  {detail?.running && detail.runMode && (
                    <StatusPill size="sm" tone={detail.runMode === 'plan' ? 'neutral' : 'info'}>
                      {detail.runMode === 'plan' ? '只读' : '写入中'}
                    </StatusPill>
                  )}
                  {isCurrent && <StatusPill size="sm" tone="info">当前</StatusPill>}
                </span>
              </div>
              {detail && detail.runningCommands?.length > 0 && (
                <p className="overview-line">后台命令：{detail.runningCommands.map((item) => item.command).join('、')}</p>
              )}
              <div className="overview-actions">
                <ActionButton
                  size="xs"
                  variant="ghost"
                  aria-expanded={expanded === session.sessionId}
                  label={expanded === session.sessionId ? '收起' : '查看'}
                  onClick={() => setExpanded(expanded === session.sessionId ? '' : session.sessionId)}
                />
                {!isCurrent && (
                  <>
                    <ActionButton
                      size="xs"
                      variant="secondary"
                      label="请求协作"
                      disabled={busy}
                      onClick={() => { setTarget(session.sessionId); setHandoffTarget(''); }}
                    />
                    <ActionButton
                      size="xs"
                      variant="secondary"
                      label="请求交接"
                      disabled={busy}
                      onClick={() => { setHandoffTarget(session.sessionId); setTarget(''); }}
                    />
                  </>
                )}
              </div>
              {expanded === session.sessionId && (
                <p className="overview-line overview-path">{session.workspace || '未记录目录'}{session.archived ? '（已归档）' : ''}</p>
              )}
            </li>
          );
        })}
      </ul>
      {target && (
        <section
          className="overview-form"
          onKeyDown={(e) => {
            if (e.key !== 'Escape') return;
            e.stopPropagation();
            if (e.nativeEvent.isComposing || e.keyCode === 229) return;
            e.preventDefault();
            setTarget('');
          }}
        >
          <h4 title={target}>请求协作 · {sessionNameOf(target)}</h4>
          <input className="overview-input" aria-label="协作请求说明" value={reason} onChange={(event) => setReason(event.target.value)}
            placeholder="说明为什么需要对方配合" autoFocus />
          <div className="overview-form-actions">
            <ActionButton size="xs" variant="ghost" label="取消" onClick={() => setTarget('')} />
            <ActionButton
              size="xs"
              variant="primary"
              label="发送请求"
              disabled={busy || !reason.trim()}
              onClick={async () => {
                if (!sessionId) return;
                const sent = await run(() => api.coordinationRequest(sessionId, { toSessionId: target, reason: reason.trim() }));
                if (sent) { setTarget(''); setReason(''); }
              }}
            />
          </div>
        </section>
      )}
      {handoffTarget && (
        <section
          className="overview-form"
          onKeyDown={(e) => {
            if (e.key !== 'Escape') return;
            e.stopPropagation();
            if (e.nativeEvent.isComposing || e.keyCode === 229) return;
            e.preventDefault();
            setHandoffTarget('');
          }}
        >
          <h4 title={handoffTarget}>请求交接 · {sessionNameOf(handoffTarget)}</h4>
          <input className="overview-input" aria-label="交接任务标识" value={handoffTask} onChange={(event) => setHandoffTask(event.target.value)}
            placeholder="任务标识（可留空）" autoFocus />
          <input className="overview-input" aria-label="交接内容与现状" value={handoffSummary} onChange={(event) => setHandoffSummary(event.target.value)}
            placeholder="说明需要交接的任务内容与现状" />
          <div className="overview-form-actions">
            <ActionButton size="xs" variant="ghost" label="取消" onClick={() => setHandoffTarget('')} />
            <ActionButton
              size="xs"
              variant="primary"
              label="发送交接"
              disabled={busy || !handoffSummary.trim()}
              onClick={async () => {
                if (!sessionId) return;
                const sent = await run(() => api.coordinationHandoff(sessionId, {
                  toSessionId: handoffTarget, taskId: handoffTask.trim(), summary: handoffSummary.trim()
                }));
                if (sent) { setHandoffTarget(''); setHandoffTask(''); setHandoffSummary(''); }
              }}
            />
          </div>
        </section>
      )}
      {snapshot && (claims.length > 0 || incoming.length > 0 || outgoing.length > 0
        || incomingTasks.length > 0 || outgoingTasks.length > 0) && (
        <section className="overview-coord-sections">
          {claims.length > 0 && (
            <div className="overview-coord-block">
              <h4>文件与目录占用（{claims.length}）</h4>
              <ul className="overview-coord-list">
                {claims.map((claim) => (
                  <li key={claim.id}>
                    <div className="overview-coord-copy">
                      <code title={claim.path}>{claim.path}</code>
                      <span title={claim.sessionId}>{sessionNameOf(claim.sessionId)} · {claim.kind === 'DIRECTORY' ? '目录' : '文件'}</span>
                    </div>
                    {claim.sessionId === sessionId && (
                      <ActionButton size="xs" variant="secondary" label="释放" disabled={busy}
                        onClick={() => sessionId && void run(() => api.coordinationReleaseClaim(sessionId, claim.id))} />
                    )}
                  </li>
                ))}
              </ul>
            </div>
          )}
          {incoming.length > 0 && (
            <div className="overview-coord-block">
              <h4>待处理协作请求</h4>
              <ul className="overview-coord-list">
                {incoming.map((item) => (
                  <li key={item.id}>
                    <div className="overview-coord-copy">
                      <strong title={item.fromSessionId}>{sessionNameOf(item.fromSessionId)}</strong>
                      <span>{item.reason}</span>
                    </div>
                    <div className="overview-coord-btns">
                      <ActionButton size="xs" variant="primary" label="接受" disabled={busy}
                        onClick={() => sessionId && void run(() => api.coordinationResolveRequest(sessionId, item.id, 'accept'))} />
                      <ActionButton size="xs" variant="ghost" label="拒绝" disabled={busy}
                        onClick={() => sessionId && void run(() => api.coordinationResolveRequest(sessionId, item.id, 'decline'))} />
                    </div>
                  </li>
                ))}
              </ul>
            </div>
          )}
          {outgoing.length > 0 && (
            <div className="overview-coord-block">
              <h4>已发出、待回应</h4>
              <ul className="overview-coord-list">
                {outgoing.map((item) => (
                  <li key={item.id}>
                    <div className="overview-coord-copy">
                      <strong title={item.toSessionId}>{sessionNameOf(item.toSessionId)}</strong>
                      <span>{item.reason}（{requestStatusLabel(item.status)}）</span>
                    </div>
                    <ActionButton size="xs" variant="ghost" label="撤销" disabled={busy}
                      onClick={() => sessionId && void run(() => api.coordinationResolveRequest(sessionId, item.id, 'withdraw'))} />
                  </li>
                ))}
              </ul>
            </div>
          )}
          {incomingTasks.length > 0 && (
            <div className="overview-coord-block">
              <h4>待交接任务</h4>
              <ul className="overview-coord-list">
                {incomingTasks.map((item) => (
                  <li key={item.id}>
                    <div className="overview-coord-copy">
                      <strong title={item.fromSessionId}>{sessionNameOf(item.fromSessionId)}</strong>
                      <span>{item.summary}（{handoffStatusLabel(item.status)}）</span>
                    </div>
                    <div className="overview-coord-btns">
                      <ActionButton size="xs" variant="primary" label="接受" disabled={busy}
                        onClick={() => sessionId && void run(() => api.coordinationResolveHandoff(sessionId, item.id, 'accept'))} />
                      <ActionButton size="xs" variant="ghost" label="拒绝" disabled={busy}
                        onClick={() => sessionId && void run(() => api.coordinationResolveHandoff(sessionId, item.id, 'decline'))} />
                    </div>
                  </li>
                ))}
              </ul>
            </div>
          )}
          {outgoingTasks.length > 0 && (
            <div className="overview-coord-block">
              <h4>已请求的交接</h4>
              <ul className="overview-coord-list">
                {outgoingTasks.map((item) => (
                  <li key={item.id}>
                    <div className="overview-coord-copy">
                      <strong title={item.toSessionId}>{sessionNameOf(item.toSessionId)}</strong>
                      <span>{item.summary}（{handoffStatusLabel(item.status)}）</span>
                    </div>
                  </li>
                ))}
              </ul>
            </div>
          )}
        </section>
      )}
    </div>
  );
}
