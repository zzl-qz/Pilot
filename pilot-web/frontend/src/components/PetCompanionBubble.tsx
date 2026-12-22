// 已遵守 Clean Code 规范版本：v1.0
import { useState } from 'react';
import { useStore } from '../store.js';
import { navigateToDiff } from '../lib/navigation.js';
import type { PetMood, PetPreferences, PetView } from '../lib/pet-companion.js';
import { Icon } from './Icon.jsx';
import { ActionButton } from './ui/ActionButton.js';
import { IconActionButton } from './ui/IconActionButton.js';
import { StatusPill, type StatusPillTone } from './ui/StatusPill.js';
import { PetDoroWorkbench } from './PetDoroWorkbench.js';

export interface PetBubbleCallbacks {
  readonly onPat: () => void;
  readonly onMinimize: () => void;
  readonly onClose: () => void;
  readonly onToggleAutoPeek: () => void;
  readonly onResetPosition: () => void;
  readonly onOpenSettings: () => void;
}

export interface PetCompanionBubbleProps {
  readonly view: PetView;
  readonly pillTone: StatusPillTone;
  readonly displayLine: string;
  readonly bubbleBelow: boolean;
  readonly bubbleAlignLeft: boolean;
  readonly elapsedLabel: string;
  readonly planDone: number;
  readonly planTotal: number;
  readonly prefs: PetPreferences;
  readonly canResetPosition: boolean;
  readonly callbacks: PetBubbleCallbacks;
}

function focusComposer(): void {
  const selector = '#input-flow[contenteditable="true"], #input-flow textarea, #input-flow [contenteditable="true"]';
  const target = document.querySelector<HTMLElement>(selector) || document.getElementById('input-flow');
  if (!target) return;
  target.focus();
  target.scrollIntoView?.({ block: 'nearest', behavior: 'smooth' });
}

function startNewTaskFromPet(): void {
  useStore.getState().startNewSession();
  requestAnimationFrame(() => useStore.getState().composerApi?.focus());
}

function openChangesInspector(): void {
  void navigateToDiff();
}

function findOtherPendingSessionId(state: ReturnType<typeof useStore.getState>): string | null {
  const mine = state.sessionId;
  const approval = (state.globalPendingApprovals || []).find((item) => item.sessionId && item.sessionId !== mine);
  if (approval?.sessionId) return approval.sessionId;
  const question = (state.globalPendingQuestions || []).find((item) => item.sessionId && item.sessionId !== mine);
  return question?.sessionId ?? null;
}

function PetApprovalButtons({ callId, name }: { readonly callId: string; readonly name: string }) {
  const resolveApproval = useStore((state) => state.resolveApproval);
  return (
    <div className="pet-actions">
      <ActionButton size="xs" variant="secondary" label="拒绝"
        onClick={() => void resolveApproval(callId, false)} />
      <ActionButton size="xs" variant="primary" label={`批准 ${name}`} title={name}
        onClick={() => void resolveApproval(callId, true)} />
    </div>
  );
}

function PetWaitingActions() {
  const firstApproval = useStore((state) => Object.values(state.pendingApprovals || {})[0] ?? null);
  const otherSessionId = useStore(findOtherPendingSessionId);
  if (firstApproval) {
    return <PetApprovalButtons callId={firstApproval.callId} name={String(firstApproval.name || '')} />;
  }
  if (otherSessionId) {
    return (
      <div className="pet-actions">
        <ActionButton size="xs" variant="primary" label="切到待处理会话"
          onClick={() => void useStore.getState().activate(otherSessionId)} />
      </div>
    );
  }
  return (
    <div className="pet-actions">
      <ActionButton size="xs" variant="secondary" label="去回答" onClick={focusComposer} />
    </div>
  );
}

function PetRunningActions() {
  const cancelRun = useStore((state) => state.cancelRun);
  const pauseRun = useStore((state) => state.pauseRun);
  const cancelling = useStore((state) => state.cancelling);
  const pausing = useStore((state) => state.pausing);
  return (
    <div className="pet-actions">
      <ActionButton size="xs" variant="ghost" label={pausing ? '暂停中…' : '暂停'}
        disabled={pausing || cancelling} onClick={() => void pauseRun()} />
      <ActionButton size="xs" variant="secondary" label={cancelling ? '停止中…' : '停下'}
        disabled={cancelling} onClick={() => void cancelRun()} />
    </div>
  );
}

function useContinueRunner(): { readonly resuming: boolean; readonly runContinue: () => void } {
  const continueRun = useStore((state) => state.continueRun);
  const [resuming, setResuming] = useState(false);
  const runContinue = () => {
    if (resuming) return;
    setResuming(true);
    void continueRun().finally(() => setResuming(false));
  };
  return { resuming, runContinue };
}

function PetIdleActions() {
  const changedFiles = useStore((state) => state.changedFiles?.length ?? 0);
  const { resuming, runContinue } = useContinueRunner();
  return (
    <div className="pet-actions">
      <ActionButton size="xs" variant="ghost" label="新任务" onClick={startNewTaskFromPet} />
      <ActionButton size="xs" variant="ghost" label="去输入框" onClick={focusComposer} />
      {changedFiles > 0 && (
        <ActionButton size="xs" variant="ghost" label="看改动" onClick={openChangesInspector} />
      )}
      <ActionButton size="xs" variant="ghost" label={resuming ? '正在继续…' : '继续上次'}
        disabled={resuming} aria-busy={resuming || undefined} onClick={runContinue} />
    </div>
  );
}

