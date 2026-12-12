import { Suspense, useCallback, useMemo, useState, type RefObject } from 'react';
import { createPortal } from 'react-dom';
import { useStore } from '../store.js';
import { lazyPreloadable } from '../lib/lazy-preload.js';
import type { VoiceApprovalCandidate } from '../lib/voice-conversation.js';
import { IconActionButton } from './ui/IconActionButton.js';

const LazyVoiceConversationOverlay = lazyPreloadable(
  () => import('./VoiceConversationOverlay.js').then((m) => ({ default: m.VoiceConversationOverlay })),
  { idle: true }
);

function VoiceWaveIcon() {
  return (
    <svg className="ui-icon voice-call-icon" viewBox="0 0 16 16" fill="none" stroke="currentColor" strokeWidth="1.5" strokeLinecap="round" aria-hidden="true">
      <path d="M2.5 6.5v3M5.2 4v8M8 2.5v11M10.8 4.5v7M13.5 6.5v3" />
    </svg>
  );
}

/** 与 Store 联动的双向语音通话入口：渲染工具栏触发按钮或受控浮条，激活后懒加载可打断通话浮条。 */
export function VoiceConversationDock({
  disabled = false,
  feedbackRef,
  callActive: controlledActive,
  onActiveChange,
  hideTrigger = false
}: {
  disabled?: boolean;
  feedbackRef?: RefObject<HTMLDivElement | null>;
  callActive?: boolean;
  onActiveChange?: (next: boolean) => void;
  hideTrigger?: boolean;
}) {
  const [internalActive, setInternalActive] = useState(false);
  const active = controlledActive ?? internalActive;
  const setActive = (next: boolean | ((prev: boolean) => boolean)) => {
    const resolved = typeof next === 'function' ? next(active) : next;
    if (controlledActive === undefined) setInternalActive(resolved);
    onActiveChange?.(resolved);
  };
  const running = useStore((state) => state.running);
  const pendingApprovals = useStore((state) => state.pendingApprovals);

  const pendingApproval = useMemo<VoiceApprovalCandidate | null>(() => {
    const entries = Object.entries(pendingApprovals || {});
    if (entries.length === 0) return null;
    const [callId, item] = entries[0];
    if (!item) return null;
    const raw = item as unknown as Record<string, unknown>;
    return {
      callId,
      toolName: String(raw.name || ''),
      argsSummary: String(raw.args || ''),
      structuredArgs: (raw.structuredArgs as Record<string, unknown> | null) ?? null,
      safetyTier: typeof raw.safetyTier === 'string' ? raw.safetyTier : undefined,
      reversibilityNote: typeof raw.reversibilityNote === 'string' ? raw.reversibilityNote : undefined
    };
  }, [pendingApprovals]);

  const getProgressSummary = useCallback(() => {
    const state = useStore.getState();
    const pendingCount = Object.keys(state.pendingApprovals || {}).length;
    if (pendingCount > 0) return `当前有 ${pendingCount} 项待审批操作，请查看确认。`;
    const activeCmd = (state.commandTasks || []).find((task) => task.status === 'running');
    if (activeCmd) return `正在执行命令 ${activeCmd.command?.slice(0, 40) || activeCmd.id}。`;
    const fileCount = (state.changedFiles || []).length;
    if (fileCount > 0) return `任务仍在执行中，目前已涉及 ${fileCount} 个文件改动。`;
    return '任务仍在执行中，请稍候。';
  }, []);

  const handleSendTask = useCallback((text: string) => {
    const clean = text.trim();
    if (!clean) return;
    void useStore.getState().submitInput(clean);
  }, []);

  const handleResolveApproval = useCallback((callId: string, approved: boolean, reason?: string) => {
    void useStore.getState().resolveApproval(callId, approved, undefined, reason);
  }, []);

  const portalTarget = feedbackRef?.current || (typeof document !== 'undefined' ? document.body : null);
  return (
    <>
      {!hideTrigger && (
        <IconActionButton
          className={`composer-icon voice-call-trigger${active ? ' is-active' : ''}`}
          variant={active ? 'primary' : 'ghost'}
          size="sm"
          active={active}
          disabled={disabled}
          label={active ? '结束双向语音通话' : '开启双向语音通话'}
          title={active ? '点击结束双向语音通话' : '双向语音通话：可打断播报、定时汇报进度、口头审批低危操作（高危/支付/删除仍须点屏确认）'}
          icon={<VoiceWaveIcon />}
          onClick={() => setActive((prev) => !prev)}
        />
      )}
      {active && portalTarget && createPortal(
        <Suspense fallback={null}>
          <LazyVoiceConversationOverlay
            active={active}
            onClose={() => setActive(false)}
            isAgentRunning={running}
            pendingApproval={pendingApproval}
            getProgressSummary={getProgressSummary}
            onSendTask={handleSendTask}
            onResolveApproval={handleResolveApproval}
          />
        </Suspense>,
        portalTarget
      )}
    </>
  );
}
