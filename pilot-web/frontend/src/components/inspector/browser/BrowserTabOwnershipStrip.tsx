import { useState } from 'react';
import { apiFetch } from '../../../api.js';
import { humanizeError } from '../../../lib/errors.js';
import { Icon } from '../../Icon.jsx';
import { ActionButton } from '../../ui/ActionButton.js';
import { IconActionButton } from '../../ui/IconActionButton.js';
import { StatusPill } from '../../ui/StatusPill.js';
import { formatBrowserTabLabel } from './shared.js';
import './BrowserTabOwnershipStrip.css';

type OwnershipTab = {
  id: string;
  title?: string;
  url?: string;
  active?: boolean;
  openedBy?: string;
  agentId?: string;
  lane?: string;
  profileId?: string;
  background?: boolean;
  busy?: boolean;
};

type BrowserTabOwnershipStripProps = {
  sessionId: string | null;
  tabs: ReadonlyArray<OwnershipTab>;
  activeTabId?: string;
  onSelectTab: (tabId: string) => void;
  onStopTab?: (tabId: string, lane?: string) => void;
  onCloseTab?: (tabId: string) => void;
  onNewTab?: () => void;
};

type OwnershipBadge = {
  kind: 'user' | 'agent' | 'subagent';
  label: string;
  tone: 'neutral' | 'ok' | 'info';
};

function resolveOwnership(rawOpenedBy?: string, agentId?: string): OwnershipBadge {
  const normalized = String(rawOpenedBy || '').trim().toLowerCase();
  if (normalized === 'subagent') {
    return { kind: 'subagent', label: '子代理', tone: 'info' };
  }
  if (normalized === 'agent') {
    return { kind: 'agent', label: 'Agent', tone: 'ok' };
  }
  if (normalized === 'user') {
    return { kind: 'user', label: '用户', tone: 'neutral' };
  }
  if (agentId && agentId.trim()) {
    return { kind: 'subagent', label: '子代理', tone: 'info' };
  }
  return { kind: 'user', label: '用户', tone: 'neutral' };
}

function buildStopEndpoint(sessionId: string, tab: OwnershipTab): { url: string; body?: string } {
  const base = `/api/sessions/${encodeURIComponent(sessionId)}/browser`;
  const lane = String(tab.lane || '').trim();
  const tabId = String(tab.id || '').trim();
  if (!tabId && lane) {
    return { url: `${base}/lanes/${encodeURIComponent(lane)}/stop` };
  }
  const hasDedicatedLane = Boolean(lane && lane.includes('::browser::'));
  return {
    url: `${base}/tabs/${encodeURIComponent(tabId)}/stop`,
    body: JSON.stringify(hasDedicatedLane ? { browserSessionId: lane } : {})
  };
}

function tabTooltip(label: string, tab: OwnershipTab, ownerLabel: string): string {
  const parts = [label, `来源：${ownerLabel}`];
  if (tab.agentId) parts.push(`代理：${tab.agentId}`);
  if (tab.profileId) parts.push(`档案：${tab.profileId}`);
  if (tab.url && tab.url !== 'about:blank') parts.push(tab.url);
  return parts.join(' · ');
}

