import React, { Suspense, useEffect, useLayoutEffect, useRef, useState, type RefObject } from 'react';
import type { SettingsControllerSettingsResponse } from '../../types/server.js';
import { useStore } from '../../store.js';
import { formatCache, formatCompactSessionCost, requestContext } from '../../lib/request-usage.js';
import { isLocalEndpoint, isModelConfigured } from '../../lib/model-settings.js';
import { usageBudgetTitle, usageLevel } from '../../lib/context-usage.js';
import { isImeComposing } from '../../lib/ime-guard.js';
import { resolveComposerAction } from '../../lib/composer-state.js';
import { ErrorBoundary } from '../ErrorBoundary.jsx';
import { Icon } from '../Icon.jsx';
import { VoiceInput, type VoiceInputHandle } from '../VoiceInput.jsx';
import { VoiceConversationDock } from '../VoiceConversationDock.js';
import { ActionButton, IconActionButton } from '../ui/index.js';
import { useComposerEffort } from './ComposerEffortChip.js';
import { lazyPreloadable } from '../../lib/lazy-preload.js';

type ComposerAction = ReturnType<typeof resolveComposerAction>;

const ContextUsagePanel = lazyPreloadable(() => import('../RequestUsage.jsx').then((m) => ({ default: m.ContextUsagePanel })), { idle: true });
const ModelPicker = lazyPreloadable(() => import('../model/ModelPicker.jsx').then((m) => ({ default: m.ModelPicker })), { idle: true });

type ToolbarPanel = 'plus' | 'perm' | 'model' | 'context' | null;

const SANDBOX_CHOICES = [
  {
    mode: 'READ_ONLY',
    label: '仅可查看',
    hint: '只能读文件，不能修改或执行有副作用的命令'
  },
  {
    mode: 'WORKSPACE_WRITE',
    label: '工作区内修改',
    hint: '工作区内可写，命令仍需确认'
  },
  {
    mode: 'DANGER_FULL_ACCESS',
    label: '完全权限',
    hint: '不受沙箱限制，命令不再逐条确认'
  }
] as const;

type SandboxChoice = (typeof SANDBOX_CHOICES)[number];

function sandboxChoice(mode: string | null | undefined): SandboxChoice {
  return SANDBOX_CHOICES.find((item) => item.mode === mode) ?? SANDBOX_CHOICES[1];
}

export function formatSandboxChipLabel(mode: string | null | undefined): string {
  return sandboxChoice(mode).label;
}

export function formatSandboxChipTitle(mode: string | null | undefined): string {
  const choice = sandboxChoice(mode);
  return `命令沙箱：${choice.label}。${choice.hint}`;
}

/** 仅当设置已明确返回模型字段且既无可用连接又无候选模型时，直接引导进入模型设置。 */
export function shouldPromptModelSetup(
  settingsData: Pick<SettingsControllerSettingsResponse, 'model' | 'modelEndpoint' | 'modelApiKeySet'> | null | undefined,
  modelOptions: readonly string[] = []
): boolean {
  if (!settingsData) return false;
  if (settingsData.model === undefined && settingsData.modelApiKeySet === undefined) return false;
  if (modelOptions.length > 0) return false;
  if (isModelConfigured(settingsData)) return false;
  const endpoint = String(settingsData.modelEndpoint ?? '').trim();
  const hasUsableConnection = Boolean(settingsData.modelApiKeySet || (endpoint && isLocalEndpoint(endpoint)));
  return !hasUsableConnection;
}

function contextPercent(value: number | null) {
  return value == null ? '—' : `${value}%`;
}

/**
 * 会话级沙箱模式是异步拉回来的：新会话在它落库前仍是空值/上一会话的值。
 * 只有确认拉取的是当前会话、且没有请求在途时，才允许据此自动放行待审批命令。
 */
export function canAutoApproveUnsandboxed(params: {
  sessionId: string | null;
  readySessionId: string | null;
  loading: boolean;
  sandboxMode: string;
}): boolean {
  const { sessionId, readySessionId, loading, sandboxMode } = params;
  if (!sessionId || loading) return false;
  if (readySessionId !== sessionId) return false;
  return sandboxMode === 'DANGER_FULL_ACCESS';
}

