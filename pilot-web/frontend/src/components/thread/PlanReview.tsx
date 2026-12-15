import { memo, useCallback, useEffect, useMemo, useRef, useState } from 'react';
import type { PlanRow } from '../../types/thread.js';
import { useStore } from '../../store.js';
import { errorInfo } from '../../lib/errors.js';
import { isImeComposing } from '../../lib/ime-guard.js';
import {
  findPendingPlanApproval,
  formatCommentSubmitShortcut,
  shouldSubmitCommentOnKeyDown
} from '../../lib/artifact-comments.js';
import {
  PLAN_APPROVE_EXECUTE_PROMPT,
  extractMarkdownPlanSteps,
  formatPlanReviewFeedback,
  normalizePlanAnnotation,
  planStepKey,
  type PlanAnnotationAction,
  type PlanStepAnnotation
} from '../../lib/plan-review.js';
import { Icon } from '../Icon.jsx';
import { ActionButton, IconActionButton, StatusPill } from '../ui/index.js';
import { ProcessChevron, isSummaryClick } from './process-helpers.js';

export interface PlanAnnotationsController {
  annotations: Record<string, PlanStepAnnotation>;
  ordered: PlanStepAnnotation[];
  editingKey: string | null;
  draftAction: PlanAnnotationAction;
  draftComment: string;
  setDraftAction: (action: PlanAnnotationAction) => void;
  setDraftComment: (comment: string) => void;
  openEditor: (stepIndex: number, stepText: string) => void;
  closeEditor: () => void;
  saveEditor: (stepIndex: number, stepText: string) => boolean;
  removeAnnotation: (key: string) => void;
  clearAll: () => void;
}

const PLAN_STATUS_LABELS: Readonly<Record<string, string>> = {
  completed: '已完成', done: '已完成', in_progress: '进行中', doing: '进行中',
  running: '进行中', blocked: '已阻塞', skipped: '已跳过', failed: '受阻', pending: '未开始'
};

function annotateButtonLabel(annotation: PlanStepAnnotation | undefined, emptyLabel: string): string {
  if (!annotation) return emptyLabel;
  return annotation.action === 'skip' ? '已标跳过' : '已批注';
}

function planStatusTone(status?: string) {
  if (status === 'completed' || status === 'done') return 'completed';
  if (status === 'in_progress' || status === 'doing' || status === 'running') return 'in_progress';
  if (status === 'blocked' || status === 'failed') return 'blocked';
  if (status === 'skipped') return 'skipped';
  return 'pending';
}

function planStatusLabel(status?: string) {
  return (status && PLAN_STATUS_LABELS[status]) || '未开始';
}

export function usePlanAnnotations(scopeKey: string, validKeys?: readonly string[]): PlanAnnotationsController {
  const [annotations, setAnnotations] = useState<Record<string, PlanStepAnnotation>>({});
  const [editingKey, setEditingKey] = useState<string | null>(null);
  const [draftAction, setDraftAction] = useState<PlanAnnotationAction>('revise');
  const [draftComment, setDraftComment] = useState('');
  const validKeySignature = validKeys ? validKeys.join('\u001f') : '';

  const resetDraft = useCallback(() => {
    setEditingKey(null);
    setDraftAction('revise');
    setDraftComment('');
  }, []);

  useEffect(() => { setAnnotations({}); resetDraft(); }, [scopeKey, resetDraft]);

  // 当同一 plan row 原地更新步骤文本时，立刻剪除不再匹配的幽灵批注并关闭失效编辑器。
  useEffect(() => {
    if (!validKeys) return;
    const allowed = new Set(validKeys);
    setAnnotations((prev) => {
      let changed = false;
      const next: Record<string, PlanStepAnnotation> = {};
      for (const [key, value] of Object.entries(prev)) {
        if (allowed.has(key)) next[key] = value;
        else changed = true;
      }
      return changed ? next : prev;
    });
    setEditingKey((current) => (current && !allowed.has(current) ? null : current));
  }, [validKeySignature]);

  const openEditor = useCallback((stepIndex: number, stepText: string) => {
    const key = planStepKey(stepIndex, stepText);
    setEditingKey((current) => (current === key ? null : key));
    const existing = annotations[key];
    setDraftAction(existing?.action ?? 'revise');
    setDraftComment(existing?.comment ?? '');
  }, [annotations]);

  const saveEditor = useCallback((stepIndex: number, stepText: string) => {
    const normalized = normalizePlanAnnotation({ stepIndex, stepText, action: draftAction, comment: draftComment });
    if (!normalized) return false;
    const key = planStepKey(stepIndex, stepText);
    setAnnotations((prev) => ({ ...prev, [key]: normalized }));
    resetDraft();
    return true;
  }, [draftAction, draftComment, resetDraft]);

  const removeAnnotation = useCallback((key: string) => {
    setAnnotations((prev) => {
      if (!(key in prev)) return prev;
      const next = { ...prev };
      delete next[key];
      return next;
    });
    setEditingKey((current) => (current === key ? null : current));
  }, []);

  const clearAll = useCallback(() => { setAnnotations({}); resetDraft(); }, [resetDraft]);
  const ordered = useMemo(() => Object.values(annotations).sort((a, b) => a.stepIndex - b.stepIndex), [annotations]);

  return {
    annotations, ordered, editingKey, draftAction, draftComment,
    setDraftAction, setDraftComment, openEditor, closeEditor: resetDraft, saveEditor, removeAnnotation, clearAll
  };
}

