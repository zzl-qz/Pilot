import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import {
  DEFAULT_PROGRESS_INTERVAL_MS,
  PROGRESS_INTERVAL_PRESETS_MS,
  classifyVoiceApprovalSafety,
  createVoiceConversationController,
  describeVoiceApproval,
  detectVoiceConversationSupport,
  type VoiceApprovalCandidate,
  type VoiceApprovalSafetyResult,
  type VoiceConversationController,
  type VoiceConversationOptions,
  type VoiceConversationSnapshot,
  type VoiceConversationState,
  type VoiceConversationSupport
} from '../lib/voice-conversation.js';
import { ActionButton } from './ui/ActionButton.js';
import { IconActionButton } from './ui/IconActionButton.js';
import { StatusPill, type StatusPillTone } from './ui/StatusPill.js';
import './VoiceConversationOverlay.css';

interface VoiceConversationTriggerProps {
  active: boolean;
  state?: VoiceConversationState;
  disabled?: boolean;
  support?: VoiceConversationSupport;
  onToggle: () => void;
  className?: string;
}

interface VoiceConversationOverlayProps {
  active: boolean;
  onClose?: () => void;
  isAgentRunning?: boolean;
  pendingApproval?: VoiceApprovalCandidate | null;
  getProgressSummary?: () => string | null | undefined;
  onSendTask?: (text: string) => void | Promise<unknown>;
  onResolveApproval?: (callId: string, approved: boolean, reason?: string) => void | Promise<unknown>;
  onFocusApproval?: (callId: string) => void;
  initialProgressIntervalMs?: number;
  snapshotOverride?: VoiceConversationSnapshot;
  controllerOptions?: Partial<VoiceConversationOptions>;
  className?: string;
}

const STATUS_META: Record<VoiceConversationState, { label: string; tone: StatusPillTone; pulse: boolean }> = {
  idle: { label: '未开启', tone: 'neutral', pulse: false },
  listening: { label: '聆听中', tone: 'info', pulse: true },
  processing: { label: '任务执行中', tone: 'warn', pulse: true },
  speaking: { label: '播报中', tone: 'ok', pulse: true },
  waiting_screen_confirm: { label: '等待屏幕确认', tone: 'danger', pulse: true }
};

function nextProgressIntervalMs(currentMs: number): number {
  const idx = PROGRESS_INTERVAL_PRESETS_MS.findIndex((preset) => preset === currentMs);
  if (idx < 0) return PROGRESS_INTERVAL_PRESETS_MS[1];
  return PROGRESS_INTERVAL_PRESETS_MS[(idx + 1) % PROGRESS_INTERVAL_PRESETS_MS.length];
}

function formatProgressIntervalLabel(ms: number): string {
  if (!ms || ms <= 0) return '进度播报: 关';
  const seconds = Math.max(1, Math.round(ms / 1000));
  return `进度播报: ${seconds}秒`;
}

function defaultFocusApprovalDock(): void {
  if (typeof document === 'undefined') return;
  const dock = document.getElementById('approval-dock');
  if (!dock) return;
  dock.scrollIntoView({ behavior: 'smooth', block: 'nearest' });
  const focusable = dock.querySelector<HTMLElement>('button:not([disabled]), [tabindex]:not([tabindex="-1"])');
  focusable?.focus({ preventScroll: true });
}

function VoiceWaveIcon() {
  return (
    <svg className="ui-icon voice-call-icon" viewBox="0 0 16 16" fill="none" stroke="currentColor" strokeWidth="1.5" strokeLinecap="round" aria-hidden="true">
      <path d="M2.5 6.5v3M5.2 4v8M8 2.5v11M10.8 4.5v7M13.5 6.5v3" />
    </svg>
  );
}

/** 工具栏触发按钮：一键开启/结束可打断双向语音通话。 */
export function VoiceConversationTrigger({
  active,
  state = 'idle',
  disabled = false,
  support: supportProp,
  onToggle,
  className = ''
}: VoiceConversationTriggerProps) {
  const support = useMemo<VoiceConversationSupport>(
    () => supportProp ?? detectVoiceConversationSupport(),
    [supportProp]
  );
  const statusLabel = STATUS_META[state].label;
  const label = active ? `结束双向语音通话（${statusLabel}）` : '双向语音通话';
  let title = '开启可打断双向语音通话（口头交代任务、定时报进度、低风险语音审批）';
  if (!support.supported && support.fallbackReason) {
    title = support.fallbackReason;
  } else if (active) {
    title = `双向语音通话进行中 · ${statusLabel}（点击结束）`;
  }

  return (
    <span className={`voice-call-trigger-wrap${active ? ' is-active' : ''}`} title={title}>
      <IconActionButton
        className={`composer-icon voice-call-trigger${active ? ' is-live' : ''}${className ? ` ${className}` : ''}`}
        variant={active ? 'subtle' : 'ghost'}
        size="sm"
        active={active}
        disabled={disabled}
        label={label}
        aria-controls={active ? 'voice-conversation-overlay' : undefined}
        icon={<VoiceWaveIcon />}
        onClick={onToggle}
      />
    </span>
  );
}

