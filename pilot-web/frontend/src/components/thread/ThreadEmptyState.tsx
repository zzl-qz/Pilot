import { useEffect, useState } from 'react';
import { Banner } from '@astryxdesign/core/Banner';
import type { ApiResults } from '../../types/api.js';
import { api } from '../../api.js';
import { errorInfo } from '../../lib/errors.js';
import { resolveActiveSlashMode, stripSlashCommandPrefix } from '../../lib/commands.js';
import { DRAFT_STORAGE, writeDraft } from '../../lib/drafts.js';
import { modifierKey } from '../../lib/interaction.js';
import { isModelConfigured } from '../../lib/model-settings.js';
import {
  WORKSPACE_WORKFLOW_PRESETS,
  resolveWorkspaceWorkflowPreset,
  type WorkspacePresetId
} from '../../lib/permission.js';
import { safeLocalStorage } from '../../lib/safe-storage.js';
import { displayWorkspacePath } from '../../lib/workspace-path.js';
import { useStore } from '../../store.js';
import { Icon } from '../Icon.jsx';
import { ActionButton } from '../ui/index.js';

const STARTER_PROMPTS = [
  { icon: 'folder', title: '了解项目', sub: '梳理结构与启动方式', prompt: '分析当前工作区的结构、技术栈和启动方式，先读取项目实际配置和说明。' },
  { icon: 'code', title: '定位并修复', sub: '排查报错并验证修复', prompt: '请先读取当前工作区相关代码与报错线索，定位根因后给出修改方案并完成验证。具体问题：' },
  { icon: 'note', title: '调研与整理', sub: '核对来源并整理结论', prompt: '请根据我提供的问题或资料整理要点与结论，优先核对原始来源，缺失信息不要猜测，并将结果保存到成果面板。具体要求：' }
] as const;

const SLASH_SHORTCUTS = [
  { command: '/goal', label: '持续推进', title: '长任务自治推进：拆解步骤、多轮验证直到达成' },
  { command: '/plan', label: '只读规划', title: '先梳理现状并拟定可执行计划，批准后再改代码' },
  { command: '/review', label: '独立审查', title: '固定审查协议与只读工具，按风险审阅改动' },
  { command: '/browser', label: '浏览器任务', title: '启用浏览器完成网页验收或操作' }
] as const;

/** 在保留已有 @mention DOM 节点的前提下，替换或前置输入框首段的斜杠命令前缀。 */
export function applyLeadingSlashToFlow(flow: HTMLElement, command: string): boolean {
  if (!flow.querySelector('[data-chip="mention"]')) return false;
  const doc = flow.ownerDocument || document;
  const first = flow.firstChild;
  if (first && first.nodeType === 3) {
    const value = first.nodeValue || '';
    const rest = resolveActiveSlashMode(value)
      ? stripSlashCommandPrefix(value).trimStart()
      : value.trimStart();
    first.nodeValue = rest ? `${command} ${rest}` : `${command} `;
  } else {
    flow.insertBefore(doc.createTextNode(`${command} `), first);
  }
  if (typeof Event === 'function' && typeof flow.dispatchEvent === 'function') {
    flow.dispatchEvent(new Event('input', { bubbles: true }));
  }
  return true;
}

export function applySlashShortcut(command: string) {
  const state = useStore.getState();
  if (!state.sessionId && !state.draftSession) state.startNewSession();
  const composer = state.composerApi;
  const flow = typeof document !== 'undefined' ? document.getElementById('input-flow') : null;
  const preservedMentions = Boolean(flow && applyLeadingSlashToFlow(flow, command));
  if (!preservedMentions) {
    const raw = composer?.getText() || '';
    const body = resolveActiveSlashMode(raw) ? stripSlashCommandPrefix(raw).trimStart() : raw.trimStart();
    const nextText = body ? `${command} ${body}` : `${command} `;
    if (composer?.replaceText) composer.replaceText(nextText);
    else if (composer?.setText) composer.setText(nextText);
    else writeDraft(DRAFT_STORAGE, state.sessionId, nextText);
  }
  composer?.focus();
  if (flow && typeof window !== 'undefined' && typeof window.getSelection === 'function') {
    const range = document.createRange();
    range.selectNodeContents(flow);
    range.collapse(false);
    const selection = window.getSelection();
    selection?.removeAllRanges();
    selection?.addRange(range);
  }
}