/** 行内步骤批注输入框：零弹窗，带 IME 防误触、Enter / Cmd+Enter 保存与 Esc 安全隔离（绝不触发取消任务）。 */
export function PlanStepAnnotationEditor({
  stepIndex, stepText, hasExisting, action, comment,
  onActionChange, onCommentChange, onSave, onCancel, onRemove
}: {
  stepIndex: number;
  stepText: string;
  hasExisting: boolean;
  action: PlanAnnotationAction;
  comment: string;
  onActionChange: (action: PlanAnnotationAction) => void;
  onCommentChange: (value: string) => void;
  onSave: () => void;
  onCancel: () => void;
  onRemove: () => void;
}) {
  const inputRef = useRef<HTMLInputElement>(null);
  const composingRef = useRef(false);
  useEffect(() => { inputRef.current?.focus(); }, []);
  const canSave = action === 'skip' || Boolean(comment.trim());

  return (
    <div
      className="plan-annotate-editor"
      role="group"
      aria-label={`批注第 ${stepIndex + 1} 步`}
      onKeyDown={(event) => {
        if (event.key === 'Escape' && !isImeComposing(event) && !composingRef.current) {
          event.preventDefault();
          event.stopPropagation();
          onCancel();
        }
      }}
    >
      <div className="plan-annotate-modes" role="radiogroup" aria-label="批注类型">
        <ActionButton variant="subtle" size="xs" role="radio" aria-checked={action === 'revise'} className={`plan-annotate-chip${action === 'revise' ? ' is-active' : ''}`} label="需调整" onClick={() => onActionChange('revise')} />
        <ActionButton variant="subtle" size="xs" role="radio" aria-checked={action === 'skip'} className={`plan-annotate-chip${action === 'skip' ? ' is-active' : ''}`} label="跳过此步" onClick={() => onActionChange('skip')} />
      </div>
      <input
        ref={inputRef}
        type="text"
        className="plan-annotate-input"
        value={comment}
        placeholder={action === 'skip' ? '可选：说明跳过原因…' : `说明第 ${stepIndex + 1} 步「${stepText.slice(0, 24)}」的修订意见…`}
        aria-label={`第 ${stepIndex + 1} 步批注内容`}
        onChange={(event) => onCommentChange(event.target.value)}
        onCompositionStart={() => { composingRef.current = true; }}
        onCompositionEnd={() => { composingRef.current = false; }}
        onKeyDown={(event) => {
          if (isImeComposing(event) || composingRef.current) {
            if (event.key === 'Enter') event.preventDefault();
            return;
          }
          if (event.key === 'Enter' || shouldSubmitCommentOnKeyDown(event, composingRef.current)) {
            event.preventDefault();
            if (canSave) onSave();
          }
        }}
      />
      <div className="plan-annotate-editor-actions">
        <ActionButton size="sm" variant="primary" label="保存批注" disabled={!canSave} onClick={onSave} />
        {hasExisting && <ActionButton size="sm" variant="ghost" label="移除" onClick={onRemove} />}
        <ActionButton size="sm" variant="ghost" label="取消" onClick={onCancel} />
      </div>
    </div>
  );
}

