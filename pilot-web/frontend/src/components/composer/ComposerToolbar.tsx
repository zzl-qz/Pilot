import React, { Suspense, useEffect, useLayoutEffect, useRef, useState, type RefObject } from 'react';
import type { SettingsControllerSettingsResponse } from '../../types/server.js';
import { useStore } from '../../store.js';
import { formatCache, formatCompactSessionCost, requestContext } from '../../lib/request-usage.js';
import { isLocalEndpoint, isModelConfigured } from '../../lib/model-settings.js';
import {
  PERMISSION_MODES,
  WORKFLOW_PRESETS,
  normalizePermission,
  permissionLabel,
  permissionShortLabel,
  resolveActiveWorkflowPreset,
  type PermissionMode,
  type WorkflowPreset
} from '../../lib/permission.js';
import { usageBudgetTitle, usageLevel } from '../../lib/context-usage.js';
import { isImeComposing } from '../../lib/ime-guard.js';
import { resolveComposerAction } from '../../lib/composer-state.js';
import { ErrorBoundary } from '../ErrorBoundary.jsx';
import { Icon } from '../Icon.jsx';
import { VoiceInput, type VoiceInputHandle } from '../VoiceInput.jsx';
import { VoiceConversationDock } from '../VoiceConversationDock.js';
import { ActionButton, IconActionButton } from '../ui/index.js';
import { EFFORT_ITEMS, effortChipLabel } from './ComposerEffortChip.js';
import { lazyPreloadable } from '../../lib/lazy-preload.js';

type ComposerAction = ReturnType<typeof resolveComposerAction>;

const ContextUsagePanel = lazyPreloadable(() => import('../RequestUsage.jsx').then((m) => ({ default: m.ContextUsagePanel })), { idle: true });
const ModelPicker = lazyPreloadable(() => import('../model/ModelPicker.jsx').then((m) => ({ default: m.ModelPicker })), { idle: true });

type ToolbarPanel = 'plus' | 'perm' | 'model' | 'context' | null;

const EXECUTION_MODE_ITEMS = [
  { mode: 'act' as const, label: '执行模式', hint: '按下方权限档位修改文件与运行命令' },
  { mode: 'plan' as const, label: '只读规划', hint: '先梳理方案再动手，确认后切回执行模式' }
];

export function formatPermissionChipLabel(executionMode: 'act' | 'plan', permissionMode: PermissionMode): string {
  return executionMode === 'plan' ? '规划' : permissionShortLabel(permissionMode);
}

