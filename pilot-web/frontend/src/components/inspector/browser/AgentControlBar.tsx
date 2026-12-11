import { useState } from 'react';
import { useStore } from '../../../store.js';
import { api } from '../../../api.js';
import { humanizeError } from '../../../lib/errors.js';
import { HANDOFF_KIND_LABELS } from '../../../lib/browser-mirror.js';
import { ActionButton } from '../../ui/ActionButton.js';
import { StatusPill } from '../../ui/StatusPill.js';
import { ACTION_TEXT } from './shared.js';

export function AgentControlBar({
  floating = false,
  avoidBottom = false,
  nudged = false
}: {
  floating?: boolean;
  avoidBottom?: boolean;
  nudged?: boolean;
} = {}) {
  const sessionId = useStore((state) => state.sessionId);
  const mirror = useStore((state) => state.ui.mirror);
  const [toggling, setToggling] = useState(false);
  const [stopping, setStopping] = useState(false);

  const lanes = mirror.lanes || [];
  if (!mirror.agentControlled && !mirror.paused && lanes.length <= 1) {
    return null;
  }

  const lastAction = mirror.lastAction;
  const rawActionKind = lastAction?.action || lastAction?.kind || '';
  const actionLabel = rawActionKind ? ACTION_TEXT[rawActionKind] || rawActionKind : '';
  const actionSummary = (lastAction?.summary || lastAction?.status || '').trim();
  const activeLane = mirror.activeLane || sessionId || '';

  async function togglePause() {
    if (!sessionId || toggling) return;
    const fallback = mirror.paused ? '交回控制权失败，请重试' : '人工接管失败，请重试';
    setToggling(true);
    try {
      const res = await api.browserToggle(sessionId, Boolean(mirror.paused));
      if (!res.ok) {
        useStore.getState().showNotice(fallback);
        return;
      }
      await useStore.getState().loadBrowserStatus();
    } catch (failure) {
      useStore.getState().showNotice(humanizeError(failure, { fallback }).message);
    } finally {
      setToggling(false);
    }
  }

  async function stopControl() {
    if (!sessionId || stopping) return;
    setStopping(true);
    try {
      await useStore.getState().stopBrowserControl(activeLane);
    } catch (failure) {
      useStore.getState().showNotice(humanizeError(failure, { fallback: '停止浏览器控制失败，请重试' }).message);
    } finally {
      setStopping(false);
    }
  }

  async function selectLane(browserSessionId: string) {
    try {
      await useStore.getState().selectBrowserLane(browserSessionId);
    } catch (failure) {
      useStore.getState().showNotice(humanizeError(failure, { fallback: '切换浏览器泳道失败，请重试' }).message);
    }
  }

  const cleanControlStatus = (mirror.controlStatus || '').trim();
  const fallbackActionDetail = actionSummary && actionLabel && actionSummary.startsWith(actionLabel)
    ? actionSummary
    : [actionLabel, actionSummary].filter(Boolean).join(' · ');
  const summaryDetail = cleanControlStatus || (lastAction ? fallbackActionDetail : '');
  const childLaneCount = lanes.filter((lane) => Boolean(lane.agentId)).length;
  let barTone = 'is-lanes';
  if (mirror.paused) barTone = 'is-paused';
  else if (mirror.agentControlled) barTone = 'is-controlled';
  let statusTitle = childLaneCount > 1 ? `并行子代理 (${childLaneCount})` : `执行泳道 (${lanes.length})`;
  if (mirror.paused) statusTitle = floating ? '已接管 · 可直接操作页面' : '已接管（暂停自动化）';
  else if (mirror.agentControlled) {
    if (floating) statusTitle = childLaneCount > 1 ? `Pilot 并行控制 (${childLaneCount})` : 'Pilot 正在控制';
    else statusTitle = childLaneCount > 1 ? `并行子代理控制中 (${childLaneCount})` : '智能体控制中';
  }

  const barClasses = [
    'browser-agent-bar',
    barTone,
    floating ? 'is-floating' : '',
    floating && avoidBottom ? 'is-top' : '',
    floating && nudged ? 'is-nudged' : ''
  ].filter(Boolean).join(' ');

  return (
    <div className={barClasses} role="status">
      <div className="browser-agent-status">
        <span
          className={`browser-control-dot${mirror.agentControlled && !mirror.paused ? ' is-pulsing' : ''}`}
          aria-hidden="true"
        />
        <span className="browser-agent-title">
          {statusTitle}
        </span>
        {summaryDetail && mirror.agentControlled && !mirror.paused && (
          <span className="browser-action-badge" title={summaryDetail}>
            {`· ${summaryDetail}`}
          </span>
        )}
      </div>
      {lanes.length > 1 && (
        <div className="browser-lanes" role="tablist" aria-label="浏览器执行泳道">
          {lanes.map((lane) => {
            const isSelected = lane.browserSessionId === activeLane;
            const label = lane.label || (lane.agentId ? lane.agentId : '主会话');
            return (
              <ActionButton
                key={lane.browserSessionId}
                variant="ghost"
                size="xs"
                role="tab"
                aria-selected={isSelected}
                className={`browser-lane-pill${isSelected ? ' is-on' : ''}`}
                title={lane.agentId ? `子代理 ${lane.agentId}` : '主会话浏览器'}
                onClick={() => { void selectLane(lane.browserSessionId); }}
              >
                {label}
              </ActionButton>
            );
          })}
        </div>
      )}
      <div className="browser-agent-actions">
        {mirror.agentControlled && (
          <>
            <ActionButton
              variant="secondary"
              size="xs"
              className="browser-ctrl-btn browser-takeover-btn"
              disabled={!sessionId || toggling}
              onClick={togglePause}
            >
              {toggling ? '接管中…' : '接管'}
            </ActionButton>
            <ActionButton
              variant="danger"
              size="xs"
              className="browser-stop-btn"
              disabled={!sessionId || stopping}
              onClick={stopControl}
            >
              {stopping ? '正在停止…' : '停止控制'}
            </ActionButton>
          </>
        )}
        {(mirror.paused || !mirror.agentControlled) && (
          <ActionButton
            variant={mirror.paused ? 'primary' : 'secondary'}
            size="xs"
            className={`browser-ctrl-btn${mirror.paused ? ' is-primary' : ''}`}
            disabled={!sessionId || toggling}
            onClick={togglePause}
          >
            {mirror.paused ? '交回控制权' : '人工接管'}
          </ActionButton>
        )}
      </div>
    </div>
  );
}