function PlanStepAnnotationBlock({
  stepIndex, stepText, stepKey, ctrl
}: {
  stepIndex: number;
  stepText: string;
  stepKey: string;
  ctrl: PlanAnnotationsController;
}) {
  const annotation = ctrl.annotations[stepKey];
  if (ctrl.editingKey === stepKey) {
    return (
      <PlanStepAnnotationEditor
        stepIndex={stepIndex}
        stepText={stepText}
        hasExisting={Boolean(annotation)}
        action={ctrl.draftAction}
        comment={ctrl.draftComment}
        onActionChange={ctrl.setDraftAction}
        onCommentChange={ctrl.setDraftComment}
        onSave={() => ctrl.saveEditor(stepIndex, stepText)}
        onCancel={ctrl.closeEditor}
        onRemove={() => ctrl.removeAnnotation(stepKey)}
      />
    );
  }
  if (!annotation) return null;
  return (
    <div className="plan-annotation-pill">
      <span className="plan-annotation-tag">{annotation.action === 'skip' ? '跳过' : '修订'}</span>
      <span className="plan-annotation-body">{annotation.comment || '跳过此步骤'}</span>
      <IconActionButton variant="ghost" size="xs" className="plan-annotation-del" label={`移除第 ${stepIndex + 1} 步批注`} icon={<Icon name="close" />} onClick={() => ctrl.removeAnnotation(stepKey)} />
    </div>
  );
}

