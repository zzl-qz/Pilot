import React, { Suspense, useEffect, useRef, useState } from 'react';
import type { DraftAttachment } from '../types/input.js';
import type { ComposerDraftRollback } from '../types/store.js';
import type { ThreadRow } from '../types/thread.js';
import { api } from '../api.js';
import { useStore } from '../store.js';
import { shouldFetchNextStepSuggestion } from '../lib/next-step-suggestion.js';
import { countChangeFiles } from '../lib/changes.js';
import { latestRunResult } from '../lib/events.js';
import { latestThreadChecks, stripView } from '../lib/verification/strip.js';
import type { BlockingDockKind } from './composer/ComposerDocks.js';
import { resolveComposerAction, resolveSteerEntry, shouldAltEnterSteer } from '../lib/composer-state.js';
import { resolveActiveSlashMode, type ActiveSlashMode } from '../lib/commands.js';
import { expandSmartContextMentions } from '../lib/mention.js';
import { stepHistory } from '../lib/input-history.js';
import { DRAFT_STORAGE as localStore, dropDraft, dropDraftSnapshot, writeDraft } from '../lib/drafts.js';
import { submissions } from '../lib/submissions.js';
import { hasVisibleOverlay, modifierKey } from '../lib/interaction.js';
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
const BrowserControlDock = lazyPreloadable(() => import('./composer/ComposerDocks.js').then((m) => ({ default: m.BrowserControlDock })), { idle: true });
const ComposerChangesStrip = lazyPreloadable(() => import('./composer/ComposerDocks.js').then((m) => ({ default: m.ComposerChangesStrip })), { idle: true });

type SecondaryDockKind = 'queue' | 'agents' | 'browser' | 'verification' | 'changes';
type ActiveDockKind = BlockingDockKind | SecondaryDockKind;

function DeferredTopDocks({ activeKind }: { activeKind?: BlockingDockKind | null }) {
  return <ErrorBoundary name="输入区工具"><Suspense fallback={null}><ComposerTopDocks activeKind={activeKind} /></Suspense></ErrorBoundary>;
}

function DeferredMessageQueue() {
  return <ErrorBoundary name="消息队列"><Suspense fallback={null}><MessageQueue /></Suspense></ErrorBoundary>;
}

function DeferredAgentDock() {
  return <ErrorBoundary name="智能体面板"><Suspense fallback={null}><AgentDock /></Suspense></ErrorBoundary>;
}

function DeferredBrowserControlDock() {
  return <ErrorBoundary name="浏览器控制"><Suspense fallback={null}><BrowserControlDock /></Suspense></ErrorBoundary>;
}

function DeferredChangesStrip() {
  return <ErrorBoundary name="变更摘要"><Suspense fallback={null}><ComposerChangesStrip /></Suspense></ErrorBoundary>;
}

