import React, { Suspense, useEffect, useRef, useState } from 'react';
import type { DraftAttachment } from '../types/input.js';
import type { ThreadRow } from '../types/thread.js';
import { useStore } from '../store.js';
import { countChangeFiles } from '../lib/changes.js';
import { resolveComposerAction } from '../lib/composer-state.js';
import { resolveActiveSlashMode, stripSlashCommandPrefix, type ActiveSlashMode } from '../lib/commands.js';
import { expandSmartContextMentions } from '../lib/mention.js';
import { stepHistory } from '../lib/input-history.js';
import { DRAFT_STORAGE as localStore, dropDraftSnapshot, writeDraft } from '../lib/drafts.js';
import { modifierKey } from '../lib/interaction.js';
import { ErrorBoundary } from './ErrorBoundary.jsx';
import { SubmissionNotice } from './SubmissionNotice.jsx';
import { VerificationStrip } from './VerificationStrip.jsx';
import { ActionButton } from './ui/index.js';
import { useComposerAttachments, type ComposerInputHandle } from './composer/useComposerAttachments.js';
import { useComposerDrafts } from './composer/useComposerDrafts.js';
import { ComposerSuggestions, useComposerSuggestions } from './composer/ComposerSuggestions.js';
import { ComposerToolbar } from './composer/ComposerToolbar.js';
import './conversation.css';
import './composer/composer.css';
import { lazyPreloadable } from '../lib/lazy-preload.js';

type ComposerAction = ReturnType<typeof resolveComposerAction>;

const ImagePreview = lazyPreloadable(() => import('./ImagePreview.jsx').then((m) => ({ default: m.ImagePreview })), { idle: true });
const MessageQueue = lazyPreloadable(() => import('./MessageQueue.jsx').then((m) => ({ default: m.MessageQueue })), { idle: true });
const ComposerTopDocks = lazyPreloadable(() => import('./composer/ComposerDocks.js').then((m) => ({ default: m.ComposerTopDocks })), { idle: true });
const AgentDock = lazyPreloadable(() => import('./composer/ComposerDocks.js').then((m) => ({ default: m.AgentDock })), { idle: true });
const ComposerChangesStrip = lazyPreloadable(() => import('./composer/ComposerDocks.js').then((m) => ({ default: m.ComposerChangesStrip })), { idle: true });

function DeferredTopDocks() {
  const active = useStore((state) => Boolean(
    Object.keys(state.pendingApprovals || {}).length
    || Object.keys(state.pendingQuestions || {}).length
    || state.ui.mirror.agentControlled
    || state.ui.mirror.handoffs?.length
    || state.lastOutcome === 'NEED_INPUT'
    || state.thread?.rows?.length
  ));
  if (!active) return null;
  return <ErrorBoundary name="输入区工具"><Suspense fallback={null}><ComposerTopDocks /></Suspense></ErrorBoundary>;
}

function DeferredMessageQueue() {
  const active = useStore((state) => Boolean(
    state.queueEntries.length || state.ui.queueEdit || state.queueHeld || state.queueWaitingReason
  ));
  if (!active) return null;
  return <ErrorBoundary name="消息队列"><Suspense fallback={null}><MessageQueue /></Suspense></ErrorBoundary>;
}

function DeferredAgentDock() {
  const active = useStore((state) => {
    const list = Object.values(state.agents || {});
    if (!list.length) return false;
    return Boolean(state.ui.agentsDockOpen || list.some((agent) => agent?.status === 'running'));
  });
  if (!active) return null;
  return <ErrorBoundary name="智能体面板"><Suspense fallback={null}><AgentDock /></Suspense></ErrorBoundary>;
}

function DeferredChangesStrip() {
  const active = useStore((state) => Boolean(!state.ui.inspectorOpen && countChangeFiles(state.changeReport).display > 0));
  if (!active) return null;
  return <ErrorBoundary name="变更摘要"><Suspense fallback={null}><ComposerChangesStrip /></Suspense></ErrorBoundary>;
}