/** 共享 Plan 评审操作条：批准执行、带修改意见打回、展开全文与逐项批注闭环，自动衔接挂起计划审批。 */
export function PlanReviewBar({
  annotations, canApprove, disabled = false, fullExpanded = false, onToggleFull, onClear, onSubmitted
}: {
  annotations: readonly PlanStepAnnotation[];
  canApprove: boolean;
  disabled?: boolean;
  fullExpanded?: boolean;
  onToggleFull?: () => void;
  onClear: () => void;
  onSubmitted: () => void;
}) {
  const [busy, setBusy] = useState(false);
  const [rejectOpen, setRejectOpen] = useState(false);
  const [rejectNote, setRejectNote] = useState('');
  const rejectComposingRef = useRef(false);
  const rejectInputRef = useRef<HTMLInputElement>(null);
  const count = annotations.length;
  useEffect(() => {
    if (rejectOpen) rejectInputRef.current?.focus();
  }, [rejectOpen]);
  if (!canApprove && count === 0) return null;

  const approveAndExecute = async () => {
    if (busy || disabled) return;
    setBusy(true);
    const state = useStore.getState();
    const prevMode = state.ui.executionMode;
    const pendingPlan = state.sessionId ? findPendingPlanApproval(state, state.sessionId) : null;
    let sent = false;
    try {
      state.setUi({ executionMode: 'act' });
      sent = pendingPlan
        ? Boolean(await state.resolveApproval(pendingPlan.callId, true))
        : Boolean(await state.submitInput(PLAN_APPROVE_EXECUTE_PROMPT, [], [], { mode: 'act' }));
      if (sent) {
        setRejectOpen(false);
        setRejectNote('');
        onSubmitted();
        useStore.getState().showNotice('已批准方案，开始逐步实施');
      }
    } catch (failure) {
      useStore.getState().showNotice(errorInfo(failure).message || '启动执行失败，请重试');
    } finally {
      if (!sent) useStore.getState().setUi({ executionMode: prevMode });
      setBusy(false);
    }
  };

  const sendRevision = async (message: string, execute: boolean, notice: string) => {
    const clean = message.trim();
    if (busy || disabled || !clean) return false;
    setBusy(true);
    const state = useStore.getState();
    const prevMode = state.ui.executionMode;
    const targetMode = execute ? 'act' : 'plan';
    const pendingPlan = !execute && state.sessionId ? findPendingPlanApproval(state, state.sessionId) : null;
    let sent = false;
    try {
      state.setUi({ executionMode: targetMode });
      sent = pendingPlan
        ? Boolean(await state.resolveApproval(pendingPlan.callId, false, undefined, clean))
        : Boolean(await state.submitInput(clean, [], [], { mode: targetMode }));
      if (sent) {
        setRejectOpen(false);
        setRejectNote('');
        onSubmitted();
        useStore.getState().showNotice(notice);
      }
    } catch (failure) {
      useStore.getState().showNotice(errorInfo(failure).message || '发送修改意见失败，请重试');
    } finally {
      if (!sent) useStore.getState().setUi({ executionMode: prevMode });
      setBusy(false);
    }
    return sent;
  };

  const sendAnnotations = (execute: boolean) => {
    const message = formatPlanReviewFeedback(annotations, { execute });
    void sendRevision(message, execute, execute ? '已带批注开始执行' : `已发送 ${count} 条批注请求修订方案`);
  };

  const submitRejectNote = () => {
    const trimmed = rejectNote.trim();
    if (!trimmed) return;
    void sendRevision(`请先不要修改文件，按以下修改意见调整方案后再给我确认：\n- ${trimmed}`, false, '已带修改意见打回方案');
  };

  const fillDraft = (customText?: string) => {
    const state = useStore.getState();
    const composer = state.composerApi;
    if (!composer) { state.showNotice('当前无法填入输入框'); return; }
    let text = '请针对上述方案做如下调整：\n- ';
    if (customText && customText.trim()) text = `请针对上述方案做如下调整：\n- ${customText.trim()}`;
    else if (count > 0) text = formatPlanReviewFeedback(annotations, { execute: false });
    if (!composer.getText().trim()) composer.setText(text);
    else composer.appendText(`\n${text}`);
    composer.focus();
    setRejectOpen(false);
    setRejectNote('');
    if (count > 0) {
      onClear();
      state.showNotice(`已将 ${count} 条批注填入草稿，可继续补充后发送`);
    }
  };

  return (
    <div className="plan-review-bar" role="region" aria-label="方案评审操作">
      <div className="plan-review-summary">
        {count > 0 ? (
          <>
            <StatusPill className="plan-review-badge" tone="info" size="sm">已收集 {count} 条批注</StatusPill>
            <ActionButton variant="ghost" size="xs" className="plan-review-clear" disabled={busy || disabled} label="清空" onClick={onClear} />
          </>
        ) : (
          <span className="plan-review-hint">方案待确认 · 可逐项批注、带修改意见打回或直接批准执行</span>
        )}
      </div>
      <div className="plan-review-actions">
        {onToggleFull && <ActionButton size="sm" variant="ghost" label={fullExpanded ? '收起全文' : '展开全文'} onClick={onToggleFull} />}
        {count > 0 ? (
          <>
            <ActionButton size="sm" variant="ghost" label="填入草稿" disabled={busy || disabled} onClick={() => fillDraft()} />
            {canApprove && <ActionButton size="sm" variant="secondary" label="带批注执行" disabled={busy || disabled} onClick={() => sendAnnotations(true)} />}
            <ActionButton size="sm" variant="primary" label="发送批注修订" loading={busy} loadingLabel="发送中" disabled={disabled} onClick={() => sendAnnotations(false)} />
          </>
        ) : (
          <>
            <ActionButton size="sm" variant="secondary" label={rejectOpen ? '收起意见框' : '带修改意见打回'} disabled={busy || disabled} onClick={() => setRejectOpen((open) => !open)} />
            <ActionButton size="sm" variant="primary" label="批准并按此执行" loading={busy} loadingLabel="启动执行" disabled={disabled} onClick={() => { void approveAndExecute(); }} />
          </>
        )}
      </div>
      {rejectOpen && count === 0 && (
        <div
          className="plan-annotate-editor"
          role="group"
          aria-label="计划修改意见"
          onKeyDown={(event) => {
            if (event.key === 'Escape' && !isImeComposing(event) && !rejectComposingRef.current) {
              event.preventDefault();
              event.stopPropagation();
              setRejectOpen(false);
            }
          }}
        >
          <input
            ref={rejectInputRef}
            type="text"
            className="plan-annotate-input"
            aria-label="计划修改意见内容"
            placeholder={`说明需要调整的步骤、范围或验证方式（Enter 或 ${formatCommentSubmitShortcut()} 提交）…`}
            value={rejectNote}
            disabled={busy || disabled}
            onChange={(event) => setRejectNote(event.target.value)}
            onCompositionStart={() => { rejectComposingRef.current = true; }}
            onCompositionEnd={() => { rejectComposingRef.current = false; }}
            onKeyDown={(event) => {
              if (isImeComposing(event) || rejectComposingRef.current) {
                if (event.key === 'Enter') event.preventDefault();
                return;
              }
              if (event.key === 'Enter' || shouldSubmitCommentOnKeyDown(event, rejectComposingRef.current)) {
                event.preventDefault();
                submitRejectNote();
              }
            }}
          />
          <div className="plan-annotate-editor-actions">
            <ActionButton size="sm" variant="primary" label="提交修改意见" disabled={busy || disabled || !rejectNote.trim()} onClick={submitRejectNote} />
            <ActionButton size="sm" variant="ghost" label="填入输入框" disabled={busy || disabled} onClick={() => fillDraft(rejectNote)} />
            <ActionButton size="sm" variant="ghost" label="取消" disabled={busy} onClick={() => setRejectOpen(false)} />
          </div>
        </div>
      )}
    </div>
  );
}

