import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import type { PendingQuestion } from '../../types/thread.js';
import { useStore } from '../../store.js';
import {
  defaultQuestionOptionIndex,
  parseQuestionOption,
  questionChoice,
  resolveQuestionKeyAction
} from '../../lib/tool-meta.js';
import { altShortcut, isModalBlockingShortcuts } from '../../lib/interaction.js';
import { Icon } from '../Icon.jsx';
import { ActionButton, StatusPill } from '../ui/index.js';
import { DockMetaBadges, isTypingElement, useExpiryTick, useImeEnterGuard } from './dock-helpers.js';

function isInteractiveControlElement(target: EventTarget | null): boolean {
  const el = target instanceof HTMLElement ? target : null;
  if (!el) return false;
  return Boolean(el.closest('button, a[href], summary, [role="button"], [role="menuitem"], [role="menuitemradio"], [role="option"], [role="tab"]'));
}

function isMenuBlockingShortcuts(): boolean {
  return Array.from(document.querySelectorAll<HTMLElement>('[data-workbench-menu-open], [role="menu"]'))
    .some((el) => {
      if (el.getClientRects().length === 0 || el.closest('details:not([open])')) return false;
      const style = getComputedStyle(el);
      return style.visibility !== 'hidden' && style.display !== 'none' && style.pointerEvents !== 'none';
    });
}

export function QuestionDock() {
  const pending = useStore((state) => state.pendingQuestions);
  const answerQuestion = useStore((state) => state.answerQuestion);
  const entries = Object.values(pending || {});
  const [activeIndex, setActiveIndex] = useState(0);
  useExpiryTick(entries.some((item) => item.expiresAt != null));

  useEffect(() => {
    if (activeIndex >= entries.length && entries.length > 0) setActiveIndex(entries.length - 1);
    else if (entries.length === 0 && activeIndex !== 0) setActiveIndex(0);
  }, [activeIndex, entries.length]);

  const submitAnswer = useCallback(
    (callId: string, choice: string) => answerQuestion(callId, choice),
    [answerQuestion]
  );

  if (!entries.length) return null;

  const safeIndex = Math.min(activeIndex, entries.length - 1);
  const activeItem = entries[safeIndex];
  const now = Date.now();
  return (
    <section id="question-dock" className="question-dock" aria-label="等待你的选择">
      {entries.length > 1 && (
        <div className="question-pager" role="navigation" aria-label="切换待回答问题">
          <span className="question-pager-label">共 {entries.length} 个问题 · 当前第 {safeIndex + 1} 题</span>
          <div className="question-pager-actions">
            <ActionButton size="xs" variant="ghost" label="上一题" disabled={safeIndex <= 0} onClick={() => setActiveIndex((i) => Math.max(0, i - 1))} />
            <ActionButton size="xs" variant="ghost" label="下一题" disabled={safeIndex >= entries.length - 1} onClick={() => setActiveIndex((i) => Math.min(entries.length - 1, i + 1))} />
          </div>
        </div>
      )}
      <QuestionCard
        key={activeItem.callId}
        item={activeItem}
        index={safeIndex}
        total={entries.length}
        now={now}
        onSubmit={submitAnswer}
      />
    </section>
  );
}