function countSteeredRows(rows?: readonly ThreadRow[]): number {
  if (!rows) return 0;
  let count = 0;
  for (const row of rows) {
    if (row.type === 'user' && row.steered) count += 1;
  }
  return count;
}

/** 计算点击 `/` 快捷入口时应追加到输入框末尾的前缀，避免重复插入 `//` 或在已有斜杠命令后重复追加 `/`。 */
export function computeSlashInsertion(currentText: string): string {
  if (/(^|\s)\/$/.test(currentText)) return '';
  if (/^\s*\/[a-zA-Z0-9_-]+(?:\s|$)/.test(currentText)) return '';
  if (!currentText || /\s$/.test(currentText)) return '/';
  return ' /';
}

const INITIAL_SEND_ACTION: ComposerAction = {
  mode: 'send',
  stop: false,
  disabled: true,
  label: '发送',
  ariaLabel: '发送任务',
  title: '发送任务 (Enter)'
};

/**
 * 输入区：contenteditable 桥接旧版 composer-input（附件芯片 / @ 引用 / 粘贴纯文本），
 * 发送按钮状态机走 lib/composer-state。
 */
export function Composer() {
  const sessionId = useStore((state) => state.sessionId);
  const sessionEpoch = useStore((state) => state.sessionEpoch);
  const workspace = useStore((state) => state.workspace);
  const running = useStore((state) => state.running);
  const lastOutcome = useStore((state) => state.lastOutcome);
  const queueHeld = useStore((state) => state.queueHeld);
  const pendingInputs = useStore((state) => state.pendingInputs);
  const steering = useStore((state) => state.steering);
  const pausing = useStore((state) => state.pausing);
  const cancelling = useStore((state) => state.cancelling);
  const composerEnabled = useStore((state) => state.ui.composerEnabled);
  const sendKey = useStore((state) => state.alertPrefs.sendKey);
  const executionMode = useStore((state) => (state.ui.executionMode === 'plan' ? 'plan' : 'act'));
  const modelSaving = useStore((state) => state.modelSave.busy);
  const editTarget = useStore((state) => state._editTarget);
  const runId = useStore((state) => state.runId);

  const flowRef = useRef<HTMLDivElement>(null);
  const railRef = useRef<HTMLDivElement>(null);
  const voiceFeedbackRef = useRef<HTMLDivElement>(null);
  const inputRef = useRef<ComposerInputHandle | null>(null);
  const draftFilesRef = useRef(new Map<string, DraftAttachment>());
  const submittingRef = useRef(false);
  const submittingEpochRef = useRef<number | null>(null);
  const voiceBusyRef = useRef(false);
  const submitRef = useRef<(() => Promise<void>) | null>(null);
  const openContextRef = useRef<(() => void) | null>(null);

  const [preview, setPreview] = useState<{ name: string; src: string } | null>(null);
  const [sendAction, setSendAction] = useState<ComposerAction>(INITIAL_SEND_ACTION);
  const [activeSlashMode, setActiveSlashMode] = useState<ActiveSlashMode | null>(null);
  const [submitting, setSubmitting] = useState(false);
  const [voiceBusy, setVoiceBusy] = useState(false);
  const [hasDraftText, setHasDraftText] = useState(false);
  const [attachmentCount, setAttachmentCount] = useState(0);
  const [steerPending, setSteerPending] = useState<{ runId: string; text: string; baseline: number } | null>(null);
  const steeredCount = useStore((state) => (steerPending ? countSteeredRows(state.thread?.rows) : 0));

  const {
    dragging,
    pendingFiles,
    pendingFilesRef,
    currentDraftFiles,
    addFiles,
    receiveFiles
  } = useComposerAttachments({ flowRef, inputRef, draftFilesRef, submittingRef });

  const suggestions = useComposerSuggestions({ inputRef, sessionId, sessionEpoch, workspace });

  function sendState(draftText?: string, draftAttachments?: number) {
    const state = useStore.getState();
    const text = draftText ?? (inputRef.current?.getText() || '');
    const count = draftAttachments ?? (inputRef.current ? (inputRef.current.attachmentIds?.()?.length || 0) : 0);
    return resolveComposerAction({
      running: state.running,
      editing: state._editTarget != null,
      hasText: Boolean(text.trim()),
      attachmentCount: count,
      composerEnabled: state.ui.composerEnabled !== false,
      steering: state.steering,
      pausing: state.pausing,
      cancelling: state.cancelling,
      modelSaving: state.modelSave.busy,
      queuePaused: state.queueHeld
    });
  }

  function applySendAction(next: ComposerAction) {
    setSendAction((prev) => (
      prev.mode === next.mode
      && prev.stop === next.stop
      && prev.disabled === next.disabled
      && prev.label === next.label
      && prev.ariaLabel === next.ariaLabel
      && prev.title === next.title
        ? prev
        : next
    ));
  }

  function syncDraftState() {
    const text = inputRef.current?.getText() || '';
    const count = inputRef.current ? (inputRef.current.attachmentIds?.()?.length || 0) : 0;
    const nextHasText = Boolean(text.trim());
    setHasDraftText((prev) => (prev === nextHasText ? prev : nextHasText));
    setAttachmentCount((prev) => (prev === count ? prev : count));
    applySendAction(sendState(text, count));
    const nextMode = resolveActiveSlashMode(text);
    setActiveSlashMode((current) => (current?.command === nextMode?.command ? current : nextMode));
  }

  function clearActiveSlashPrefix() {
    const input = inputRef.current;
    if (!input) return;
    const root = flowRef.current;
    const firstNode = root?.firstChild;
    if (root?.querySelector('[data-chip="mention"]') && firstNode && firstNode.nodeType === Node.TEXT_NODE) {
      const value = firstNode.nodeValue || '';
      const nextValue = stripSlashCommandPrefix(value);
      if (nextValue !== value) {
        firstNode.nodeValue = nextValue;
        input.notifyChange();
        input.focusEnd();
        return;
      }
    }
    input.replaceText(stripSlashCommandPrefix(input.getText()));
    input.focusEnd();
  }

  function triggerSlashMenu() {
    const input = inputRef.current;
    if (!input) return;
    if (suggestions.slashOpen) {
      suggestions.clearSuggestions();
      input.focus();
      return;
    }
    const insertion = computeSlashInsertion(input.getText());
    if (insertion) input.appendText(insertion);
    input.focusEnd();
    const before = input.textBeforeCaret?.() || '';
    if (/(^|\s)\/([^\s/\uFFFC]*)$/.test(before)) {
      suggestions.onInput({ nativeEvent: { isComposing: false } } as unknown as React.FormEvent<HTMLDivElement>);
    } else {
      suggestions.openSlashMenu('');
    }
  }

  const { clearSessionDraft, clearPersistedDraft } = useComposerDrafts({
    sessionId,
    flowRef,
    railRef,
    inputRef,
    draftFilesRef,
    submittingRef,
    submittingEpochRef,
    pendingFilesRef,
    voiceBusyRef,
    submitRef,
    openContextRef,
    currentDraftFiles,
    onPreview: setPreview,
    onDraftChange: syncDraftState
  });

  useEffect(() => {
    applySendAction(sendState());
  }, [running, queueHeld, lastOutcome, pendingInputs.length, steering, pausing, cancelling, editTarget, modelSaving, composerEnabled]);

  async function submit() {
    const input = inputRef.current;
    if (voiceBusyRef.current || pendingFilesRef.current || submittingRef.current || sendState().disabled) return;
    if (!input) return;
    const { text, imagePositions } = input.getDraft();
    const attachments = currentDraftFiles(input);
    const state = useStore.getState();
    if (!text.trim() && !attachments.length) return;
    const outgoingText = expandSmartContextMentions(text, state);
    const optimisticClear = Boolean(state.sessionId && state._editTarget == null && !attachments.length && state.modelReady());
    submittingRef.current = true;
    submittingEpochRef.current = state.sessionEpoch;
    // 已有会话的纯文本发送/排队走 0ms 乐观清空，不转圈也不把底栏图标变灰
    if (!optimisticClear) setSubmitting(true);
    if (optimisticClear) {
      input.setText('');
      syncDraftState();
    }
    let sent;
    try {
      if (state._editTarget != null) {
        sent = await state.resendMessage(state._editTarget, outgoingText, attachments);
        if (sent) useStore.setState({ _editTarget: null });
      } else {
        sent = await state.submitInput(outgoingText, attachments, imagePositions);
      }
      const latest = useStore.getState();
      const sameSession = latest.sessionEpoch === state.sessionEpoch
        && (latest.sessionId === state.sessionId || !state.sessionId);
      if (sent !== true) {
        if (optimisticClear && sameSession && !input.getText().trim()) {
          input.setText(text);
          syncDraftState();
        }
        return;
      }
      if (sameSession) {
        if (!optimisticClear) input.setText('');
        clearPersistedDraft(state.sessionId, latest.sessionId);
      } else {
        clearSessionDraft(state.sessionId);
      }
    } finally {
      submittingRef.current = false;
      if (!optimisticClear) setSubmitting(false);
    }
  }
  submitRef.current = submit;

  /** 「纠正本轮」：绑定点击时看到的运行，成功后才清空输入；本轮结束仍未应用时把内容放回输入框。 */
  async function steerCurrent() {
    const input = inputRef.current;
    if (!input || !runId || steerPending) return;
    const text = input.getText();
    if (!text.trim()) return;
    const state = useStore.getState();
    const outgoingText = expandSmartContextMentions(text, state);
    const baseline = countSteeredRows(state.thread?.rows);
    const ownerSession = state.sessionId;
    const ownerEpoch = state.sessionEpoch;
    const sent = await state.steer(outgoingText, []);
    const current = useStore.getState();
    if (current.sessionId !== ownerSession || current.sessionEpoch !== ownerEpoch) return;
    if (!sent || !inputRef.current) return;
    inputRef.current.setText('');
    draftFilesRef.current.clear();
    writeDraft(localStore, current.sessionId, '');
    dropDraftSnapshot(localStore, current.sessionId);
    setSteerPending({ runId, text, baseline });
    current.showNotice('纠正已提交，等待本轮在安全点应用。');
  }

  /* 收到对应的纠正事件后才显示已应用 */
  useEffect(() => {
    if (!steerPending) return;
    if (steeredCount > steerPending.baseline) {
      useStore.getState().showNotice('纠正已应用。');
      setSteerPending(null);
    }
  }, [steeredCount, steerPending]);

  /* 本轮结束后仍未看到纠正事件：内容放回输入框，避免用户以为已经生效 */
  useEffect(() => {
    if (!steerPending || runId === steerPending.runId) return;
    const pending = steerPending;
    setSteerPending(null);
    const input = inputRef.current;
    if (input && !input.getText().trim()) {
      input.setText(pending.text);
      writeDraft(localStore, useStore.getState().sessionId, pending.text);
    }
    useStore.getState().showNotice('本轮已结束，纠正可能未被应用；内容已放回输入框，可重试或加入队列。');
  }, [runId, steerPending]);

  /** ↑/↓ 翻本会话发过的输入；多行草稿靠 caretOnEdgeLine 判断，只在首/末行接管。 */
  function handleHistoryKey(event: React.KeyboardEvent<HTMLDivElement>) {
    const state = useStore.getState();
    const input = inputRef.current;
    if (!state.inputHistory.length || !input || input.hasChips?.()) return false;
    const up = event.key === 'ArrowUp';
    if (!input.caretOnEdgeLine?.(up ? 'first' : 'last')) return false;
    const browsing = state.inputHistoryIndex >= 0;
    if (!browsing && !up) return false;
    event.preventDefault();
    const draftText = browsing ? state.inputHistoryDraft : input.getText();
    const next = stepHistory(state.inputHistory, browsing ? state.inputHistoryIndex : -1, up ? 'up' : 'down', draftText);
    useStore.setState((draft) => {
      draft.inputHistoryIndex = next.index;
      draft.inputHistoryDraft = draftText || '';
    });
    if (next.text != null) {
      input.setText(next.text);
      syncDraftState();
    }
    input.focusEnd?.();
    return true;
  }

  function onComposerKeydown(event: React.KeyboardEvent<HTMLDivElement>) {
    // 中文输入法组字期间的回车不是发送
    if (event.nativeEvent.isComposing || event.keyCode === 229) return;
    if (suggestions.handleKeyDown(event)) return;
    if ((event.key === 'ArrowUp' || event.key === 'ArrowDown') && !event.shiftKey && !event.metaKey && !event.ctrlKey && !event.altKey) {
      if (handleHistoryKey(event)) return;
    }
    if (event.key === 'Tab' && event.shiftKey && !event.metaKey && !event.ctrlKey && !event.altKey) {
      event.preventDefault();
      const nextMode = executionMode === 'plan' ? 'act' : 'plan';
      const state = useStore.getState();
      state.setUi({ executionMode: nextMode });
      state.showNotice(nextMode === 'plan' ? '已切换为只读分析模式（Shift+Tab）' : '已切换为执行模式（Shift+Tab）');
      return;
    }
    if (sendKey === 'mod-enter') {
      if (event.key === 'Enter' && (event.metaKey || event.ctrlKey) && !event.getModifierState?.('AltGraph')) {
        event.preventDefault();
        void submit();
      }
    } else if (event.key === 'Enter' && !event.shiftKey) {
      event.preventDefault();
      void submit();
    }
  }

  const defaultSendTitle = sendKey === 'mod-enter'
    ? `发送任务 (${modifierKey}+Enter · Shift+Tab 切模式)`
    : '发送任务 (Enter · Shift+Tab 切模式)';
  const sendTitle = sendAction.stop ? sendAction.title : defaultSendTitle;
  const defaultSendShortcut = sendKey === 'mod-enter' ? 'Control+Enter Meta+Enter' : 'Enter';
  const sendShortcut = sendAction.stop ? 'Escape' : defaultSendShortcut;

  return (
    <div className="composer-wrap conversation-composer">
      <div className="composer-docks">
        <SubmissionNotice key={sessionId || 'draft'} sessionId={sessionId} />
        {editTarget != null && (
          <div className="send-mode-label">
            <span>正在编辑历史消息 · 发送将重新执行</span>
            <ActionButton
              size="xs"
              variant="ghost"
              label="作为新消息发送"
              onClick={() => {
                useStore.setState({ _editTarget: null });
                inputRef.current?.focus();
              }}
            />
          </div>
        )}
        <DeferredTopDocks />
        <DeferredMessageQueue />
        <DeferredAgentDock />
        {/* 验证结论放在输入框容器内侧：和输入框同宽，不会比它更靠外。 */}
        <VerificationStrip />
        <DeferredChangesStrip />
      </div>
      <form
        id="composer"
        className={`composer${dragging ? ' is-dragging' : ''}${executionMode === 'plan' ? ' is-plan-mode' : ''}${activeSlashMode?.command === '/goal' ? ' is-goal-mode' : ''}`}
        onSubmit={(event) => { event.preventDefault(); void submit(); }}
        onPaste={(event) => void receiveFiles(event, event.clipboardData, 'paste')}
      >
        {/* 附件排在输入框内部顶端：和正文同一左内边距，缩略图贴边框内侧横排 */}
        <div className="composer-attachments" ref={railRef} hidden aria-label="待发送的附件" />
        {dragging && <div className="attachment-drop-overlay" aria-hidden="true">松开以添加文件</div>}
        {pendingFiles > 0 && (
          <div className="attachment-status" role="status">
            正在读取 {pendingFiles} 个附件…
          </div>
        )}
        {executionMode === 'plan' && (
          <div className="composer-plan-banner" role="status">
            <span className="composer-plan-banner-text">只读规划模式 · 仅分析排查与拟定方案，不修改文件</span>
            <ActionButton
              size="xs"
              variant="ghost"
              label="切回执行"
              onClick={() => {
                useStore.getState().setUi({ executionMode: 'act' });
                useStore.getState().showNotice('已切换为执行模式（Shift+Tab）');
                inputRef.current?.focus();
              }}
            />
          </div>
        )}
        {activeSlashMode && (
          <div
            className={`composer-slash-indicator is-${activeSlashMode.tone}`}
            role="status"
            data-slash-mode={activeSlashMode.command}
          >
            <span className="composer-slash-indicator-main">
              <span className="composer-slash-indicator-cmd">{activeSlashMode.command}</span>
              <span className="composer-slash-indicator-pill">{activeSlashMode.badge}</span>
              <span className="composer-slash-indicator-sep" aria-hidden="true">·</span>
              <span className="composer-slash-indicator-text">{activeSlashMode.summary}</span>
            </span>
            <ActionButton
              size="xs"
              variant="ghost"
              className="composer-slash-indicator-clear"
              label={`清除 ${activeSlashMode.command} 前缀`}
              onClick={clearActiveSlashPrefix}
            >
              清除
            </ActionButton>
          </div>
        )}
        <div
          id="input-flow"
          className="input-flow"
          contentEditable
          role="textbox"
          aria-label="消息输入框"
          aria-multiline="true"
          aria-busy={pendingFiles > 0}
          tabIndex={0}
          aria-autocomplete="list"
          aria-controls={suggestions.items.length ? 'composer-suggestions' : undefined}
          aria-activedescendant={suggestions.items.length ? 'composer-option-' + suggestions.menuIndex : undefined}
          ref={flowRef}
          data-placeholder={executionMode === 'plan' ? '只读分析模式：提问、排查或规划方案，不会修改文件' : '描述任务，@ 引用文件，/ 快捷指令'}
          onInput={suggestions.onInput}
          onCompositionEnd={suggestions.onInput}
          onKeyDown={onComposerKeydown}
          onBlur={suggestions.clearSuggestions}
        />
        <ComposerSuggestions
          open={suggestions.open}
          refMenu={suggestions.refMenu}
          items={suggestions.items}
          hiddenOnDemandCount={suggestions.hiddenOnDemandCount}
          menuIndex={suggestions.menuIndex}
          onHoverIndex={suggestions.setMenuIndex}
          onPickRef={suggestions.pickRef}
          onPickSlash={suggestions.pickSlash}
        />
        <ComposerToolbar
          sessionId={sessionId}
          sessionEpoch={sessionEpoch}
          workspace={workspace}
          executionMode={executionMode}
          slashOpen={suggestions.slashOpen}
          submitting={submitting}
          pendingFiles={pendingFiles}
          voiceBusy={voiceBusy}
          steerPending={steerPending != null}
          hasDraftText={hasDraftText}
          attachmentCount={attachmentCount}
          sendAction={sendAction}
          sendTitle={sendTitle}
          sendShortcut={sendShortcut}
          voiceFeedbackRef={voiceFeedbackRef}
          openContextRef={openContextRef}
          onAddFiles={addFiles}
          onClearSuggestions={suggestions.clearSuggestions}
          onTriggerSlash={triggerSlashMenu}
          onSteer={steerCurrent}
          onVoiceBusy={(value) => {
            voiceBusyRef.current = value;
            setVoiceBusy(value);
          }}
          onVoiceText={(text) => {
            const input = inputRef.current;
            input?.appendText((input.getText().trim() ? '\n' : '') + text);
            input?.focus();
          }}
        />
        <div className="composer-voice-feedback" ref={voiceFeedbackRef} />
      </form>
      {preview && (
        <ErrorBoundary name="图片预览" onReset={() => setPreview(null)}>
          <Suspense fallback={null}>
            <ImagePreview name={preview.name} src={preview.src} onClose={() => setPreview(null)} />
          </Suspense>
        </ErrorBoundary>
      )}
    </div>
  );
}
