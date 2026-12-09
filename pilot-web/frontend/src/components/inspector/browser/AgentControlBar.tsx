import { useState } from 'react';
import { useStore } from '../../../store.js';
import { api } from '../../../api.js';
import { HANDOFF_KIND_LABELS } from '../../../lib/browser-mirror.js';
import { ActionButton } from '../../ui/ActionButton.js';
import { StatusPill } from '../../ui/StatusPill.js';
import { ACTION_TEXT } from './shared.js';

export function AgentControlBar() {
  const sessionId = useStore((state) => state.sessionId);
  const mirror = useStore((state) => state.ui.mirror);
  const [toggling, setToggling] = useState(false);
  const [stopping, setStopping] = useState(false);

  const lanes = mirror.lanes || [];
  if (!mirror.agentControlled && !mirror.paused && lanes.length <= 1) {
    return null;
  }

  const lastAction = mirror.lastAction;
  const actionLabel = lastAction?.action ? ACTION_TEXT[lastAction.action] || lastAction.action : '';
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

  const summaryDetail = mirror.controlStatus
    || (lastAction ? [actionLabel, lastAction.summary].filter(Boolean).join(' · ') : '');
  const barTone = mirror.paused ? 'is-paused' : mirror.agentControlled ? 'is-controlled' : 'is-lanes';

  return (
    <div className={`browser-agent-bar ${barTone}`} role="status">
      <div className="browser-agent-status">
        <span
          className={`browser-control-dot${mirror.agentControlled && !mirror.paused ? ' is-pulsing' : ''}`}
          aria-hidden="true"
        />
        <span className="browser-agent-title">
          {mirror.paused
            ? '已接管（暂停自动化）'
            : mirror.agentControlled
              ? '智能体控制中'
              : `执行泳道 (${lanes.length})`}
        </span>
        {summaryDetail && (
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
            {stopping ? '正在停止…' : '停止控制'}
          </ActionButton>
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

  return (
    <div className="browser-handoff-banner" role="alert">
      <div className="browser-handoff-banner-head">
        <StatusPill tone="warn" size="sm" className="browser-handoff-kind">{label}</StatusPill>
        {active.url && <span className="browser-handoff-url mono" title={active.url}>{active.url}</span>}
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
            try {
              await cancelHandoff(active.browserSessionId, '用户在浏览器面板取消接管');
            } finally {
              setBusy(false);
            }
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
            try {
              await resumeHandoff(active.browserSessionId, note);
              setNote('');
            } finally {
              setBusy(false);
            }
          }}
        >
          {busy ? '恢复中…' : '我已完成，交回智能体'}
        </ActionButton>
      </div>
    </div>
  );
}