function PetDoneOrErrorActions({ mood }: { readonly mood: 'done' | 'error' }) {
  const regenerate = useStore((state) => state.regenerate);
  if (mood === 'error') {
    return (
      <div className="pet-actions">
        <ActionButton size="xs" variant="primary" label="重来一次" onClick={() => void regenerate()} />
        <ActionButton size="xs" variant="ghost" label="去输入框" onClick={focusComposer} />
      </div>
    );
  }
  return (
    <div className="pet-actions">
      <ActionButton size="xs" variant="secondary" label="看改动" onClick={openChangesInspector} />
      <ActionButton size="xs" variant="ghost" label="新任务" onClick={startNewTaskFromPet} />
    </div>
  );
}

function PetActions({ mood }: { readonly mood: PetMood }) {
  if (mood === 'waiting') return <PetWaitingActions />;
  if (mood === 'working' || mood === 'thinking') return <PetRunningActions />;
  if (mood === 'error' || mood === 'done') return <PetDoneOrErrorActions mood={mood} />;
  return <PetIdleActions />;
}

function PetHeadControls({ patCount, callbacks }: {
  readonly patCount: number;
  readonly callbacks: PetBubbleCallbacks;
}) {
  return (
    <div className="pet-head-controls">
      <IconActionButton id="pet-pat-btn" className="pet-pat-btn" size="xs" variant="ghost"
        label={`摸摸 doro（已互动 ${patCount} 次）`} title={`摸摸头（已互动 ${patCount} 次）`}
        icon={<Icon name="heart" />} onClick={callbacks.onPat} />
      <ActionButton size="xs" variant="ghost" className="pet-bubble-hide" label="贴角"
        title="缩到右下角，只留 doro" onClick={callbacks.onMinimize} />
      <IconActionButton size="xs" variant="ghost" className="pet-bubble-hide" label="收起气泡"
        title="收起气泡（Esc）" icon={<Icon name="close" />} onClick={callbacks.onClose} />
    </div>
  );
}

function PetBubbleHead({ view, pillTone, elapsedLabel, patCount, callbacks }: {
  readonly view: PetView;
  readonly pillTone: StatusPillTone;
  readonly elapsedLabel: string;
  readonly patCount: number;
  readonly callbacks: PetBubbleCallbacks;
}) {
  return (
    <div className="pet-bubble-head">
      <StatusPill tone={pillTone} size="sm" dot pulse={view.mood === 'working' || view.mood === 'waiting'}>
        {view.label}
      </StatusPill>
      {elapsedLabel && <span className="pet-elapsed tabular-nums">{elapsedLabel}</span>}
      <PetHeadControls patCount={patCount} callbacks={callbacks} />
    </div>
  );
}

function PetPlanBar({ planDone, planTotal }: { readonly planDone: number; readonly planTotal: number }) {
  const safeDone = Math.min(Math.max(0, planDone), planTotal);
  const percent = Math.round((safeDone / planTotal) * 100);
  return (
    <div className="pet-plan-progress" aria-label={`计划进度 ${safeDone}/${planTotal}`}>
      <div className="pet-plan-track"><div className="pet-plan-fill" style={{ width: `${percent}%` }} /></div>
      <span className="pet-plan-count tabular-nums">{safeDone}/{planTotal}</span>
    </div>
  );
}

function PetBubbleFoot({ autoPeek, canResetPosition, callbacks }: {
  readonly autoPeek: boolean;
  readonly canResetPosition: boolean;
  readonly callbacks: PetBubbleCallbacks;
}) {
  return (
    <div className="pet-bubble-foot">
      <ActionButton size="xs" variant="ghost" className={`pet-foot-toggle${autoPeek ? ' is-on' : ''}`}
        label={autoPeek ? '主动冒泡：开' : '主动冒泡：关'}
        title="仅在待处理、完成或报错时自动弹出单行轻提示"
        onClick={callbacks.onToggleAutoPeek} />
      {canResetPosition && (
        <ActionButton size="xs" variant="ghost" label="归位"
          title="回到右下角默认位置" onClick={callbacks.onResetPosition} />
      )}
      <ActionButton size="xs" variant="ghost" label="外观设置"
        title="在外观设置中调整桌宠大小与行为" onClick={callbacks.onOpenSettings} />
    </div>
  );
}

/**
 * Doro 桌宠展开状态控制气泡：包含实时计时、计划进度、摸摸头互动、跨会话一键跳转与快捷操作。
 *
 * @example
 * <PetCompanionBubble view={view} pillTone="idle" ... />
 */
export function PetCompanionBubble(props: PetCompanionBubbleProps) {
  const { view, pillTone, displayLine, bubbleBelow, bubbleAlignLeft, elapsedLabel } = props;
  const { planDone, planTotal, prefs, canResetPosition, callbacks } = props;
  const cls = `pet-bubble${bubbleBelow ? ' is-below' : ''}${bubbleAlignLeft ? ' is-align-left' : ''}`;
  return (
    <div className={cls} role="dialog" aria-label="Doro 快捷操作">
      <PetBubbleHead view={view} pillTone={pillTone} elapsedLabel={elapsedLabel}
        patCount={prefs.patCount} callbacks={callbacks} />
      <p className="pet-line">{displayLine}</p>
      {planTotal > 0 && <PetPlanBar planDone={planDone} planTotal={planTotal} />}
      <p className="pet-detail">{view.detail}</p>
      <PetActions mood={view.mood} />
      <PetDoroWorkbench />
      <PetBubbleFoot autoPeek={prefs.autoPeek} canResetPosition={canResetPosition} callbacks={callbacks} />
    </div>
  );
}