/** Plan 模式下无结构化卡片时，直接融入最新方案回复底部的评审与逐项批注条（零弹窗）。 */
export const PlanReplyReview = memo(function PlanReplyReview({
  scopeKey, text, disabled = false
}: { scopeKey: string; text: string; disabled?: boolean }) {
  const steps = useMemo(() => extractMarkdownPlanSteps(text), [text]);
  const stepKeys = useMemo(() => steps.map((step, index) => planStepKey(index, step)), [steps]);
  const [stepsExpanded, setStepsExpanded] = useState(false);
  const ctrl = usePlanAnnotations(scopeKey, stepKeys);
  useEffect(() => { setStepsExpanded(false); }, [scopeKey]);

  return (
    <section className="plan-reply-review" aria-label="方案评审">
      {steps.length > 0 && (
        <div className="plan-reply-steps-wrap">
          <ActionButton variant="ghost" size="sm" className="plan-reply-steps-toggle" aria-expanded={stepsExpanded} onClick={() => setStepsExpanded((open) => !open)}>
            <span className="plan-reply-steps-inner">
              <Icon name="edit" />
              <span>按步骤批注修订（{steps.length} 步）</span>
              {ctrl.ordered.length > 0 && <StatusPill className="plan-review-badge" tone="info" size="sm">{ctrl.ordered.length} 条</StatusPill>}
              <Icon name="chevron" className={`plan-reply-chevron${stepsExpanded ? ' is-open' : ''}`} />
            </span>
          </ActionButton>
          {stepsExpanded && (
            <ol className="plan-reply-steps-list">
              {steps.map((step, index) => {
                const key = planStepKey(index, step);
                const annotation = ctrl.annotations[key];
                return (
                  <li key={key} className={`plan-reply-step${annotation ? ' is-annotated' : ''}`}>
                    <div className="plan-reply-step-row">
                      <span className="plan-index tabular-nums">{index + 1}</span>
                      <span className="plan-reply-step-text">{step}</span>
                      <ActionButton variant="ghost" size="xs" className={`plan-annotate-trigger${annotation ? ' is-annotated' : ''}`} aria-expanded={ctrl.editingKey === key} label={annotateButtonLabel(annotation, '批注修订')} onClick={() => ctrl.openEditor(index, step)} />
                    </div>
                    <PlanStepAnnotationBlock stepIndex={index} stepText={step} stepKey={key} ctrl={ctrl} />
                  </li>
                );
              })}
            </ol>
          )}
        </div>
      )}
      <PlanReviewBar
        annotations={ctrl.ordered}
        canApprove
        disabled={disabled}
        fullExpanded={stepsExpanded}
        onToggleFull={steps.length > 0 ? () => setStepsExpanded((open) => !open) : undefined}
        onClear={ctrl.clearAll}
        onSubmitted={ctrl.clearAll}
      />
    </section>
  );
});