function ComposerDocksHost({
  sessionId,
  editTarget,
  onClearEditTarget,
  onCancelEdit
}: {
  sessionId: string | null;
  editTarget: number | null | undefined;
  onClearEditTarget: () => void;
  onCancelEdit: () => void;
}) {
  const approvalCount = useStore((state) => Object.keys(state.pendingApprovals || {}).length);
  const questionCount = useStore((state) => Object.keys(state.pendingQuestions || {}).length);
  const browserOpen = useStore((state) => Boolean(state.ui.inspectorOpen && state.ui.inspectorTab === 'browser'));
  const handoffCount = useStore((state) => (state.ui.inspectorOpen && state.ui.inspectorTab === 'browser') ? 0 : (state.ui.mirror.handoffs?.length || 0));
  const browserControlled = useStore((state) => !(state.ui.inspectorOpen && state.ui.inspectorTab === 'browser') && Boolean(state.ui.mirror.agentControlled) && !(state.ui.mirror.handoffs?.length));
  const resumeActive = useStore((state) => {
    if (state.running) return false;
    if (state.lastOutcome === 'NEED_INPUT') return true;
    const latest = latestRunResult(state.thread?.rows);
    return Boolean(latest?.resumable && !latest.continued);
  });
  const queueCount = useStore((state) => state.queueEntries.length);
  const queueHeld = useStore((state) => state.queueHeld);
  const queueActive = useStore((state) => Boolean(state.queueEntries.length || state.ui.queueEdit || state.queueHeld));
  const agentsCount = useStore((state) => Object.keys(state.agents || {}).length);
  const agentsActive = useStore((state) => {
    const list = Object.values(state.agents || {});
    return list.length > 0 && Boolean(state.ui.agentsDockOpen || list.some((agent) => agent?.status === 'running'));
  });
  const verificationActive = useStore((state) => {
    if (state.running || state.lastOutcome === 'NEED_INPUT') return false;
    const rows = state.thread?.rows;
    const latest = latestRunResult(rows);
    if (latest && !latest.continued && (latest.resumable || latest.tone === 'error')) return false;
    const checks = state.hasRun && !state.validation?.report?.latest && (!state.validation?.report?.code || state.validation.report.code === 'no_evidence' || state.validation.report.code === 'not_covered')
      ? latestThreadChecks(rows)
      : [];
    return stripView(state.validation, state.hasRun, state.running, checks).visible;
  });
  const changesCount = useStore((state) => {
    if (state.ui.inspectorOpen) return 0;
    const files = state.changeReport?.files;
    const counts = countChangeFiles(files);
    if (!files || counts.display === 0) return 0;
    const primary = counts.tracked > 0 ? files.filter((f) => f && f.status !== '??') : files.filter((f) => f && f.status === '??');
    const rows = state.thread?.rows;
    const lastRow = rows?.[rows.length - 1];
    const shown = lastRow?.type === 'result' ? lastRow.changedFiles : null;
    if (shown?.length) {
      const set = new Set(shown.map((item) => item.path));
      if (primary.every((file) => set.has(file.path))) return 0;
    }
    return counts.display;
  });

  const present: { kind: ActiveDockKind; label: string; blocking?: boolean }[] = [];
  if (approvalCount > 0) present.push({ kind: 'approval', label: `待批准 ${approvalCount}`, blocking: true });
  if (questionCount > 0) present.push({ kind: 'question', label: `待选择 ${questionCount}`, blocking: true });
  if (handoffCount > 0 && !browserOpen) present.push({ kind: 'handoff', label: `浏览器接管 ${handoffCount}`, blocking: true });
  if (resumeActive) present.push({ kind: 'resume', label: '继续任务', blocking: true });
  if (queueActive) {
    let queueLabel = '队列待发送';
    if (queueHeld) queueLabel = '队列已暂停';
    else if (queueCount > 0) queueLabel = `排队 ${queueCount}`;
    present.push({ kind: 'queue', label: queueLabel });
  }
  if (agentsActive) present.push({ kind: 'agents', label: `子代理 ${agentsCount}` });
  if (browserControlled) present.push({ kind: 'browser', label: '浏览器控制' });
  if (verificationActive) present.push({ kind: 'verification', label: '验证结论' });
  if (changesCount > 0) present.push({ kind: 'changes', label: `变更 ${changesCount}` });

  const blockingWinner = present.find((item) => item.blocking)?.kind ?? null;
  const [overrideKind, setOverrideKind] = useState<ActiveDockKind | null>(null);
  useEffect(() => {
    setOverrideKind(null);
  }, [sessionId, blockingWinner]);

  const defaultKind = present[0]?.kind ?? null;
  const activeKind = overrideKind && present.some((item) => item.kind === overrideKind) ? overrideKind : defaultKind;
  const hiddenItems = activeKind ? present.filter((item) => item.kind !== activeKind) : [];

  return (
    <div className="composer-docks">
      <SubmissionNotice key={sessionId || 'draft'} sessionId={sessionId} />
      {editTarget != null && (
        <div className="send-mode-label">
          <span>正在编辑历史消息 · 发送将从此处重新执行（支持修改正文与附件）</span>
          <div>
            <ActionButton
              size="xs"
              variant="ghost"
              label="作为新消息发送"
              onClick={onClearEditTarget}
            />
            <ActionButton
              size="xs"
              variant="ghost"
              label="取消编辑"
              onClick={onCancelEdit}
            />
          </div>
        </div>
      )}
      {(activeKind === 'approval' || activeKind === 'question' || activeKind === 'handoff' || activeKind === 'resume') && (
        <DeferredTopDocks activeKind={activeKind} />
      )}
      {activeKind === 'queue' && <DeferredMessageQueue />}
      {activeKind === 'agents' && <DeferredAgentDock />}
      {activeKind === 'browser' && <DeferredBrowserControlDock />}
      {activeKind === 'verification' && <VerificationStrip />}
      {activeKind === 'changes' && <DeferredChangesStrip />}
      {hiddenItems.length > 0 && (
        <div id="composer-dock-summary" className="composer-dock-summary" role="navigation" aria-label="其他待查看状态">
          <span>其他状态</span>
          {hiddenItems.map((item) => (
            <ActionButton
              key={item.kind}
              size="xs"
              variant="ghost"
              className="composer-dock-summary-chip"
              label={item.label}
              onClick={() => setOverrideKind(item.kind === defaultKind ? null : item.kind)}
            />
          ))}
        </div>
      )}
    </div>
  );
}