export function HandoffBanner() {
  const handoffs = useStore((state) => state.ui.mirror.handoffs);
  const resumeHandoff = useStore((state) => state.resumeBrowserHandoff);
  const cancelHandoff = useStore((state) => state.cancelBrowserHandoff);
  const [note, setNote] = useState('');
  const [busy, setBusy] = useState(false);

  if (!handoffs || !handoffs.length) return null;
  const active = handoffs[0];
  const label = HANDOFF_KIND_LABELS[active.kind] || '请求接管';

  async function submitCancel() {
    if (busy) return;
    setBusy(true);
    try {
      await cancelHandoff(active.browserSessionId, '用户在浏览器面板取消接管');
    } catch (failure) {
      useStore.getState().showNotice(humanizeError(failure, { fallback: '取消浏览器接管失败，请重试' }).message);
    } finally {
      setBusy(false);
    }
  }

  async function submitResume() {
    if (busy) return;
    setBusy(true);
    try {
      const ok = await resumeHandoff(active.browserSessionId, note);
      if (ok !== false) setNote('');
    } catch (failure) {
      useStore.getState().showNotice(humanizeError(failure, { fallback: '交回浏览器控制权失败，请重试' }).message);
    } finally {
      setBusy(false);
    }
  }

  return (
    <div className="browser-handoff-banner" role="alert">
      <div className="browser-handoff-banner-head">
        <StatusPill tone="warn" size="sm" className="browser-handoff-kind">{label}</StatusPill>
        {active.url && <span className="browser-handoff-url mono" title={active.url}>{active.url}</span>}
      </div>
      <p className="browser-handoff-reason">{active.reason}</p>
      <form
        className="browser-handoff-banner-controls"
        onSubmit={(event) => {
          event.preventDefault();
          void submitResume();
        }}
      >
        <input
          type="text"
          className="browser-handoff-note"
          aria-label="交回智能体备注"
          placeholder="可选备注给智能体…"
          value={note}
          disabled={busy}
          onChange={(event) => setNote(event.target.value)}
          onKeyDown={(event) => {
            if (event.key === 'Enter' && (event.nativeEvent.isComposing || event.keyCode === 229)) {
              event.preventDefault();
            }
          }}
        />
        <ActionButton
          type="button"
          variant="secondary"
          size="xs"
          className="browser-ctrl-btn"
          disabled={busy}
          onClick={() => { void submitCancel(); }}
        >
          取消
        </ActionButton>
        <ActionButton
          type="submit"
          variant="primary"
          size="xs"
          className="browser-ctrl-btn is-primary"
          disabled={busy}
        >
          {busy ? '恢复中…' : '我已完成，交回智能体'}
        </ActionButton>
      </form>
    </div>
  );
}
