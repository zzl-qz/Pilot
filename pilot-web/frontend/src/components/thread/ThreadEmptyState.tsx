import { useEffect, useState } from 'react';
import { Banner } from '@astryxdesign/core/Banner';
import type { ApiResults } from '../../types/api.js';
import { api } from '../../api.js';
import { errorInfo } from '../../lib/errors.js';
import { resolveActiveSlashMode, stripSlashCommandPrefix } from '../../lib/commands.js';
import { DRAFT_STORAGE, writeDraft } from '../../lib/drafts.js';
import { modifierKey } from '../../lib/interaction.js';
import { isModelConfigured } from '../../lib/model-settings.js';
import { safeLocalStorage } from '../../lib/safe-storage.js';
import { useStore } from '../../store.js';
import { Icon } from '../Icon.jsx';
import { ActionButton } from '../ui/index.js';

const STARTER_PROMPTS = [
  { icon: 'folder', title: '了解项目', sub: '梳理目录结构、技术栈与运行方式', prompt: '分析当前工作区的结构、技术栈和启动方式，先读取项目实际配置和说明。' },
  { icon: 'code', title: '定位并修复', sub: '排查报错根因、改动代码并验证', prompt: '请先读取当前工作区相关代码与报错线索，定位根因后给出修改方案并完成验证。具体问题：' },
  { icon: 'note', title: '调研与整理', sub: '核对来源与数据，输出结构化结论', prompt: '请根据我提供的问题或资料整理要点与结论，优先核对原始来源，缺失信息不要猜测，并将结果保存到成果面板。具体要求：' }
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

  const workflowPreset = permissionMode === 'ASK' && Boolean(completionChecks) ? 'strict' : 'fast';

  async function applyWorkflowPreset(preset: 'strict' | 'fast') {
    if (modeBusy) return;
    setModeBusy(true);
    try {
      const store = useStore.getState();
      if (preset === 'strict') {
        await store.savePermissionMode('ASK');
        await store.saveCompletionChecks(true);
        store.showNotice('已切换为「严谨验收」：写入与命令先审后改，并开启严格收尾门禁');
      } else {
        await store.savePermissionMode('AUTO');
        await store.saveCompletionChecks(false);
        store.showNotice('已切换为「极速自动」：自动执行读写与命令，减少中途确认');
      }
      safeLocalStorage().setItem('pilot.onboarding.modeChosen', preset);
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
  const workspaceSummary = workspace ? `${project?.name ? `${project.name} · ` : ''}${workspace}` : '';

  return (
    <div className="thread-scroll-region conversation-thread">
      <div className="thread is-empty">
        <div className="thread-column">
          <section className="conversation-empty" id="empty-state" aria-labelledby="conversation-empty-title">
            <h2 id="conversation-empty-title" className="empty-title">从一个任务开始</h2>
            <p className="empty-sub">描述目标或拖入资料，Pilot 会在工作区执行任务，并留下可核对的改动与验证结论。</p>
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
                      <span className="onboarding-step-dot" aria-hidden="true">{modelConfigured ? '✓' : ''}</span>
                      <span className="onboarding-step-text">{modelConfigured ? `对话模型已就绪（${settingsData?.model}）` : '1. 配置对话模型（支持云端 API 或本地 Ollama）'}</span>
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
                      <span className="onboarding-step-dot" aria-hidden="true">{workspace ? '✓' : ''}</span>
                      <span className="onboarding-step-text">{workspace ? `工作区：${workspaceSummary}` : '2. 选择项目代码目录'}</span>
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
                    <strong>默认工作模式</strong>
                    <span>
                      {workflowPreset === 'strict'
                        ? '写入与命令前先批准，并启用严格收尾门禁'
                        : '自动执行读写与命令，随时可在输入栏权限处切换'}
                    </span>
                  </span>
                  <div className="onboarding-mode-switch" role="group" aria-label="选择默认工作模式">
                    <ActionButton
                      id="onboarding-mode-strict"
                      size="xs"
                      variant="ghost"
                      className={`onboarding-mode-option${workflowPreset === 'strict' ? ' is-selected' : ''}`}
                      label="严谨验收"
                      aria-pressed={workflowPreset === 'strict'}
                      disabled={modeBusy}
                      onClick={() => { void applyWorkflowPreset('strict'); }}
                    />
                    <ActionButton
                      id="onboarding-mode-fast"
                      size="xs"
                      variant="ghost"
                      className={`onboarding-mode-option${workflowPreset === 'fast' ? ' is-selected' : ''}`}
                      label="极速自动"
                      aria-pressed={workflowPreset === 'fast'}
                      disabled={modeBusy}
                      onClick={() => { void applyWorkflowPreset('fast'); }}
                    />
                  </div>
                </div>
              </div>
            )}
            {showScopeCard && (
              <div className="conversation-scope">
                <Icon name="folder" />
                <div>
                  <strong>{project?.name || '当前工作区'}</strong>
                  <span title={workspace}>{workspace || '尚未选择工作区'}</span>
                  {scope?.branch && <span>{scope.worktree ? '源分支' : 'Git 分支'} · {scope.branch}{scope.worktree ? ' · 独立 worktree' : ''}</span>}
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
                      if (!current) state.composerApi?.setText(item.prompt);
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
            </div>
            <p className="empty-keys">
              <span><kbd>{modifierKey}</kbd><kbd>K</kbd> 命令面板</span>
              <span><kbd>{modifierKey}</kbd><kbd>N</kbd> 新任务</span>
              <span><kbd>Shift</kbd><kbd>Tab</kbd> 切模式</span>
              <span><kbd>@</kbd> 引用文件</span>
              <span><kbd>/</kbd> 快捷指令</span>
              <span><kbd>{modifierKey}</kbd><kbd>/</kbd> 全部快捷键</span>
            </p>
          </section>
        </div>
      </div>
    </div>
  );
}