/** 固定展示的执行计划卡：支持按步骤行内批注修订、展开全文与一键批准执行。 */
export const PlanCard = memo(function PlanCard({ row }: { row: PlanRow }) {
  const running = useStore((state) => state.running);
  const sessionId = useStore((state) => state.sessionId);
  const executionMode = useStore((state) => (state.ui.executionMode === 'plan' ? 'plan' : 'act'));
  const items = useMemo(() => (row.items || []).filter((item) => (item.step || item.text || '').trim()), [row.items]);
  const stepKeys = useMemo(() => items.map((item, index) => planStepKey(index, (item.step || item.text || '').trim())), [items]);
  const scopeKey = `${sessionId || 'draft'}:${row.key}`;
  const ctrl = usePlanAnnotations(scopeKey, stepKeys);
  const [userOpen, setUserOpen] = useState<boolean | null>(null);
  const [fullExpanded, setFullExpanded] = useState(false);

  useEffect(() => { setUserOpen(null); setFullExpanded(false); }, [scopeKey]);

  if (!items.length) return null;
  const done = items.filter((item) => item.status === 'completed' || item.status === 'done').length;
  const finished = items.length > 0 && done === items.length;
  const pct = Math.round((done / items.length) * 100);
  const activeItem = !finished
    ? (items.find((item) => planStatusTone(item.status) === 'in_progress')
      || items.find((item) => planStatusTone(item.status) === 'blocked')
      || items.find((item) => planStatusTone(item.status) === 'pending'))
    : null;
  const activeStep = activeItem ? (activeItem.step || activeItem.text || '').trim() : '';
  const canReview = !running && (executionMode === 'plan' || !finished);
  const defaultOpen = !finished && ((executionMode === 'plan' && !running) || (running && items.length <= 4));
  const open = userOpen ?? defaultOpen;
  const expandableFull = items.length > 3 || items.some((item) => Boolean(item.note || item.verification));

  return (
    <aside className={`plan-card${finished ? ' is-complete' : ''}${executionMode === 'plan' && !finished ? ' is-plan-review' : ''}`}>
      <details open={open} onClick={(event) => { if (isSummaryClick(event)) setUserOpen(!open); }}>
        <summary className="plan-head">
          <span className="plan-title">{executionMode === 'plan' && !finished ? '待确认方案' : '执行计划'}</span>
          <span className="plan-mini-bar" aria-hidden="true"><i style={{ width: `${pct}%` }} /></span>
          <span className="plan-progress tabular-nums">{items.length ? `${done}/${items.length}` : ''}</span>
          {ctrl.ordered.length > 0 && <StatusPill className="plan-review-badge" tone="info" size="sm">{ctrl.ordered.length} 条批注</StatusPill>}
          {activeStep && <span className="plan-current" title={activeStep}>{activeStep}</span>}
          <span className="process-chevron" aria-hidden="true"><ProcessChevron /></span>
        </summary>
        {open && (
          <>
            {!finished && <div className="plan-bar" aria-hidden="true"><i style={{ width: `${pct}%` }} /></div>}
            <ol className="plan-list" style={fullExpanded ? { maxHeight: 'none', overflowY: 'visible' } : undefined}>
              {items.map((item, index) => {
                const tone = planStatusTone(item.status);
                const stepText = (item.step || item.text || '').trim();
                const key = planStepKey(index, stepText);
                const annotation = ctrl.annotations[key];
                return (
                  <li key={index} className={`plan-item is-${tone}${annotation ? ' is-annotated' : ''}`}>
                    <span className="plan-index tabular-nums">{index + 1}</span>
                    <span className="plan-text" title={item.note || undefined}>{stepText}</span>
                    <span className={`plan-status is-${tone}`}>{planStatusLabel(item.status)}</span>
                    {canReview && (
                      <ActionButton
                        variant="ghost"
                        size="xs"
                        className={`plan-annotate-trigger${annotation ? ' is-annotated' : ''}`}
                        aria-expanded={ctrl.editingKey === key}
                        aria-label={`批注第 ${index + 1} 步`}
                        onClick={(event) => { event.stopPropagation(); ctrl.openEditor(index, stepText); }}
                      >
                        {annotateButtonLabel(annotation, '批注')}
                      </ActionButton>
                    )}
                    {item.verification && <span className="plan-note" title="步骤验证方式">验证：{item.verification}</span>}
                    {item.note && <span className="plan-note">{item.note}</span>}
                    <PlanStepAnnotationBlock stepIndex={index} stepText={stepText} stepKey={key} ctrl={ctrl} />
                  </li>
                );
              })}
            </ol>
            {canReview && (
              <PlanReviewBar
                annotations={ctrl.ordered}
                canApprove={executionMode === 'plan'}
                disabled={running}
                fullExpanded={fullExpanded}
                onToggleFull={expandableFull ? () => setFullExpanded((expanded) => !expanded) : undefined}
                onClear={ctrl.clearAll}
                onSubmitted={ctrl.clearAll}
              />
            )}
          </>
        )}
      </details>
    </aside>
  );
});