/** 紧凑型可打断双向语音通话浮条：展示实时状态、打断/静音/进度间隔控制与高危审批屏幕确认边界。 */
export function VoiceConversationOverlay({
  active,
  onClose,
  isAgentRunning = false,
  pendingApproval = null,
  getProgressSummary,
  onSendTask,
  onResolveApproval,
  onFocusApproval,
  initialProgressIntervalMs = DEFAULT_PROGRESS_INTERVAL_MS,
  snapshotOverride,
  controllerOptions,
  className = ''
}: VoiceConversationOverlayProps) {
  const callbacksRef = useRef({ getProgressSummary, onSendTask, onResolveApproval, onClose });
  callbacksRef.current = { getProgressSummary, onSendTask, onResolveApproval, onClose };

  const controllerRef = useRef<VoiceConversationController | null>(null);
  const [liveSnapshot, setLiveSnapshot] = useState<VoiceConversationSnapshot>(() => {
    const support = detectVoiceConversationSupport();
    return {
      active: false,
      state: 'idle',
      muted: false,
      isSpeaking: false,
      userSpeaking: false,
      isAgentRunning,
      progressIntervalMs: initialProgressIntervalMs,
      interimTranscript: '',
      lastTranscript: '',
      lastAnnouncement: '',
      pendingApproval,
      pendingApprovalSafety: pendingApproval ? classifyVoiceApprovalSafety(pendingApproval) : null,
      bargeInCount: 0,
      fallbackReason: support.fallbackReason,
      error: null,
      support
    };
  });

  useEffect(() => {
    if (snapshotOverride) return;
    const opts: VoiceConversationOptions = {
      progressIntervalMs: initialProgressIntervalMs,
      ...controllerOptions,
      getProgressSummary: () => callbacksRef.current.getProgressSummary?.(),
      onSendTask: (text) => callbacksRef.current.onSendTask?.(text),
      onResolveApproval: (callId, approved, reason) =>
        callbacksRef.current.onResolveApproval?.(callId, approved, reason),
      onStateChange: (next) => setLiveSnapshot(next)
    };
    const ctrl = createVoiceConversationController(opts);
    controllerRef.current = ctrl;
    setLiveSnapshot(ctrl.getSnapshot());
    return () => {
      ctrl.dispose();
      controllerRef.current = null;
    };
  }, [controllerOptions, initialProgressIntervalMs, snapshotOverride]);

  useEffect(() => {
    if (snapshotOverride) return;
    const ctrl = controllerRef.current;
    if (!ctrl) return;
    ctrl.setAgentRunning(isAgentRunning);
  }, [isAgentRunning, snapshotOverride]);

  useEffect(() => {
    if (snapshotOverride) return;
    const ctrl = controllerRef.current;
    if (!ctrl) return;
    ctrl.setPendingApproval(pendingApproval);
  }, [pendingApproval, snapshotOverride]);

  useEffect(() => {
    if (snapshotOverride) return;
    const ctrl = controllerRef.current;
    if (!ctrl) return;
    if (active) ctrl.start();
    else ctrl.stop();
  }, [active, snapshotOverride]);

  const handleInterrupt = useCallback(() => {
    controllerRef.current?.interrupt();
  }, []);

  const handleToggleMute = useCallback(() => {
    controllerRef.current?.toggleMuted();
  }, []);

  const handleCycleInterval = useCallback(() => {
    const ctrl = controllerRef.current;
    if (!ctrl) return;
    const current = ctrl.getSnapshot().progressIntervalMs;
    ctrl.setProgressIntervalMs(nextProgressIntervalMs(current));
  }, []);

  const handleEndCall = useCallback(() => {
    controllerRef.current?.stop();
    callbacksRef.current.onClose?.();
  }, []);

  if (!active) return null;

  const snapshot = snapshotOverride ?? liveSnapshot;
  const statusMeta = STATUS_META[snapshot.state];
  const activeApproval = snapshot.pendingApproval ?? pendingApproval;
  const approvalSafety: VoiceApprovalSafetyResult | null = activeApproval
    ? (snapshot.pendingApprovalSafety ?? classifyVoiceApprovalSafety(activeApproval))
    : null;
  const approvalId = String(activeApproval?.callId ?? activeApproval?.id ?? '');
  const approvalSummary = describeVoiceApproval(activeApproval);

  let captionText = '开口即可交代任务，播报进度时可随时开口或点击打断';
  if (snapshot.interimTranscript) captionText = `正在听取：${snapshot.interimTranscript}`;
  else if (snapshot.lastAnnouncement) captionText = snapshot.lastAnnouncement;
  else if (snapshot.lastTranscript) captionText = `上次指令：${snapshot.lastTranscript}`;

  const showFallback = Boolean(snapshot.fallbackReason && (!snapshot.support.canListen || !snapshot.support.canSpeak));
  const noticeText = snapshot.error || (showFallback ? snapshot.fallbackReason : null);

  return (
    <section
      id="voice-conversation-overlay"
      className={`voice-call-overlay is-${snapshot.state}${className ? ` ${className}` : ''}`}
      role="region"
      aria-label="双向语音通话"
    >
      <div className="voice-call-top">
        <div className="voice-call-status-group">
          <StatusPill
            tone={statusMeta.tone}
            size="sm"
            dot
            pulse={statusMeta.pulse}
            data-voice-state={snapshot.state}
          >
            {statusMeta.label}
          </StatusPill>
          <span className="voice-call-caption" role="status" aria-live="polite">
            {captionText}
          </span>
        </div>

        <div className="voice-call-controls">
          <ActionButton
            size="xs"
            variant="secondary"
            disabled={!snapshot.support.supported}
            title="立即打断当前播报并切换到聆听"
            onClick={handleInterrupt}
          >
            打断说话
          </ActionButton>
          <ActionButton
            size="xs"
            variant="subtle"
            active={snapshot.muted}
            title={snapshot.muted ? '恢复语音播报' : '静音播报（仍可继续口头输入）'}
            onClick={handleToggleMute}
          >
            {snapshot.muted ? '取消静音' : '静音播报'}
          </ActionButton>
          <ActionButton
            size="xs"
            variant="subtle"
            active={snapshot.progressIntervalMs > 0}
            title="切换定时进度播报间隔（关 / 20秒 / 45秒）"
            onClick={handleCycleInterval}
          >
            {formatProgressIntervalLabel(snapshot.progressIntervalMs)}
          </ActionButton>
          <ActionButton
            size="xs"
            variant="danger"
            title="结束双向语音通话"
            onClick={handleEndCall}
          >
            结束通话
          </ActionButton>
        </div>
      </div>

      {activeApproval && approvalSafety && (
        <div
          className={`voice-call-approval ${approvalSafety.eligible ? 'is-safe' : 'is-danger'}`}
          role={approvalSafety.eligible ? 'status' : 'alert'}
          data-voice-approval-eligible={String(approvalSafety.eligible)}
        >
          <div className="voice-call-approval-body">
            <span className="voice-call-approval-badge">
              {approvalSafety.eligible
                ? '可口头说「批准」或「拒绝」'
                : '高危/不可逆操作 — 必须点击屏幕确认（禁止语音代批）'}
            </span>
            <span className="voice-call-approval-summary">{approvalSummary}</span>
          </div>
          <div className="voice-call-approval-actions">
            {approvalSafety.eligible ? (
              <>
                <ActionButton
                  size="xs"
                  variant="secondary"
                  onClick={() => void callbacksRef.current.onResolveApproval?.(approvalId, true, 'voice_overlay_click')}
                >
                  批准
                </ActionButton>
                <ActionButton
                  size="xs"
                  variant="ghost"
                  onClick={() => void callbacksRef.current.onResolveApproval?.(approvalId, false, 'voice_overlay_click')}
                >
                  拒绝
                </ActionButton>
              </>
            ) : (
              <ActionButton
                size="xs"
                variant="danger"
                onClick={() => {
                  if (onFocusApproval) onFocusApproval(approvalId);
                  else defaultFocusApprovalDock();
                }}
              >
                前往审批
              </ActionButton>
            )}
          </div>
        </div>
      )}

      {noticeText && (
        <p className="voice-call-notice" role={snapshot.error ? 'alert' : 'status'}>
          {noticeText}
        </p>
      )}
    </section>
  );
}