export function BrowserTabOwnershipStrip(props: BrowserTabOwnershipStripProps) {
  const {
    sessionId,
    tabs,
    activeTabId,
    onSelectTab,
    onStopTab,
    onCloseTab,
    onNewTab
  } = props;
  const [stoppingTabs, setStoppingTabs] = useState<Record<string, boolean>>({});
  const [stopError, setStopError] = useState('');

  const backgroundBusyCount = tabs.filter((tab) => {
    const isActive = Boolean(activeTabId ? tab.id === activeTabId : tab.active);
    const owner = resolveOwnership(tab.openedBy, tab.agentId);
    return Boolean(tab.busy) && (Boolean(tab.background) || !isActive) && owner.kind !== 'user';
  }).length;

  async function handleStop(tab: OwnershipTab) {
    if (stoppingTabs[tab.id]) return;
    setStopError('');
    setStoppingTabs((prev) => ({ ...prev, [tab.id]: true }));
    try {
      if (sessionId) {
        const req = buildStopEndpoint(sessionId, tab);
        const init: RequestInit = req.body
          ? { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: req.body }
          : { method: 'POST' };
        const res = await apiFetch(req.url, init);
        if (!res.ok) {
          throw new Error(`停止标签失败（HTTP ${res.status}）`);
        }
      }
      onStopTab?.(tab.id, tab.lane);
    } catch (failure) {
      setStopError(humanizeError(failure, { fallback: '停止该标签操作失败，请重试' }).message);
    } finally {
      setStoppingTabs((prev) => {
        const next = { ...prev };
        delete next[tab.id];
        return next;
      });
    }
  }

  return (
    <div className="browser-ownership-strip" role="region" aria-label="浏览器并行标签所有权栏">
      <div className="browser-ownership-list" role="tablist" aria-label="并行浏览器标签页">
        {tabs.length > 0
          ? tabs.map((tab) => {
            const isActive = Boolean(activeTabId ? tab.id === activeTabId : tab.active);
            const owner = resolveOwnership(tab.openedBy, tab.agentId);
            const isAgentTab = owner.kind !== 'user';
            const isBackgroundBusy = Boolean(tab.busy) && (Boolean(tab.background) || !isActive);
            const canWatch = !isActive && (Boolean(tab.background) || isAgentTab);
            const canStop = isAgentTab || Boolean(tab.busy) || Boolean(tab.lane);
            const isStopping = Boolean(stoppingTabs[tab.id]);
            const label = formatBrowserTabLabel({ title: tab.title ?? '', url: tab.url ?? '' });
            const tip = tabTooltip(label, tab, owner.label);
            const itemClasses = [
              'browser-ownership-item',
              `is-owner-${owner.kind}`,
              isActive ? 'is-on' : '',
              isBackgroundBusy ? 'is-bg-busy' : ''
            ].filter(Boolean).join(' ');

            return (
              <div key={tab.id} className={itemClasses} data-owner={owner.kind} data-tab-id={tab.id}>
                <ActionButton
                  variant="ghost"
                  size="xs"
                  role="tab"
                  aria-selected={isActive}
                  className="browser-ownership-tab"
                  label={`${owner.label} ${label}`}
                  title={tip}
                  onClick={() => onSelectTab(tab.id)}
                >
                  {isBackgroundBusy && (
                    <span className="browser-ownership-pulse" aria-hidden="true" />
                  )}
                  <StatusPill
                    tone={owner.tone}
                    size="sm"
                    className="browser-ownership-badge"
                  >
                    {owner.label}
                  </StatusPill>
                  {tab.agentId && (
                    <span className="browser-ownership-agent mono" title={`代理 ${tab.agentId}`}>
                      {tab.agentId}
                    </span>
                  )}
                  {tab.profileId && (
                    <StatusPill
                      tone="neutral"
                      size="sm"
                      mono
                      className="browser-ownership-profile"
                      title={`档案 ${tab.profileId}`}
                    >
                      {tab.profileId}
                    </StatusPill>
                  )}
                  <span className="browser-ownership-title">{label}</span>
                </ActionButton>
                {canWatch && (
                  <ActionButton
                    variant="ghost"
                    size="xs"
                    className="browser-ownership-watch"
                    label={`切到前台旁观 ${label}`}
                    title="切到前台旁观此后台标签"
                    onClick={() => onSelectTab(tab.id)}
                  >
                    切到前台旁观
                  </ActionButton>
                )}
                {canStop && (
                  <ActionButton
                    variant="danger"
                    size="xs"
                    className="browser-ownership-stop"
                    label={`停止 ${label}`}
                    title="仅停止此标签或子代理，不影响其他并行标签"
                    disabled={isStopping || (!sessionId && !onStopTab)}
                    onClick={() => { void handleStop(tab); }}
                  >
                    {isStopping ? '停止中…' : '停止'}
                  </ActionButton>
                )}
                {onCloseTab && tabs.length > 1 && (
                  <IconActionButton
                    size="xs"
                    variant="ghost"
                    className="browser-ownership-close"
                    label={`关闭 ${label}`}
                    title="关闭标签"
                    onClick={() => onCloseTab(tab.id)}
                    icon={<Icon name="close" />}
                  />
                )}
              </div>
            );
          })
          : <span className="browser-ownership-empty">暂无标签页</span>}
      </div>
      <div className="browser-ownership-meta">
        {backgroundBusyCount > 0 && (
          <StatusPill
            tone="info"
            size="sm"
            pulse
            className="browser-ownership-bg-status"
            title="智能体正在后台标签独立运行，不会抢占你的前台焦点"
          >
            {`后台执行 ${backgroundBusyCount}`}
          </StatusPill>
        )}
        {stopError && (
          <span className="browser-ownership-error" role="status" title={stopError}>
            {stopError}
          </span>
        )}
        {onNewTab && (
          <IconActionButton
            size="xs"
            variant="ghost"
            className="browser-ownership-new"
            label="新建标签页"
            title="新建标签页"
            onClick={onNewTab}
            icon={<Icon name="plus" />}
          />
        )}
      </div>
    </div>
  );
}