export interface ComposerToolbarProps {
  sessionId: string | null;
  sessionEpoch: number;
  workspace: string;
  executionMode: 'act' | 'plan';
  slashOpen?: boolean;
  submitting: boolean;
  pendingFiles: number;
  voiceBusy: boolean;
  sendAction: ComposerAction;
  sendTitle: string;
  sendShortcut: string;
  voiceFeedbackRef: RefObject<HTMLDivElement | null>;
  openContextRef: RefObject<(() => void) | null>;
  onAddFiles: (files: FileList | null) => void;
  onClearSuggestions: () => void;
  onTriggerSlash: () => void;
  onVoiceBusy: (busy: boolean) => void;
  onVoiceText: (text: string) => void;
}

export function ComposerToolbar({
  sessionId,
  sessionEpoch,
  workspace,
  slashOpen = false,
  submitting,
  pendingFiles,
  voiceBusy,
  sendAction,
  sendTitle,
  sendShortcut,
  voiceFeedbackRef,
  openContextRef,
  onAddFiles,
  onClearSuggestions,
  onTriggerSlash,
  onVoiceBusy,
  onVoiceText
}: ComposerToolbarProps) {
  const running = useStore((state) => state.running);
  const cancelling = useStore((state) => state.cancelling);
  const globalSandboxMode = useStore((state) => state.sandboxMode || 'WORKSPACE_WRITE');
  const sessionSandboxMode = useStore((state) => state.sessionSandboxMode || 'WORKSPACE_WRITE');
  const sessionPermissionMode = useStore((state) => state.sessionPermissionMode || 'AUTO_EDIT');
  const sessionModeLoading = useStore((state) => state.sessionSettingsLoading);
  const sessionModeReadyId = useStore((state) => state.sessionSettingsSessionId);
  const globalPermissionMode = useStore((state) => state.permissionMode);
  const pendingApprovals = useStore((state) => state.pendingApprovals);
  const sandboxMode = sessionId ? sessionSandboxMode : globalSandboxMode;
  const modelOptions = useStore((state) => state.modelOptions);
  const settingsData = useStore((state) => state.settingsData);
  // /api/settings 的字段是 model（字符串）+ modelEndpoint，不是嵌套对象
  const currentModel = typeof settingsData?.model === 'string' ? settingsData.model : '';
  const currentEndpoint = settingsData?.modelEndpoint || '';
  const needsModelSetup = shouldPromptModelSetup(settingsData, modelOptions);
  const contextStatus = useStore((state) => state.contextStatus);
  const compacting = useStore((state) => state.compactingContext);
  const requestReports = useStore((state) => state.requestReports);
  const latestContextReport = useStore((state) => state.latestContextReport);
  const runUsage = useStore((state) => state.runUsage);

  const context = requestContext(contextStatus, latestContextReport);
  const contextUsagePercent = context.percent == null ? null : Math.round(context.percent);
  const liveCostLabel = formatCompactSessionCost(runUsage, requestReports);

  const fileRef = useRef<HTMLInputElement>(null);
  const plusTriggerRef = useRef<HTMLButtonElement>(null);
  const permTriggerRef = useRef<HTMLButtonElement>(null);
  const permMenuRef = useRef<HTMLDivElement>(null);
  const modelTriggerRef = useRef<HTMLButtonElement>(null);
  const contextTriggerRef = useRef<HTMLButtonElement>(null);
  const voiceInputRef = useRef<VoiceInputHandle | null>(null);

  const [toolbarPanel, setToolbarPanel] = useState<ToolbarPanel>(null);
  const [voiceCallActive, setVoiceCallActive] = useState(false);
  const [voicePhase, setVoicePhase] = useState<{ recording: boolean; waiting: boolean }>({
    recording: false,
    waiting: false
  });
  const plusOpen = toolbarPanel === 'plus';
  const effort = useComposerEffort(plusOpen);
  const permOpen = toolbarPanel === 'perm';
  const modelOpen = toolbarPanel === 'model';
  const contextOpen = toolbarPanel === 'context';
  const activeComposerMode = sandboxMode;

  openContextRef.current = () => setToolbarPanel('context');

  async function applyComposerMode(mode: SandboxChoice['mode']) {
    const store = useStore.getState();
    if (mode === 'DANGER_FULL_ACCESS') {
      const accepted = await store.askConfirm({
        title: '启用完全权限？',
        message: '完全权限不套沙箱，命令不再逐条确认，可直接执行敏感操作、文件修改或外部命令。只建议在你信任当前任务时使用。',
        confirmText: '我已了解风险，继续',
        danger: true
      });
      if (!accepted) return;
    }
    setToolbarPanel(null);
    permTriggerRef.current?.focus({ preventScroll: true });
    if (mode !== sandboxMode) {
      if (sessionId) await store.saveSessionSandboxMode(mode);
      else await store.saveSandboxMode(mode);
    }
    // 三档同时决定审批策略：完全权限不再逐条问命令，工作区内修改只自动放行文件。
    const permission = mode === 'READ_ONLY' ? 'READ_ONLY' : mode === 'DANGER_FULL_ACCESS' ? 'AUTO' : 'AUTO_EDIT';
    if (sessionId) {
      if (permission !== sessionPermissionMode) await store.saveSessionPermissionMode(permission);
    } else if (permission !== globalPermissionMode) {
      await store.savePermissionMode(permission);
    }
    if (mode === 'DANGER_FULL_ACCESS' && sessionId) {
      // 切到完全权限后，之前因沙箱失败排队的“仅本次脱沙箱”审批已失去意义；直接放行，
      // 避免用户切了全权还要手动点旧审批。
      const pending = Object.values(useStore.getState().pendingApprovals || {});
      for (const item of pending) {
        if (String(item.structuredArgs?.sandboxMode ?? '') === 'unsandboxed_once') {
          await store.resolveApproval(item.callId, true, sessionId);
        }
      }
    }
  }

  function focusToolbarTrigger(panel: Exclude<ToolbarPanel, null>) {
    const ref = { plus: plusTriggerRef, perm: permTriggerRef, model: modelTriggerRef, context: contextTriggerRef }[panel];
    ref.current?.focus({ preventScroll: true });
  }

  function toggleToolbarPanel(panel: Exclude<ToolbarPanel, null>) {
    onClearSuggestions();
    setToolbarPanel((current) => (current === panel ? null : panel));
  }

  useEffect(() => {
    setToolbarPanel(null);
  }, [sessionId, sessionEpoch, workspace]);

  useEffect(() => {
    if (sessionId) {
      // begin/finish 由两个加载动作各自成对维护：谁先返回都不能替另一个揭开加载态。
      void useStore.getState().loadSessionSandboxMode();
      void useStore.getState().loadSessionPermissionMode();
    }
  }, [sessionId]);

  const autoApprovedIdsRef = useRef<Set<string>>(new Set());

  useEffect(() => {
    const activeIds = new Set(Object.keys(pendingApprovals ?? {}));
    for (const seenId of autoApprovedIdsRef.current) {
      if (!activeIds.has(seenId)) autoApprovedIdsRef.current.delete(seenId);
    }
    if (!pendingApprovals) return;
    // 切到沙箱会话时，新会话的模式还没回来；此时沿用上一会话的完全权限会误放行「仅本次脱沙箱」命令。
    if (!canAutoApproveUnsandboxed({
      sessionId,
      readySessionId: sessionModeReadyId,
      loading: sessionModeLoading,
      sandboxMode
    })) return;
    for (const item of Object.values(pendingApprovals)) {
      if (item.busy || item.error || autoApprovedIdsRef.current.has(item.callId)) continue;
      if (String(item.structuredArgs?.sandboxMode ?? '') === 'unsandboxed_once') {
        autoApprovedIdsRef.current.add(item.callId);
        void useStore.getState().resolveApproval(item.callId, true, sessionId ?? undefined);
      }
    }
  }, [sessionId, sandboxMode, sessionModeLoading, sessionModeReadyId, pendingApprovals]);

  useLayoutEffect(() => {
    if (permOpen) permMenuRef.current?.querySelector<HTMLElement>('[aria-checked="true"]')?.focus({ preventScroll: true });
  }, [permOpen]);

  useEffect(() => {
    if (!toolbarPanel) return;
    const key = (event: KeyboardEvent) => {
      if (event.key !== 'Escape' || isImeComposing(event) || event.defaultPrevented) return;
      event.preventDefault();
      event.stopImmediatePropagation();
      setToolbarPanel(null);
      focusToolbarTrigger(toolbarPanel);
    };
    const owned = toolbarPanel === 'plus'
      ? '#composer-plus-chip, #composer-plus-menu'
      : `#${toolbarPanel}-chip, #${toolbarPanel}-menu`;
    const closeOutside = (event: Event) => {
      if (event.target instanceof Element && !event.target.closest(owned)) setToolbarPanel(null);
    };
    document.addEventListener('keydown', key, true);
    document.addEventListener('pointerdown', closeOutside, true);
    document.addEventListener('focusin', closeOutside);
    return () => {
      document.removeEventListener('keydown', key, true);
      document.removeEventListener('pointerdown', closeOutside, true);
      document.removeEventListener('focusin', closeOutside);
    };
  }, [toolbarPanel]);

  function openScheduleFromMenu() {
    const state = useStore.getState();
    setToolbarPanel(null);
    if (state.composerApi?.attachmentIds?.()?.length) {
      state.showNotice('定时入口暂不携带附件。请将文件放入工作区，在目标中注明相对路径；当前草稿与附件已保留。');
      return;
    }
    state.setUi({ schedulesOpen: true, scheduleDraft: state.composerApi?.getText() || '' });
  }

  function movePermissionFocus(event: React.KeyboardEvent) {
    if (isImeComposing(event) || !['ArrowDown', 'ArrowUp', 'Home', 'End'].includes(event.key)) return;
    const items = [...(permMenuRef.current?.querySelectorAll('button') || [])];
    if (!items.length) {
      if (event.key === 'ArrowUp' || event.key === 'ArrowDown') {
        event.preventDefault();
        toggleToolbarPanel('perm');
      }
      return;
    }
    event.preventDefault();
    const index = items.indexOf(document.activeElement as HTMLButtonElement);
    const next = {
      Home: 0,
      End: items.length - 1,
      ArrowDown: (index + 1) % items.length,
      ArrowUp: (Math.max(0, index) + items.length - 1) % items.length
    }[event.key];
    if (next !== undefined) items[next]?.focus();
  }

  // 对齐 Antigravity：运行中有草稿时，停止按钮（■）保持独立常驻，不被发送/排队键顶掉；
  // 直接纠正放在正文旁，底栏只负责停止与加入下一步。
  const showDedicatedStop = (running || sendAction.mode === 'queue') && !sendAction.stop;

  return (
    <div className="composer-bar">
      <input
        ref={fileRef}
        type="file"
        multiple
        hidden
        onChange={(event) => {
          onAddFiles(event.target.files);
          event.target.value = '';
        }}
      />
      <div className="composer-left">
        <div className="perm-picker composer-plus-picker">
          <IconActionButton
            id="composer-plus-chip"
            ref={plusTriggerRef}
            className="composer-icon composer-plus-trigger"
            variant="ghost"
            size="sm"
            label="更多输入操作"
            title="添加文件、快捷指令、语音、推理力度与定时任务"
            aria-haspopup="menu"
            aria-expanded={plusOpen}
            aria-controls={plusOpen ? 'composer-plus-menu' : undefined}
            icon={<Icon name="plus" />}
            onClick={() => toggleToolbarPanel('plus')}
          />
          {plusOpen && (
            <div id="composer-plus-menu" className="composer-permissions composer-plus-menu composer-flyout" role="menu" aria-label="输入工具与操作">
              <ActionButton
                id="attach-button"
                className="composer-permission-option"
                variant="ghost"
                size="sm"
                width="100%"
                role="menuitem"
                label="添加文件或图片"
                disabled={submitting}
                icon={<Icon name="file" />}
                onClick={() => {
                  setToolbarPanel(null);
                  fileRef.current?.click();
                }}
              >
                <span className="composer-permission-content">
                  <span className="composer-permission-text">
                    <strong>添加文件或图片</strong>
                    <span>上传文档、截图或日志，也可直接拖入/粘贴</span>
                  </span>
                </span>
              </ActionButton>
              <ActionButton
                id="slash-chip"
                className="composer-permission-option"
                variant="ghost"
                size="sm"
                width="100%"
                role="menuitem"
                label="快捷指令与技能"
                aria-expanded={slashOpen}
                aria-controls={slashOpen ? 'composer-suggestions' : undefined}
                disabled={submitting}
                icon={<Icon name="code" />}
                onMouseDown={(event) => event.preventDefault()}
                onClick={() => {
                  setToolbarPanel(null);
                  onTriggerSlash();
                }}
              >
                <span className="composer-permission-content">
                  <span className="composer-permission-text">
                    <strong>快捷指令与技能 (/)</strong>
                    <span>切换工作模式、插入技能或执行命令</span>
                  </span>
                </span>
              </ActionButton>
              <ActionButton
                className="composer-permission-option schedule-compose"
                variant="ghost"
                size="sm"
                width="100%"
                role="menuitem"
                label="定时执行"
                disabled={pendingFiles > 0 || submitting}
                icon={<Icon name="clock" />}
                onClick={openScheduleFromMenu}
              >
                <span className="composer-permission-content">
                  <span className="composer-permission-text">
                    <strong>定时执行</strong>
                    <span>按当前内容创建定时或周期任务</span>
                  </span>
                </span>
              </ActionButton>
              <ActionButton
                id="voice-input-menu-item"
                className="composer-permission-option voice-input-trigger"
                variant="ghost"
                size="sm"
                width="100%"
                role="menuitem"
                label={voicePhase.recording ? '完成录音' : '语音输入'}
                disabled={submitting || voicePhase.waiting}
                icon={<Icon name={voicePhase.recording ? 'check' : 'mic'} />}
                onClick={() => {
                  setToolbarPanel(null);
                  voiceInputRef.current?.toggle();
                }}
              >
                <span className="composer-permission-content">
                  <span className="composer-permission-text">
                    <strong>{voicePhase.recording ? '完成录音并转为文字' : '语音输入'}</strong>
                    <span>录音转写后填入当前输入框</span>
                  </span>
                </span>
              </ActionButton>
              <ActionButton
                className="composer-permission-option voice-call-trigger"
                variant="ghost"
                size="sm"
                width="100%"
                role="menuitem"
                label={voiceCallActive ? '结束双向语音通话' : '开启双向语音通话'}
                disabled={submitting}
                icon={<Icon name="phone" />}
                onClick={() => {
                  setVoiceCallActive((prev) => !prev);
                  setToolbarPanel(null);
                }}
              >
                <span className="composer-permission-content">
                  <span className="composer-permission-text">
                    <strong>{voiceCallActive ? '结束双向语音通话' : '双向语音通话'}</strong>
                    <span>语音汇报进度并口头确认低危操作</span>
                  </span>
                </span>
              </ActionButton>
              <div className="composer-popover-section" id="effort-menu" role="group" aria-label="推理力度">
                <p className="composer-popover-label">
                  推理力度 (/effort) · {effort.reasoningEffort ? `已请求${effort.label}` : effort.label}
                </p>
                <p className="composer-popover-label" role="status">{effort.hint}</p>
                <div className="composer-effort-grid">
                  {effort.items.map((item) => (
                    <ActionButton
                      key={item.value || 'default'}
                      className="composer-effort-pill"
                      variant="ghost"
                      size="xs"
                      label={item.label}
                      role="menuitemradio"
                      aria-checked={effort.reasoningEffort === item.value}
                      onClick={() => {
                        useStore.getState().setUi({ reasoningEffort: item.value });
                        setToolbarPanel(null);
                        plusTriggerRef.current?.focus({ preventScroll: true });
                      }}
                    >
                      {item.label}
                    </ActionButton>
                  ))}
                </div>
              </div>
            </div>
          )}
        </div>
        <div className="perm-picker">
          <ActionButton
            id="perm-chip"
            ref={permTriggerRef}
            className="composer-choice"
            size="sm"
            variant="ghost"
            label={formatSandboxChipLabel(sandboxMode)}
            title={formatSandboxChipTitle(sandboxMode)}
            icon={<Icon name="shield" />}
            aria-haspopup="menu"
            aria-expanded={permOpen}
            aria-controls={permOpen ? 'perm-menu' : undefined}
            onKeyDown={movePermissionFocus}
            onClick={() => toggleToolbarPanel('perm')}
          />
          {permOpen && (
            <div
              id="perm-menu"
              ref={permMenuRef}
              className="composer-permissions composer-flyout"
              role="menu"
              aria-label="命令沙箱"
              onKeyDown={movePermissionFocus}
            >
              {SANDBOX_CHOICES.map((item) => (
                <ActionButton
                  key={item.mode}
                  id={`perm-mode-${item.mode}`}
                  className="composer-permission-option"
                  variant="ghost" size="sm" width="100%"
                  label={`${item.label} · ${item.hint}`}
                  role="menuitemradio" tabIndex={-1}
                  aria-checked={activeComposerMode === item.mode}
                  onClick={() => { void applyComposerMode(item.mode); }}
                >
                  <span className="composer-permission-content">
                    <span className="composer-permission-text"><strong>{item.label}</strong><span>{item.hint}</span></span>
                    {activeComposerMode === item.mode && <Icon name="check" />}
                  </span>
                </ActionButton>
              ))}
            </div>
          )}
        </div>
        <div className="perm-picker composer-model-picker">
          <ActionButton
            id="model-chip"
            ref={modelTriggerRef}
            className={`composer-choice composer-model${needsModelSetup ? ' is-unconfigured' : ''}`}
            size="sm"
            variant="ghost"
            label={needsModelSetup ? '配置模型' : (currentModel ? `切换模型，当前 ${currentModel}` : '选择模型')}
            title={needsModelSetup ? '尚未配置可用模型，点击前往模型设置' : undefined}
            aria-haspopup="dialog"
            aria-expanded={needsModelSetup ? undefined : modelOpen}
            aria-controls={needsModelSetup ? undefined : (modelOpen ? 'model-menu' : undefined)}
            endContent={needsModelSetup ? undefined : <Icon name="chevron" className="composer-chevron" />}
            onClick={() => {
              if (needsModelSetup) {
                setToolbarPanel(null);
                useStore.getState().setUi({ settingsOpen: true, settingsSection: 'model' });
                return;
              }
              toggleToolbarPanel('model');
            }}
          >
            <span className="model-chip-name" title={needsModelSetup ? undefined : (currentModel || undefined)}>
              {needsModelSetup ? '配置模型 →' : (currentModel || '选择模型')}
            </span>
          </ActionButton>
          {!needsModelSetup && modelOpen && (
            <ErrorBoundary name="模型选择" onReset={() => setToolbarPanel(null)}>
              <Suspense fallback={null}>
                <ModelPicker
                  key={currentEndpoint}
                  models={modelOptions}
                  initialModel={currentModel}
                  initialEndpoint={currentEndpoint}
                  onClose={() => {
                    setToolbarPanel(null);
                    focusToolbarTrigger('model');
                  }}
                />
              </Suspense>
            </ErrorBoundary>
          )}
        </div>
      </div>
      <div className="composer-actions">
        <div className="perm-picker composer-context-picker">
          <span className="composer-usage-strip" title={usageBudgetTitle(context.used, context.limit)}>
            <ActionButton
              id="context-chip"
              ref={contextTriggerRef}
              className={`composer-choice composer-context level-${usageLevel(contextUsagePercent)}`}
              size="sm"
              variant="ghost"
              label={`上下文用量 ${contextPercent(contextUsagePercent)}${runUsage?.details ? ` · 缓存命中 ${formatCache(runUsage.details)}` : ''}`}
              aria-haspopup="dialog"
              aria-expanded={contextOpen}
              aria-controls={contextOpen ? 'context-menu' : undefined}
              icon={
                <svg className="context-ring" viewBox="0 0 20 20" aria-hidden="true">
                  <circle cx="10" cy="10" r="7" fill="none" stroke="currentColor" opacity=".25" strokeWidth="2" />
                  <circle
                    cx="10"
                    cy="10"
                    r="7"
                    fill="none"
                    stroke="currentColor"
                    strokeWidth="2"
                    pathLength="100"
                    strokeDasharray={`${contextUsagePercent ?? 0} 100`}
                    transform="rotate(-90 10 10)"
                  />
                </svg>
              }
              onClick={() => toggleToolbarPanel('context')}
            >
              <span className="composer-context-pct tabular-nums">{contextPercent(contextUsagePercent)}</span>
            </ActionButton>
            {liveCostLabel && (
              <span id="session-cost-indicator" className="composer-cost-pill tabular-nums" title="本轮估算费用（不含手动压缩）">
                {liveCostLabel}
              </span>
            )}
          </span>
          {contextOpen && (
            <ErrorBoundary name="上下文用量" onReset={() => setToolbarPanel(null)}>
              <Suspense fallback={null}>
                <ContextUsagePanel
                  status={contextStatus}
                  compacting={compacting}
                  report={latestContextReport}
                  reports={requestReports}
                  usage={runUsage}
                  onClose={() => {
                    setToolbarPanel(null);
                    contextTriggerRef.current?.focus({ preventScroll: true });
                  }}
                  onCompact={(focus) => useStore.getState().compactContext(focus)}
                  onSettings={() => {
                    setToolbarPanel(null);
                    useStore.getState().setUi({ settingsOpen: true, settingsSection: 'model' });
                  }}
                />
              </Suspense>
            </ErrorBoundary>
          )}
        </div>
        {showDedicatedStop && (
          <span title="停止当前任务 (Esc)">
            <IconActionButton
              id="stop-run"
              className="composer-stop"
              variant="ghost"
              size="sm"
              type="button"
              label={cancelling ? '停止中…' : '停止当前任务'}
              aria-keyshortcuts="Escape"
              isLoading={cancelling}
              disabled={cancelling}
              onClick={() => void useStore.getState().cancelRun()}
              icon={
                <svg viewBox="0 0 16 16" aria-hidden="true">
                  <rect x="4.6" y="4.6" width="6.8" height="6.8" rx="1.6" fill="currentColor" />
                </svg>
              }
            />
          </span>
        )}
        <span title={sendTitle}>
          {sendAction.mode === 'queue' ? (
            <ActionButton
              id="send"
              className="composer-primary is-queue"
              variant="primary"
              size="sm"
              type="submit"
              label={sendAction.ariaLabel}
              aria-keyshortcuts={sendShortcut}
              isLoading={submitting}
              disabled={sendAction.disabled || pendingFiles > 0 || submitting || voiceBusy}
              icon={
                <svg viewBox="0 0 16 16" aria-hidden="true">
                  <path
                    d="M8 12.5V3.8M4.6 7.2 8 3.8l3.4 3.4"
                    stroke="currentColor"
                    strokeWidth="1.7"
                    strokeLinecap="round"
                    strokeLinejoin="round"
                    fill="none"
                  />
                </svg>
              }
            >
              <span className="composer-send-label">{sendAction.label}</span>
            </ActionButton>
          ) : (
            <IconActionButton
              id="send"
              className={`composer-primary${sendAction.stop ? ' is-running' : ''}`}
              variant="primary"
              size="sm"
              type={sendAction.stop ? 'button' : 'submit'}
              label={sendAction.ariaLabel}
              aria-keyshortcuts={sendShortcut}
              isLoading={sendAction.stop ? cancelling : submitting}
              disabled={sendAction.disabled || (!sendAction.stop && (pendingFiles > 0 || submitting || voiceBusy))}
              onClick={sendAction.stop ? () => useStore.getState().cancelRun() : undefined}
              icon={
                sendAction.stop ? (
                  <svg viewBox="0 0 16 16" aria-hidden="true">
                    <rect x="4.6" y="4.6" width="6.8" height="6.8" rx="1.6" fill="currentColor" />
                  </svg>
                ) : (
                  <svg viewBox="0 0 16 16" aria-hidden="true">
                    <path
                      d="M8 12.5V3.8M4.6 7.2 8 3.8l3.4 3.4"
                      stroke="currentColor"
                      strokeWidth="1.7"
                      strokeLinecap="round"
                      strokeLinejoin="round"
                      fill="none"
                    />
                  </svg>
                )
              }
            />
          )}
        </span>
      </div>
      <VoiceInput
        hideTrigger
        controllerRef={voiceInputRef}
        ownerKey={`${sessionEpoch}:${sessionId || ''}:${workspace}`}
        disabled={submitting}
        feedbackRef={voiceFeedbackRef}
        onBusy={onVoiceBusy}
        onText={onVoiceText}
        onStateChange={({ recording, waiting }) => setVoicePhase({ recording, waiting })}
      />
      <VoiceConversationDock
        hideTrigger
        callActive={voiceCallActive}
        onActiveChange={setVoiceCallActive}
        disabled={submitting}
        feedbackRef={voiceFeedbackRef}
      />
    </div>
  );
}