function countSteeredRows(rows: readonly ThreadRow[] | undefined, text: string): number {
  if (!rows) return 0;
  let count = 0;
  for (const row of rows) {
    if (row.type === 'user' && row.steered && row.text.trim() === text.trim()) count += 1;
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
  const lastRunId = useStore((state) => state.lastRunId);
  const nextStepSuggestionMode = useStore((state) => state.ui.nextStepSuggestionMode || 'auto');
  const settingsData = useStore((state) => state.settingsData);
  const hasCompletedTurn = useStore((state) => state.thread.rows.some((row) => row.type === 'result' || (row.type === 'turn' && !row.reply.live)));
  const hasUserMessages = useStore((state) => state.thread.rows.some((row) => row.type === 'user' && row.sequence != null));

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
  const lastEmptyEscAtRef = useRef(0);

  const [preview, setPreview] = useState<{ name: string; src: string } | null>(null);
  const [sendAction, setSendAction] = useState<ComposerAction>(INITIAL_SEND_ACTION);
  const [activeSlashMode, setActiveSlashMode] = useState<ActiveSlashMode | null>(null);
  const [submitting, setSubmitting] = useState(false);
  const [voiceBusy, setVoiceBusy] = useState(false);
  const [hasDraftText, setHasDraftText] = useState(false);
  const [attachmentCount, setAttachmentCount] = useState(0);
  const [ghostSuggestion, setGhostSuggestion] = useState('');
  const [steerPending, setSteerPending] = useState<{
    runId: string; epoch: number; text: string; sent: string; baseline: number
  } | null>(null);
  const steeredCount = useStore((state) => (steerPending ? countSteeredRows(state.thread?.rows, steerPending.sent) : 0));

  useEffect(() => {
    if (
      !sessionId
      || running
      || !hasCompletedTurn
      || hasDraftText
      || attachmentCount > 0
      || editTarget != null
      || !shouldFetchNextStepSuggestion(nextStepSuggestionMode, settingsData)
    ) {
      setGhostSuggestion('');
      return;
    }
    const controller = new AbortController();
    const timer = setTimeout(() => {
      api.nextStepSuggestion(sessionId, {
        force: nextStepSuggestionMode === 'on',
        signal: controller.signal
      })
        .then((res) => {
          if (controller.signal.aborted) return;
          const nextText = !res?.skipped ? (res?.suggestion || '').trim() : '';
          setGhostSuggestion(nextText);
        })
        .catch(() => {
          if (!controller.signal.aborted) setGhostSuggestion('');
        });
    }, 300);
    return () => {
      clearTimeout(timer);
      controller.abort();
    };
  }, [sessionId, lastRunId, running, hasCompletedTurn, hasDraftText, attachmentCount, editTarget, nextStepSuggestionMode, settingsData]);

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

  const { clearSessionDraft, clearPersistedDraft, cancelDraftTimers } = useComposerDrafts({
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
    const beforePendingIds = new Set(
      state.sessionId ? submissions.pending(state.sessionId).map((item) => item.requestId) : []
    );
    const rollbackSnapshot: ComposerDraftRollback = {
      html: input.root.innerHTML,
      text,
      attachments: [...attachments]
    };
    const optimisticClear = Boolean(state._editTarget == null && state.modelReady());
    submittingRef.current = true;
    submittingEpochRef.current = state.sessionEpoch;
    // 发送与排队统一走 0ms 乐观清空（含新建会话与带附件消息），避免提交后内容滞留输入框；失败时原样回滚。
    if (!optimisticClear) setSubmitting(true);
    if (optimisticClear) {
      draftFilesRef.current.clear();
      input.setText('');
      cancelDraftTimers();
      dropDraft(localStore, state.sessionId);
      dropDraftSnapshot(localStore, state.sessionId);
      if (!state.sessionId) {
        dropDraft(localStore, null);
        dropDraftSnapshot(localStore, null);
      }
      syncDraftState();
    }
    let sent;
    try {
      if (state._editTarget != null) {
        sent = await state.resendMessage(state._editTarget, outgoingText, attachments, imagePositions);
        if (sent) useStore.setState({ _editTarget: null });
      } else {
        sent = await state.submitInput(outgoingText, attachments, imagePositions, { rollback: rollbackSnapshot });
      }
      const latest = useStore.getState();
      const sameSession = latest.sessionEpoch === state.sessionEpoch
        && (latest.sessionId === state.sessionId || !state.sessionId);
      if (sent !== true) {
        if (latest.ui.workspaceConflict) return;
        const newlyPending = Boolean(
          latest.sessionId && submissions.pending(latest.sessionId).some((item) => !beforePendingIds.has(item.requestId))
        );
        if (newlyPending) return;
        if (optimisticClear && sameSession) {
          latest.composerApi?.restoreDraftSnapshot?.(rollbackSnapshot);
        }
        return;
      }
      if (sameSession) {
        if (!optimisticClear) {
          if (input.getText() === text) {
            draftFilesRef.current.clear();
            input.setText('');
          } else {
            input.restoreAttachments([]);
          }
        }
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
    if (!input || !runId || steerPending || input.attachmentIds().length || pendingFilesRef.current || submittingRef.current) return;
    const text = input.getText();
    if (!text.trim()) return;
    const state = useStore.getState();
    const outgoingText = expandSmartContextMentions(text, state);
    if (!state.running || state.steering || state.runId !== runId) return;
    const baseline = countSteeredRows(state.thread?.rows, outgoingText);
    const ownerSession = state.sessionId;
    const ownerEpoch = state.sessionEpoch;
    const sent = await state.steer(outgoingText, []);
    const current = useStore.getState();
    if (current.sessionId !== ownerSession || current.sessionEpoch !== ownerEpoch) return;
    if (!sent || !inputRef.current) return;
    // 等待接口期间用户可能已经开始下一段输入或添加附件。
    if (inputRef.current.getText() === text && !inputRef.current.attachmentIds().length && !pendingFilesRef.current) {
      inputRef.current.setText('');
      draftFilesRef.current.clear();
      writeDraft(localStore, current.sessionId, '');
      dropDraftSnapshot(localStore, current.sessionId);
    }
    setSteerPending({ runId, epoch: ownerEpoch, text, sent: outgoingText, baseline });
    current.showNotice('纠正已提交，等待本轮在安全点应用。');
  }

  useEffect(() => {
    if (!steerPending) return;
    if (sessionEpoch !== steerPending.epoch) {
      setSteerPending(null);
      return;
    }
    const state = useStore.getState();
    if (steeredCount > steerPending.baseline) {
      state.showNotice('纠正已应用。');
      setSteerPending(null);
      return;
    }
    if (runId === steerPending.runId && running) return;
    setSteerPending(null);
    const input = inputRef.current;
    const text = steerPending.text;
    if (input && !input.getText().trim()) {
      input.replaceText(text);
      writeDraft(localStore, state.sessionId, text);
      state.showNotice('本轮已结束，纠正可能未被应用。内容已放回输入框。');
    } else {
      state.showNotice('本轮已结束，纠正可能未被应用。当前草稿已保留。', {
        label: '取回纠正',
        onAction: () => {
          if (useStore.getState().sessionEpoch === steerPending.epoch) inputRef.current?.appendText('\n' + text);
        }
      });
    }
  }, [runId, running, sessionEpoch, steeredCount, steerPending]);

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

  const ghostVisible = Boolean(
    ghostSuggestion && !hasDraftText && attachmentCount === 0 && !running && editTarget == null && !suggestions.open
  );

  function onComposerKeydown(event: React.KeyboardEvent<HTMLDivElement>) {
    // 中文输入法组字期间的回车不是发送
    if (event.nativeEvent.isComposing || event.keyCode === 229) return;
    if (suggestions.handleKeyDown(event)) return;
    if (
      ghostVisible
      && !event.shiftKey && !event.metaKey && !event.ctrlKey && !event.altKey && !event.repeat
      && (event.key === 'Tab' || event.key === 'ArrowRight')
    ) {
      const input = inputRef.current;
      if (input) {
        event.preventDefault();
        const accepted = ghostSuggestion;
        setGhostSuggestion('');
        input.setText(accepted);
        syncDraftState();
        input.focusEnd?.();
        return;
      }
    }
    if (
      event.key === 'Escape'
      && !event.repeat && !event.shiftKey && !event.metaKey && !event.ctrlKey && !event.altKey
    ) {
      const modalOpen = hasVisibleOverlay();
      if (editTarget != null && !modalOpen) {
        event.preventDefault();
        event.stopPropagation();
        useStore.setState({ _editTarget: null });
        useStore.getState().showNotice('已退出历史消息编辑，当前内容保留为草稿。');
        return;
      }
      const emptyNow = !(inputRef.current?.getText() || '').trim() && (inputRef.current?.attachmentIds?.()?.length || 0) === 0;
      if (emptyNow && !running && editTarget == null && hasUserMessages && !modalOpen) {
        const now = Date.now();
        if (now - lastEmptyEscAtRef.current <= 450) {
          lastEmptyEscAtRef.current = 0;
          event.preventDefault();
          event.stopPropagation();
          useStore.getState().setUi({ rewindMenuOpen: true });
          return;
        }
        lastEmptyEscAtRef.current = now;
      }
    }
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
    if (
      shouldAltEnterSteer({
        key: event.key,
        altKey: event.altKey,
        shiftKey: event.shiftKey,
        metaKey: event.metaKey,
        ctrlKey: event.ctrlKey,
        altGraph: event.getModifierState?.('AltGraph'),
        composing: Boolean(event.nativeEvent.isComposing || event.keyCode === 229),
        running,
        hasRunId: Boolean(runId),
        hasText: Boolean((inputRef.current?.getText() || '').trim()),
        attachmentCount: inputRef.current?.attachmentIds?.()?.length || 0,
        editing: editTarget != null,
      })
    ) {
      event.preventDefault();
      if (!event.repeat) void steerCurrent();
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

  const sendKeyHint = sendKey === 'mod-enter' ? `${modifierKey}+Enter` : 'Enter';
  const correction = resolveSteerEntry({
    running: running && Boolean(runId) && !activeSlashMode,
    editing: editTarget != null,
    hasText: hasDraftText,
    attachmentCount,
    steering,
    pending: Boolean(steerPending)
  });
  let sendTitle = `${sendAction.label} (${sendKeyHint} · Shift+Tab 切模式)`;
  if (sendAction.stop) {
    sendTitle = sendAction.title;
  } else if (running) {
    sendTitle = `${sendAction.label} (${sendKeyHint} 排队 · Alt+Enter 纠正本轮 · Shift+Tab 切模式)`;
  }
  const defaultSendShortcut = sendKey === 'mod-enter' ? 'Control+Enter Meta+Enter' : 'Enter';
  const sendShortcut = sendAction.stop ? 'Escape' : defaultSendShortcut;

  return (
    <div className="composer-wrap conversation-composer">
      <ComposerDocksHost
        sessionId={sessionId}
        editTarget={editTarget}
        onClearEditTarget={() => {
          useStore.setState({ _editTarget: null });
          inputRef.current?.focus();
        }}
        onCancelEdit={() => {
          useStore.setState({ _editTarget: null });
          const state = useStore.getState();
          draftFilesRef.current.clear();
          inputRef.current?.setText('');
          cancelDraftTimers();
          dropDraft(localStore, state.sessionId);
          dropDraftSnapshot(localStore, state.sessionId);
          syncDraftState();
          inputRef.current?.focus();
        }}
      />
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
        <div className="composer-input-shell">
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
            data-ghost-active={ghostVisible ? 'true' : undefined}
            data-placeholder={executionMode === 'plan' ? '只读分析模式：提问、排查或规划方案，不会修改文件' : '描述任务，@ 引用文件，/ 快捷指令'}
            onInput={suggestions.onInput}
            onCompositionEnd={suggestions.onInput}
            onKeyDown={onComposerKeydown}
            onBlur={suggestions.clearSuggestions}
          />
          {correction.visible && (
            <ActionButton
              id="steer-current"
              aria-keyshortcuts="Alt+Enter"
              variant="ghost"
              size="xs"
              label={correction.label}
              title={correction.title}
              disabled={correction.disabled || pendingFiles > 0 || submitting || voiceBusy || cancelling || pausing}
              onClick={() => void steerCurrent()}
            />
          )}
          {ghostVisible && (
            <div id="composer-ghost-hint" className="composer-ghost-hint" aria-hidden="true">
              <span className="composer-ghost-text">{ghostSuggestion}</span>
              <span className="composer-ghost-kbd">Tab</span>
            </div>
          )}
        </div>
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
          sendAction={sendAction}
          sendTitle={sendTitle}
          sendShortcut={sendShortcut}
          voiceFeedbackRef={voiceFeedbackRef}
          openContextRef={openContextRef}
          onAddFiles={addFiles}
          onClearSuggestions={suggestions.clearSuggestions}
          onTriggerSlash={triggerSlashMenu}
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