export function ThreadEmptyState() {
  const workspace = useStore((state) => state.workspace || state.draftSession?.workspace || '');
  const project = useStore((state) => state.projects.find((item) => item.id === state.currentProjectId));
  const settingsData = useStore((state) => state.settingsData);
  const permissionMode = useStore((state) => state.permissionMode);
  const completionChecks = useStore((state) => state.completionChecks);
  const connectionStatus = useStore((state) => state.ui.connection.status);
  const syncError = useStore((state) => state.ui.syncError);
  // 不能在 selector 里调用 state.modelReady()：那是带 showNotice 副作用的发送前守卫。
  const modelConfigured = isModelConfigured(settingsData);
  const [onboardingDismissed, setOnboardingDismissed] = useState(
    () => safeLocalStorage().getItem('pilot.onboarding.dismissed') === '1'
  );
  const [modeBusy, setModeBusy] = useState(false);
  const [scope, setScope] = useState<ApiResults['worktreeInfo'] | null>(null);
  const [scopeUnavailable, setScopeUnavailable] = useState(false);

  const activeWorkspacePreset = resolveWorkspaceWorkflowPreset({ permissionMode, completionChecks }) || 'fast';
  const onboardingPresets = WORKSPACE_WORKFLOW_PRESETS.filter((item) => item.id !== 'readonly');
  const activePresetMeta = onboardingPresets.find((item) => item.id === activeWorkspacePreset) || onboardingPresets[0];

  async function applyWorkflowPreset(presetId: WorkspacePresetId) {
    if (modeBusy) return;
    const preset = WORKSPACE_WORKFLOW_PRESETS.find((item) => item.id === presetId);
    if (!preset) return;
    setModeBusy(true);
    try {
      const store = useStore.getState();
      await store.savePermissionMode(preset.permissionMode);
      await store.saveCompletionChecks(preset.completionChecks);
      store.showNotice(`已切换为「${preset.label}」：${preset.hint}`);
      safeLocalStorage().setItem('pilot.onboarding.modeChosen', preset.id);
    } catch (error) {
      useStore.getState().showNotice(errorInfo(error).message || '切换默认工作模式失败，请稍后重试');
    } finally {
      setModeBusy(false);
    }
  }

  useEffect(() => {
    let alive = true;
    setScope(null);
    setScopeUnavailable(false);
    if (workspace) {
      api.worktreeInfo(workspace)
        .then((info) => { if (alive) setScope(info); })
        .catch(() => { if (alive) setScopeUnavailable(true); });
    }
    return () => { alive = false; };
  }, [workspace]);

  const serviceOffline = connectionStatus === 'error' && !settingsData;
  const showOnboarding = Boolean(settingsData && !onboardingDismissed && (!modelConfigured || !workspace));
  const completedSteps = Number(modelConfigured) + Number(Boolean(workspace));
  // 就绪检查展示期间把工作区操作收拢到第 2 步，避免与下方工作区卡片重复占屏。
  const showScopeCard = !showOnboarding && !serviceOffline;
  const workspaceLabel = displayWorkspacePath(workspace) || '尚未选择工作区';
  const workspaceSummary = workspace ? `${project?.name ? `${project.name} · ` : ''}${workspaceLabel}` : '';

  return (
    <div className="thread-scroll-region conversation-thread">
      <div className="thread is-empty">
        <div className="thread-column">
          <section className="conversation-empty" id="empty-state" aria-labelledby="conversation-empty-title">
            <h2 id="conversation-empty-title" className="empty-title">从一个任务开始</h2>
            <p className="empty-sub">写下想完成的事，或把文件拖到输入框。</p>
            {serviceOffline && (
              <Banner
                status="error"
                role="alert"
                title="尚未连接到 Pilot 服务"
                description={syncError || '请确认本地 Pilot 服务正在运行，然后重新连接。'}
                endContent={(
                  <ActionButton
                    size="sm"
                    variant="secondary"
                    label="重新连接"
                    onClick={() => { void useStore.getState().refreshWorkbench({ full: true, reconnect: true }); }}
                  />
                )}
              />
            )}
            {showOnboarding && (
              <div className="onboarding-checklist" role="region" aria-label="首次使用就绪检查">
                <div className="onboarding-head">
                  <div className="onboarding-head-title">
                    <strong>就绪检查</strong>
                    <span className="onboarding-progress tabular-nums">{completedSteps} / 2</span>
                  </div>
                  <ActionButton
                    variant="ghost"
                    size="xs"
                    className="onboarding-dismiss"
                    label="暂不显示"
                    onClick={() => {
                      setOnboardingDismissed(true);
                      safeLocalStorage().setItem('pilot.onboarding.dismissed', '1');
                    }}
                  />
                </div>
                <ul className="onboarding-steps">
                  <li className={modelConfigured ? 'is-done' : ''}>
                    <span className="onboarding-step-label">
                      <span className="onboarding-step-dot" aria-hidden="true">{modelConfigured ? '✓' : '1'}</span>
                      <span className="onboarding-step-text">{modelConfigured ? `对话模型已就绪（${settingsData?.model}）` : '配置对话模型（支持云端 API 或本地 Ollama）'}</span>
                    </span>
                    {!modelConfigured && (
                      <ActionButton
                        size="sm"
                        variant="primary"
                        label="去配置"
                        onClick={() => useStore.getState().setUi({ settingsOpen: true, settingsSection: 'model' })}
                      />
                    )}
                  </li>
                  <li className={workspace ? 'is-done' : ''}>
                    <span className="onboarding-step-label" title={workspace || undefined}>
                      <span className="onboarding-step-dot" aria-hidden="true">{workspace ? '✓' : '2'}</span>
                      <span className="onboarding-step-text">{workspace ? `工作区：${workspaceSummary}` : '选择项目代码目录'}</span>
                    </span>
                    <ActionButton
                      size="sm"
                      variant={workspace ? 'ghost' : 'secondary'}
                      label={workspace ? '切换' : '选择目录'}
                      onClick={() => useStore.getState().setUi({ picker: { title: '选择任务工作区' } })}
                    />
                  </li>
                </ul>
                <div className="onboarding-mode" role="group" aria-label="默认工作模式">
                  <span className="onboarding-mode-copy">
                    <strong>默认工作模式组合</strong>
                    <span>{activePresetMeta.hint}</span>
                  </span>
                  <div className="onboarding-mode-switch" role="group" aria-label="选择默认工作模式">
                    {onboardingPresets.map((preset) => (
                      <ActionButton
                        key={preset.id}
                        id={`onboarding-mode-${preset.id === 'review' ? 'strict' : preset.id}`}
                        size="xs"
                        variant="ghost"
                        className={`onboarding-mode-option${activeWorkspacePreset === preset.id ? ' is-selected' : ''}`}
                        label={preset.id === 'safe_edit' ? '自动改代码' : preset.label}
                        aria-pressed={activeWorkspacePreset === preset.id}
                        disabled={modeBusy}
                        onClick={() => { void applyWorkflowPreset(preset.id); }}
                      />
                    ))}
                  </div>
                </div>
              </div>
            )}
            {showScopeCard && (
              <div className="conversation-scope">
                <Icon name="folder" />
                <div>
                  <strong>{project?.name || '当前工作区'}</strong>
                  {workspace && <span className="scope-sep" aria-hidden="true">·</span>}
                  <span className="scope-path" title={workspace || undefined} dir="rtl"><bdi dir="ltr">{workspaceLabel}</bdi></span>
                  {scope?.branch && <span className="scope-branch">{scope.worktree ? '源分支' : 'Git 分支'} · {scope.branch}{scope.worktree ? ' · 独立 worktree' : ''}</span>}
                  {scopeUnavailable && <span role="status">工作区详情暂不可用</span>}
                </div>
                <ActionButton
                  size="sm"
                  variant="ghost"
                  label={workspace ? '切换' : '选择工作区'}
                  onClick={() => useStore.getState().setUi({ picker: { title: '选择任务工作区' } })}
                />
              </div>
            )}
            <ul className="conversation-prompts" aria-label="任务示例">
              {STARTER_PROMPTS.map((item) => (
                <li key={item.title}>
                  <ActionButton
                    className="conversation-prompt"
                    label={`${item.title} · ${item.sub}`}
                    size="lg"
                    variant="ghost"
                    width="100%"
                    endContent={<Icon name="chevron" />}
                    onClick={() => {
                      // 草稿态直接填进输入框；发送首条消息时才创建会话，并避免连点重复拼接。
                      const state = useStore.getState();
                      if (!state.sessionId && !state.draftSession) state.startNewSession();
                      const current = state.composerApi?.getText().trim() || '';
                      if (!current && state.composerApi?.replaceText) state.composerApi.replaceText(item.prompt);
                      else if (!current) state.composerApi?.setText(item.prompt);
                      else if (!current.includes(item.prompt)) state.composerApi?.appendText(`\n${item.prompt}`);
                      state.composerApi?.focus();
                    }}
                  >
                    <span className="conversation-prompt-badge" aria-hidden="true">
                      <Icon name={item.icon} />
                    </span>
                    <span className="conversation-prompt-copy">
                      <span className="conversation-prompt-title">{item.title}</span>
                      <span className="conversation-prompt-note">{item.sub}</span>
                    </span>
                  </ActionButton>
                </li>
              ))}
            </ul>
            <div className="empty-slash-bar" role="group" aria-label="快捷斜杠模式">
              {SLASH_SHORTCUTS.map((item) => (
                <ActionButton
                  key={item.command}
                  className="empty-slash-chip"
                  variant="ghost"
                  size="xs"
                  label={`${item.command} ${item.label}`}
                  title={item.title}
                  onClick={() => applySlashShortcut(item.command)}
                >
                  <span className="empty-slash-chip-inner">
                    <span className="empty-slash-cmd">{item.command}</span>
                    <span className="empty-slash-label">{item.label}</span>
                  </span>
                </ActionButton>
              ))}
              <ActionButton
                className="empty-keys"
                variant="ghost"
                size="xs"
                label="查看全部快捷键"
                title={modifierKey + ' /'}
                onClick={() => useStore.getState().setUi({ shortcutsOpen: true })}
              >
                快捷键 <kbd>{modifierKey} /</kbd>
              </ActionButton>
            </div>
          </section>
        </div>
      </div>
    </div>
  );
}
