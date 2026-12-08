import { useState } from 'react';
import { useStore } from '../../../store.js';
import { api } from '../../../api.js';
import { HANDOFF_KIND_LABELS } from '../../../lib/browser-mirror.js';
import { ActionButton } from '../../ui/ActionButton.js';
import { StatusPill } from '../../ui/StatusPill.js';
import { ACTION_TEXT } from './shared.js';

export function AgentControlBar({
  viewMode,
  onViewModeChange
}: {
  viewMode: 'stage' | 'evidence';
  onViewModeChange: (mode: 'stage' | 'evidence') => void;
}) {
  const sessionId = useStore((state) => state.sessionId);
  const mirror = useStore((state) => state.ui.mirror);
  const [toggling, setToggling] = useState(false);
  const [stopping, setStopping] = useState(false);
  const lastAction = mirror.lastAction;
  const actionLabel = lastAction?.action ? ACTION_TEXT[lastAction.action] || lastAction.action : '';
  const lanes = mirror.lanes || [];
  const activeLane = mirror.activeLane || sessionId || '';

  async function togglePause() {
    if (!sessionId || toggling) return;
    setToggling(true);
    try {
      await api.browserToggle(sessionId, Boolean(mirror.paused));
      await useStore.getState().loadBrowserStatus();
    } finally {
      setToggling(false);
    }
  }

  async function stopControl() {
    if (!sessionId || stopping) return;
    setStopping(true);
    try {
      await useStore.getState().stopBrowserControl(activeLane);
    } finally {
      setStopping(false);
    }
  }

  const pillTone = mirror.paused ? 'warn' : mirror.agentControlled ? 'info' : 'neutral';
  const pillClass = `browser-pause-pill${mirror.paused ? ' is-paused' : mirror.agentControlled ? ' is-controlled' : ''}`;

  return (
    <div className="browser-agent-bar">
      <div className="browser-agent-status">
        <StatusPill tone={pillTone} className={pillClass}>
          {mirror.paused
            ? '已接管（暂停自动化）'
            : mirror.agentControlled
              ? `控制中${mirror.controlStatus ? ` · ${mirror.controlStatus.slice(0, 28)}` : ''}`
              : '实时受控'}
        </StatusPill>
        {lastAction && (
          <span className="browser-action-badge" title={lastAction.summary || actionLabel}>
            <strong>{actionLabel}</strong>
            {lastAction.summary ? ` · ${lastAction.summary.slice(0, 42)}` : ''}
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
                onClick={() => useStore.getState().selectBrowserLane(lane.browserSessionId)}
              >
                {label}
              </ActionButton>
            );
          })}
        </div>
      )}
      <div className="browser-agent-actions">
        {mirror.agentControlled && (
          <ActionButton
            variant="danger"
            size="xs"
            className="browser-stop-btn"
            disabled={!sessionId || stopping}
            onClick={stopControl}
          >
            {stopping ? '正在停止…' : '停止控制 (Stop)'}
          </ActionButton>
        )}
        {(!mirror.agentControlled || mirror.paused) && (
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
        <div className="browser-view-switch" role="tablist" aria-label="视图切换">
          <ActionButton
            variant="ghost"
            size="xs"
            role="tab"
            aria-selected={viewMode === 'stage'}
            className={`browser-view-tab${viewMode === 'stage' ? ' is-on' : ''}`}
            onClick={() => onViewModeChange('stage')}
          >
            实时画面
          </ActionButton>
          <ActionButton
            variant="ghost"
            size="xs"
            role="tab"
            aria-selected={viewMode === 'evidence'}
            className={`browser-view-tab${viewMode === 'evidence' ? ' is-on' : ''}`}
            onClick={() => onViewModeChange('evidence')}
          >
            {`证据${mirror.evidenceCount > 0 ? ` (${mirror.evidenceCount})` : ''}`}
          </ActionButton>
        </div>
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

  return (
    <div className="browser-handoff-banner" role="alert">
      <div className="browser-handoff-banner-head">
        <StatusPill tone="warn" className="browser-handoff-kind">{label}</StatusPill>
        {active.url && <span className="browser-handoff-url mono">{active.url}</span>}
      </div>
      <p className="browser-handoff-reason">{active.reason}</p>
      <div className="browser-handoff-banner-controls">
        <input
          type="text"
          className="browser-handoff-note"
          aria-label="交回智能体备注"
          placeholder="可选备注给智能体…"
          value={note}
          disabled={busy}
          onChange={(event) => setNote(event.target.value)}
        />
        <ActionButton
          variant="secondary"
          size="xs"
          className="browser-ctrl-btn"
          disabled={busy}
          onClick={async () => {
            setBusy(true);
            await cancelHandoff(active.browserSessionId, '用户在浏览器面板取消接管');
            setBusy(false);
          }}
        >
          取消
        </ActionButton>
        <ActionButton
          variant="primary"
          size="xs"
          className="browser-ctrl-btn is-primary"
          disabled={busy}
          onClick={async () => {
            setBusy(true);
            await resumeHandoff(active.browserSessionId, note);
            setNote('');
            setBusy(false);
          }}
        >
          {busy ? '恢复中…' : '我已完成，交回智能体'}
        </ActionButton>
      </div>
    </div>
  );
}