export function formatPermissionChipTitle(executionMode: 'act' | 'plan', permissionMode: PermissionMode): string {
  const tier = permissionLabel(permissionMode);
  if (executionMode === 'plan') {
    return `当前为只读规划模式（不改文件）；切回执行模式后将按「${tier}」生效`;
  }
  return `执行模式 · 当前权限档位：${tier}`;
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

export interface ComposerToolbarProps {
  sessionId: string | null;
  sessionEpoch: number;
  workspace: string;
  executionMode: 'act' | 'plan';
  slashOpen?: boolean;
  submitting: boolean;
  pendingFiles: number;
  voiceBusy: boolean;
  steerPending: boolean;
  hasDraftText: boolean;
  attachmentCount: number;
  sendAction: ComposerAction;
  sendTitle: string;
  sendShortcut: string;
  voiceFeedbackRef: RefObject<HTMLDivElement | null>;
  openContextRef: RefObject<(() => void) | null>;
  onAddFiles: (files: FileList | null) => void;
  onClearSuggestions: () => void;
  onTriggerSlash: () => void;
  onSteer: () => Promise<void>;
  onVoiceBusy: (busy: boolean) => void;
  onVoiceText: (text: string) => void;
}

export function ComposerToolbar({
  sessionId,
  sessionEpoch,
  workspace,
  executionMode,
  slashOpen = false,
  submitting,
  pendingFiles,
  voiceBusy,
  steerPending,
  hasDraftText,
  attachmentCount,
  sendAction,
  sendTitle,
  sendShortcut,
  voiceFeedbackRef,
  openContextRef,
  onAddFiles,
  onClearSuggestions,
  onTriggerSlash,
  onSteer,
  onVoiceBusy,
  onVoiceText
}: ComposerToolbarProps) {
  const running = useStore((state) => state.running);
  const cancelling = useStore((state) => state.cancelling);
  const permissionMode = useStore((state) => normalizePermission(state.permissionMode));
  const completionChecks = useStore((state) => Boolean(state.completionChecks));
  const sandboxEnabled = useStore((state) => Boolean(state.sandboxEnabled));
  const sandboxStatus = useStore((state) => state.sandboxStatus || '');
  const modelOptions = useStore((state) => state.modelOptions);
  const settingsData = useStore((state) => state.settingsData);
  const reasoningEffort = useStore((state) => state.ui.reasoningEffort || '');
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
  const [customPermOpen, setCustomPermOpen] = useState(false);
  const [voiceCallActive, setVoiceCallActive] = useState(false);
  const [voicePhase, setVoicePhase] = useState<{ recording: boolean; waiting: boolean }>({
    recording: false,
    waiting: false
  });
  const plusOpen = toolbarPanel === 'plus';
  const permOpen = toolbarPanel === 'perm';
  const modelOpen = toolbarPanel === 'model';
  const contextOpen = toolbarPanel === 'context';
  const activeWorkflowPreset = resolveActiveWorkflowPreset({ executionMode, permissionMode, completionChecks });
  const showCustomPermSection = customPermOpen || activeWorkflowPreset === null;

  openContextRef.current = () => setToolbarPanel('context');

  async function applyWorkflowPreset(preset: WorkflowPreset) {
    const store = useStore.getState();
    if (executionMode !== preset.executionMode) store.setUi({ executionMode: preset.executionMode });
    setToolbarPanel(null);
    permTriggerRef.current?.focus({ preventScroll: true });
    if (preset.permissionMode && preset.permissionMode !== permissionMode) {
      await store.savePermissionMode(preset.permissionMode);
    }
    if (preset.completionChecks !== undefined && preset.completionChecks !== completionChecks) {
      await store.saveCompletionChecks(preset.completionChecks);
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
    if (!permOpen) setCustomPermOpen(false);
  }, [permOpen]);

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
  // 插队引导统一收口在上方极简队列条的「立即发送」，不再在底栏反复弹出「纠正本轮」。
  const showDedicatedStop = (running || sendAction.mode === 'queue') && !sendAction.stop;
  void steerPending;
  void hasDraftText;
  void attachmentCount;
  void onSteer;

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
              <ActionButton
                id="sandbox-menu-item"
                className="composer-permission-option"
                variant="ghost"
                size="sm"
                width="100%"
                role="menuitemcheckbox"
                aria-checked={sandboxEnabled}
                label="OS 命令沙箱"
                icon={<Icon name="terminal" />}
                onClick={() => {
                  setToolbarPanel(null);
                  void useStore.getState().saveSandboxEnabled(!sandboxEnabled);
                }}
              >
                <span className="composer-permission-content">
                  <span className="composer-permission-text">
                    <strong>OS 命令沙箱</strong>
                    <span>{sandboxEnabled ? (sandboxStatus || '已开启 OS 级文件与网络隔离') : '开启后命令运行在 OS 隔离沙箱内'}</span>
                  </span>
                  {sandboxEnabled && <Icon name="check" />}
                </span>
              </ActionButton>
              <div className="composer-popover-section" id="effort-menu" role="group" aria-label="推理力度">
                <p className="composer-popover-label" aria-hidden="true">
                  推理力度 (/effort) · 当前{effortChipLabel(reasoningEffort)}
                </p>
                <div className="composer-effort-grid">
                  {EFFORT_ITEMS.map((item) => (
                    <ActionButton
                      key={item.value || 'default'}
                      className="composer-effort-pill"
                      variant="ghost"
                      size="xs"
                      label={`${item.label} · ${item.hint}`}
                      title={item.hint}
                      role="menuitemradio"
                      aria-checked={reasoningEffort === item.value}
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
            className={`composer-choice${executionMode === 'plan' ? ' composer-mode-pill is-plan' : ''}`}
            size="sm"
            variant="ghost"
            label={formatPermissionChipLabel(executionMode, permissionMode)}
            title={formatPermissionChipTitle(executionMode, permissionMode)}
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
              aria-label="工作模式与权限档位"
              onKeyDown={movePermissionFocus}
            >
              <p className="composer-popover-label" aria-hidden="true">工作模式组合</p>
              {WORKFLOW_PRESETS.map((preset) => (
                <ActionButton
                  key={preset.id}
                  id={`perm-preset-${preset.id}`}
                  className="composer-permission-option"
                  variant="ghost" size="sm" width="100%"
                  label={`${preset.label} · ${preset.hint}`}
                  role="menuitemradio" tabIndex={-1}
                  aria-checked={activeWorkflowPreset === preset.id}
                  onClick={() => { void applyWorkflowPreset(preset); }}
                >
                  <span className="composer-permission-content">
                    <span className="composer-permission-text">
                      <span className="composer-preset-title-row">
                        <strong>{preset.label}</strong>
                        {preset.badge && <span className="composer-preset-badge">{preset.badge}</span>}
                      </span>
                      <span>{preset.hint}</span>
                    </span>
                    {activeWorkflowPreset === preset.id && <Icon name="check" />}
                  </span>
                </ActionButton>
              ))}
              <div className="composer-popover-section">
                <ActionButton
                  id="perm-custom-toggle" className="composer-custom-toggle"
                  variant="ghost" size="sm" width="100%"
                  label={showCustomPermSection ? '收起自定义微调' : '展开自定义微调'}
                  aria-expanded={showCustomPermSection}
                  onClick={() => setCustomPermOpen((open) => !open)}
                >
                  <span className="composer-permission-content">
                    <span className="composer-custom-toggle-label">自定义微调{activeWorkflowPreset === null ? ' · 当前自定义' : ''}</span>
                    <Icon name="chevron" className={`composer-custom-chevron${showCustomPermSection ? ' is-open' : ''}`} />
                  </span>
                </ActionButton>
              </div>
              {showCustomPermSection && (
                <div className="composer-custom-panel" id="perm-custom-panel">
                  <p className="composer-popover-label" aria-hidden="true">执行模式 (Shift+Tab)</p>
                  {EXECUTION_MODE_ITEMS.map((item) => (
                    <ActionButton
                      key={item.mode} className="composer-permission-option"
                      variant="ghost" size="sm" width="100%"
                      label={`${item.label} · ${item.hint}`}
                      role="menuitemradio" tabIndex={-1} aria-checked={executionMode === item.mode}
                      onClick={() => {
                        useStore.getState().setUi({ executionMode: item.mode });
                        setToolbarPanel(null);
                        permTriggerRef.current?.focus({ preventScroll: true });
                      }}
                    >
                      <span className="composer-permission-content">
                        <span className="composer-permission-text"><strong>{item.label}</strong><span>{item.hint}</span></span>
                        {executionMode === item.mode && <Icon name="check" />}
                      </span>
                    </ActionButton>
                  ))}
                  <p className="composer-popover-label composer-popover-section" aria-hidden="true">
                    {executionMode === 'plan' ? '权限档位（切回执行模式后生效）' : '权限档位'}
                  </p>
                  {PERMISSION_MODES.map((item) => (
                    <ActionButton
                      key={item.mode} className={`composer-permission-option${executionMode === 'plan' ? ' is-deferred' : ''}`}
                      variant="ghost" size="sm" width="100%"
                      label={`${item.label} · ${item.hint}`}
                      role="menuitemradio" tabIndex={-1} aria-checked={permissionMode === item.mode}
                      onClick={() => {
                        void useStore.getState().savePermissionMode(item.mode);
                        setToolbarPanel(null);
                        permTriggerRef.current?.focus({ preventScroll: true });
                      }}
                    >
                      <span className="composer-permission-content">
                        <span className="composer-permission-text"><strong>{item.label}</strong><span>{item.hint}</span></span>
                        {permissionMode === item.mode && <Icon name="check" />}
                      </span>
                    </ActionButton>
                  ))}
                </div>
              )}
            </div>
          )}
        </div>
        <ActionButton
          id="sandbox-chip"
          className={`composer-choice composer-sandbox-chip${sandboxEnabled ? ' is-enabled' : ''}`}
          size="sm"
          variant="ghost"
          aria-pressed={sandboxEnabled}
          label={sandboxEnabled ? 'OS 命令沙箱：已开启' : 'OS 命令沙箱：未开启'}
          title={sandboxEnabled ? `OS 命令沙箱已开启${sandboxStatus ? `（${sandboxStatus}）` : ''}` : '点击开启 OS 命令沙箱隔离'}
          icon={<Icon name="terminal" />}
          onClick={() => void useStore.getState().saveSandboxEnabled(!sandboxEnabled)}
        >
          <span className="composer-sandbox-label">{sandboxEnabled ? 'OS 沙箱 · 开' : 'OS 沙箱'}</span>
        </ActionButton>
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
              <span id="session-cost-indicator" className="composer-cost-pill tabular-nums" title="本轮/会话累计估算费用">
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