function QuestionCard({
  item,
  index,
  total,
  now,
  onSubmit
}: {
  item: PendingQuestion;
  index: number;
  total: number;
  now: number;
  onSubmit: (callId: string, choice: string) => Promise<boolean>;
}) {
  const [custom, setCustom] = useState('');
  const ime = useImeEnterGuard();
  const cardRef = useRef<HTMLElement>(null);
  const optionRefs = useRef<Array<HTMLButtonElement | null>>([]);
  const customInputRef = useRef<HTMLInputElement>(null);
  const options = item.options || [];
  const rationales = item.rationales || [];
  const multiSelect = Boolean(item.multiSelect);
  const parsedOptions = useMemo(() => options.map((opt, idx) => {
    const parsed = parseQuestionOption(opt);
    const structuredRec = typeof item.recommendedIndex === 'number' && item.recommendedIndex === idx;
    return {
      ...parsed,
      recommended: structuredRec || parsed.recommended,
      rationale: rationales[idx] || ''
    };
  }), [options, item.recommendedIndex, rationales]);
  const initialSelected = useMemo(() => {
    if (typeof item.recommendedIndex === 'number' && item.recommendedIndex >= 0 && item.recommendedIndex < options.length) {
      return item.recommendedIndex;
    }
    return defaultQuestionOptionIndex(options);
  }, [item.recommendedIndex, options]);
  const [selectedIndex, setSelectedIndex] = useState(initialSelected);
  const [checkedIndices, setCheckedIndices] = useState<number[]>(() => (multiSelect ? [initialSelected] : []));
  const selectedIndexRef = useRef(selectedIndex);
  selectedIndexRef.current = selectedIndex;

  useEffect(() => {
    setSelectedIndex(initialSelected);
    setCheckedIndices(multiSelect ? [initialSelected] : []);
  }, [item.callId, initialSelected, multiSelect]);

  const toggleMultiIndex = useCallback((idx: number) => {
    setCheckedIndices((prev) => (prev.includes(idx) ? prev.filter((itemIdx) => itemIdx !== idx) : [...prev, idx].sort((a, b) => a - b)));
  }, []);

  const submitMultiChoice = useCallback(() => {
    if (!checkedIndices.length) return;
    const joined = checkedIndices.map((idx) => options[idx]).filter(Boolean).join('；');
    if (joined) void onSubmit(item.callId, joined);
  }, [checkedIndices, item.callId, onSubmit, options]);

  useEffect(() => {
    if (item.busy) return;
    const onKeyDown = (event: KeyboardEvent) => {
      if (event.defaultPrevented || ime.composingRef.current) return;
      const target = event.target;
      const inCard = Boolean(target instanceof Node && cardRef.current?.contains(target));
      const action = resolveQuestionKeyAction(event, {
        optionCount: options.length,
        selectedIndex: selectedIndexRef.current,
        inTypingTarget: isTypingElement(target),
        inQuestionCard: inCard,
        onInteractiveControl: isInteractiveControlElement(target),
        modalBlocked: isModalBlockingShortcuts() || isMenuBlockingShortcuts(),
        busy: Boolean(item.busy)
      });
      if (!action) return;
      if (action.type === 'blur-card') {
        event.preventDefault();
        event.stopPropagation();
        if (target instanceof HTMLElement) target.blur();
        return;
      }
      if (action.type === 'submit-index') {
        event.preventDefault();
        void onSubmit(item.callId, options[action.index]);
        return;
      }
      if (action.type === 'select-index' || action.type === 'move-index') {
        event.preventDefault();
        setSelectedIndex(action.index);
        optionRefs.current[action.index]?.focus();
        return;
      }
      if (action.type === 'confirm-selected') {
        event.preventDefault();
        void onSubmit(item.callId, options[action.index]);
      }
    };
    window.addEventListener('keydown', onKeyDown, true);
    return () => window.removeEventListener('keydown', onKeyDown, true);
  }, [item.busy, item.callId, onSubmit, options]);

  const quickAltHint = altShortcut('1-9');

  return (
    <article ref={cardRef} className="question-card" data-call-id={item.callId} aria-busy={Boolean(item.busy)}>
      <header className="question-head">
        <StatusPill tone="info" size="sm" className="question-badge">
          <Icon name="info" /> 需要你的选择
        </StatusPill>
        {item.stepHint && (
          <StatusPill tone="neutral" size="sm" className="question-step-pill">
            {item.stepHint}
          </StatusPill>
        )}
        {multiSelect && (
          <StatusPill tone="neutral" size="sm" className="question-step-pill">
            可多选
          </StatusPill>
        )}
        <div className="question-meta">
          <DockMetaBadges index={index} total={total} expiresAt={item.expiresAt} now={now} />
        </div>
      </header>
      <p className="question-title">{item.question}</p>
      {parsedOptions.length > 0 && (
        <ul className="question-options" aria-label="候选选项">
          {parsedOptions.map((option, optIndex) => {
            const selected = multiSelect ? checkedIndices.includes(optIndex) : optIndex === selectedIndex;
            const altAttr = optIndex < 9 ? `Alt+${optIndex + 1}` : undefined;
            const keyTip = optIndex < 9 ? `按 ${optIndex + 1} 勾选并按 Enter 确认，或 ${altShortcut(String(optIndex + 1))} 直选` : undefined;
            return (
              <li key={`${optIndex}:${option.raw}`}>
                <ActionButton
                  ref={(el) => { optionRefs.current[optIndex] = el; }}
                  variant="secondary"
                  size="md"
                  width="100%"
                  label={option.recommended ? `${option.label}（推荐）` : option.label}
                  aria-pressed={selected}
                  className={`question-option${selected ? ' is-selected' : ''}${option.recommended ? ' is-recommended' : ''}`}
                  data-selected={selected ? 'true' : undefined}
                  data-recommended={option.recommended ? 'true' : undefined}
                  disabled={Boolean(item.busy)}
                  title={keyTip}
                  aria-keyshortcuts={altAttr}
                  onFocus={() => setSelectedIndex(optIndex)}
                  onClick={() => (multiSelect ? toggleMultiIndex(optIndex) : void onSubmit(item.callId, option.raw))}
                >
                  <span className="ask-option-index" aria-hidden="true">{optIndex + 1}</span>
                  <span className="ask-option-body">
                    <span className="ask-option-text">{option.label}</span>
                    {option.recommended && <StatusPill tone="info" size="sm" className="ask-option-recommended">推荐</StatusPill>}
                    {option.rationale && <span className="ask-option-rationale">{option.rationale}</span>}
                  </span>
                  {selected && (
                    <span className="ask-option-confirm-hint" aria-hidden="true">
                      <Icon name="check" />
                      <span>{multiSelect ? '已选' : 'Enter'}</span>
                    </span>
                  )}
                </ActionButton>
              </li>
            );
          })}
        </ul>
      )}
      {multiSelect && parsedOptions.length > 0 && (
        <div className="question-multi-actions">
          <ActionButton
            size="sm"
            variant="primary"
            label={`确认提交已选（${checkedIndices.length} 项）`}
            disabled={!checkedIndices.length || Boolean(item.busy)}
            onClick={submitMultiChoice}
          />
        </div>
      )}
      <form
        className="question-form"
        onSubmit={(event) => {
          event.preventDefault();
          if (ime.composingRef.current || item.busy) return;
          const choice = questionChoice('', custom);
          if (!choice) return;
          void onSubmit(item.callId, choice);
        }}
      >
        <input
          ref={customInputRef}
          className="question-custom"
          value={custom}
          placeholder="都不是，自己填写…"
          aria-label="自己填写答案"
          disabled={Boolean(item.busy)}
          onChange={(event) => setCustom(event.target.value)}
          onCompositionStart={ime.inputProps.onCompositionStart}
          onCompositionEnd={ime.inputProps.onCompositionEnd}
          onKeyDown={(event) => {
            ime.inputProps.onKeyDown(event);
            if (event.defaultPrevented || event.nativeEvent.isComposing || event.keyCode === 229 || ime.composingRef.current) return;
            if (event.key === 'ArrowUp' && !custom && parsedOptions.length > 0) {
              event.preventDefault();
              const last = parsedOptions.length - 1;
              setSelectedIndex(last);
              optionRefs.current[last]?.focus();
            }
          }}
        />
        <ActionButton
          type="submit"
          size="sm"
          variant="primary"
          label="提交"
          loading={Boolean(item.busy)}
          loadingLabel="提交中"
          disabled={!custom.trim()}
        />
      </form>
      {parsedOptions.length > 0 && (
        <p className="question-shortcuts-hint" aria-hidden="true">
          <span>{parsedOptions.length > 1 ? <><kbd>1</kbd>–<kbd>{Math.min(9, parsedOptions.length)}</kbd> 勾选</> : <><kbd>1</kbd> 勾选</>}</span>
          <span><kbd>↑</kbd><kbd>↓</kbd> 切换</span>
          <span><kbd>Enter</kbd> 确认提交</span>
          <span><kbd>{quickAltHint}</kbd> 一键直选</span>
        </p>
      )}
      {item.busy && <p className="question-status" role="status">正在提交选择…</p>}
      {item.error && <p className="question-error" role="alert">{item.error}</p>}
    </article>
  );
}
