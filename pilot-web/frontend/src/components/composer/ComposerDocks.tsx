import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import type React from "react";
import type { PendingApproval, PendingQuestion } from "../../types/thread.js";
import { Button } from "@astryxdesign/core/Button";
import { StatusDot } from "@astryxdesign/core/StatusDot";
import { useStore } from "../../store.js";
import { resumeBar } from "../../lib/queue.js";
import { latestRunResult } from "../../lib/events.js";
import { classifyApprovalRisk, formatCountdown, suggestAllowRule } from "../../lib/attention.js";
import {
  defaultQuestionOptionIndex,
  parseQuestionOption,
  questionChoice,
  resolveQuestionKeyAction,
  toolArgsText,
  toolLabel
} from "../../lib/tool-meta.js";
import { agentStatusLabel, agentStatusDotVariant, summarizeAgents } from "../../lib/agents.js";
import { altShortcut, isModalBlockingShortcuts } from "../../lib/interaction.js";
import { HANDOFF_KIND_LABELS } from "../../lib/browser-mirror.js";
import { detectCodeLanguage, tokenizeCodeLine } from "../../lib/code-highlight.js";
import { Icon } from "../Icon.jsx";

export function ResumeBar() {
  const running = useStore((state) => state.running);
  const lastOutcome = useStore((state) => state.lastOutcome);
  // 运行中直接短路，避免高频流式 delta 触发扫描与重渲染。
  const resumeState = useStore((state) => {
    if (state.running) return '';
    const latest = latestRunResult(state.thread?.rows);
    if (!latest?.resumable || latest.continued) return '';
    return latest.outcome || latest.errorCode || 'RESUMABLE';
  });
  const needInput = !running && lastOutcome === 'NEED_INPUT';
  const resumable = Boolean(resumeState);
  const bar = resumeBar({ running, needInput, resumable, outcome: resumeState === 'RESUMABLE' ? '' : resumeState });
  const barKey = bar ? bar.label : '';
  useEffect(() => {
    document.body.classList.toggle('has-resume-bar', Boolean(barKey));
    return () => document.body.classList.remove('has-resume-bar');
  }, [barKey]);
  if (!bar) {
    return null;
  }
  const onAction = () => {
    const state = useStore.getState();
    if (needInput) {
      const draftText = state.composerApi?.getText?.().trim() || '';
      const attachmentCount = state.composerApi?.attachmentIds?.().length ?? 0;
      if (!draftText && !attachmentCount) {
        state.composerApi?.focus();
        state.showNotice('请先在下方输入框补充信息，然后发送即可继续这一轮。');
        return;
      }
      // 有补充草稿或附件时走完整发送链路，避免 continueRun 丢弃用户输入。
      if (state.composerApi?.submit) {
        void state.composerApi.submit();
        return;
      }
    }
    void state.continueRun();
  };
  return (
    <div id="task-resume-controls" className="task-live-controls" role="status">
      <span>{bar.text}</span>
      <Button id="task-resume" size="sm" label={bar.label} onClick={onAction} />
    </div>
  );
}

/** 底部审批 dock：需要人工批准的工具调用。 */
function formatApprovalArgs(name: string, raw: unknown): string {
  const fromMeta = toolArgsText(name, raw);
  if (fromMeta) return fromMeta;
  if (typeof raw === 'string') return raw;
  if (raw && typeof raw === 'object') {
    try { return JSON.stringify(raw, null, 2); } catch { return ''; }
  }
  return '';
}

function isTypingElement(target: EventTarget | null): boolean {
  const el = target instanceof HTMLElement ? target : null;
  if (!el) return false;
  if (el.isContentEditable || el.closest('[contenteditable="true"]')) return true;
  return Boolean(el.closest('input, textarea, select'));
}

function isAltDockShortcut(event: KeyboardEvent): boolean {
  if (event.isComposing || event.keyCode === 229 || event.getModifierState?.('AltGraph')) return false;
  if (!event.altKey || event.ctrlKey || event.metaKey || event.shiftKey) return false;
  return !isModalBlockingShortcuts() && !isTypingElement(event.target);
}

function useExpiryTick(hasExpiry: boolean) {
  const [, setTick] = useState(0);
  useEffect(() => {
    if (!hasExpiry) return;
    const timer = setInterval(() => setTick((value) => value + 1), 1000);
    return () => clearInterval(timer);
  }, [hasExpiry]);
}

function useImeEnterGuard() {
  const composingRef = useRef(false);
  const inputProps = {
    onCompositionStart: () => { composingRef.current = true; },
    onCompositionEnd: () => { composingRef.current = false; },
    onKeyDown: (event: React.KeyboardEvent<HTMLInputElement>) => {
      if ((event.nativeEvent.isComposing || event.keyCode === 229 || composingRef.current) && event.key === 'Enter') {
        event.preventDefault();
      }
    }
  };
  return { composingRef, inputProps };
}

function DockMetaBadges({ index, total, expiresAt, now }: { index: number; total: number; expiresAt?: string | number | null; now: number }) {
  const countdown = formatCountdown(expiresAt, now);
  return (
    <>
      {total > 1 && <span className="approval-count">{index + 1} / {total}</span>}
      {countdown && (
        <span className={`approval-countdown${countdown.remainingSeconds <= 60 ? ' is-urgent' : ''}`}>
          {countdown.label}
        </span>
      )}
    </>
  );
}

function previewDiffLineClass(line: string): string {
  if (line.startsWith('+') && !line.startsWith('+++')) return 'is-add';
  if (line.startsWith('-') && !line.startsWith('---')) return 'is-del';
  if (line.startsWith('@@') || line.startsWith('---') || line.startsWith('+++')) return 'is-hunk';
  return '';
}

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

export function ApprovalDock() {
  const pending = useStore((state) => state.pendingApprovals);
  const workspace = useStore((state) => state.workspace);
  const resolve = useStore((state) => state.resolveApproval);
  const resolveWithTrust = useStore((state) => state.resolveApprovalWithTrust);
  const resolveWithRule = useStore((state) => state.resolveApprovalWithRule);
  const entries = Object.values(pending || {});
  useExpiryTick(entries.some((item) => item.expiresAt != null));

  useEffect(() => {
    const first = entries.find((item) => !item.busy);
    if (!first) return;
    const onKeyDown = (event: KeyboardEvent) => {
      if (!isAltDockShortcut(event)) return;
      const key = event.key.toLowerCase();
      if (key === 'y' || event.code === 'KeyY') {
        event.preventDefault();
        void resolve(first.callId, true);
      } else if (key === 'n' || event.code === 'KeyN') {
        event.preventDefault();
        void resolve(first.callId, false);
      }
    };
    window.addEventListener('keydown', onKeyDown);
    return () => window.removeEventListener('keydown', onKeyDown);
  }, [entries, resolve]);

  if (!entries.length) {
    return null;
  }
  const now = Date.now();
  const safeBatch = entries.filter((item) => {
    if (item.busy) return false;
    const toolName = item.name || (item as { tool?: string }).tool || '';
    return !classifyApprovalRisk(toolName, item.args, item.structuredArgs).highRisk;
  });

  return (
    <section id="approval-dock" className="approval-dock" aria-label="待审批操作">
      {entries.length > 1 && safeBatch.length >= 2 && (
        <div className="approval-batch-bar">
          <span>共 {entries.length} 项待审批（{safeBatch.length} 项非高风险）</span>
          <Button
            size="sm"
            variant="ghost"
            label={`批量批准 ${safeBatch.length} 项低风险`}
            onClick={() => {
              for (const entry of safeBatch) {
                void resolve(entry.callId, true);
              }
            }}
          />
        </div>
      )}
      {entries.map((item, index) => (
        <ApprovalCard
          key={item.callId || item.name || index}
          item={item}
          index={index}
          total={entries.length}
          now={now}
          workspace={workspace}
          resolve={resolve}
          resolveWithTrust={resolveWithTrust}
          resolveWithRule={resolveWithRule}
        />
      ))}
    </section>
  );
}

function ApprovalCard({
  item,
  index,
  total,
  now,
  workspace,
  resolve,
  resolveWithTrust,
  resolveWithRule
}: {
  item: PendingApproval;
  index: number;
  total: number;
  now: number;
  workspace: string;
  resolve: (id: string, approved: boolean, sessionId?: string, reason?: string) => Promise<boolean>;
  resolveWithTrust: (id: string, approved: boolean, trust: { action: string; server: string; tool?: string; configHash?: string; toolHash?: string }) => Promise<void>;
  resolveWithRule: (callId: string, rule: string) => Promise<void>;
}) {
  const [rejectOpen, setRejectOpen] = useState(false);
  const [rejectReason, setRejectReason] = useState('');
  const ime = useImeEnterGuard();

  // 绑定信息来自审批事件：配置/工具哈希确保用户信任的是卡片上展示的那一版
  const server = typeof item.structuredArgs?.server === 'string' ? item.structuredArgs.server as string : '';
  const tool = typeof item.structuredArgs?.tool === 'string' ? item.structuredArgs.tool as string : '';
  const configHash = typeof item.structuredArgs?.configHash === 'string' ? item.structuredArgs.configHash : '';
  const toolHash = typeof item.structuredArgs?.toolHash === 'string' ? item.structuredArgs.toolHash : '';
  const previewDiff = typeof item.structuredArgs?.previewDiff === 'string' ? item.structuredArgs.previewDiff : '';
  const previewPath = typeof item.structuredArgs?.path === 'string' ? item.structuredArgs.path : '';
  const toolName = item.name || (item as { tool?: string }).tool || '';
  const formattedArgs = formatApprovalArgs(toolName, item.args);
  const isMcp = toolName === 'mcp_tools' || toolName === 'mcp_call';
  const isUnsandboxedOnce = Boolean(item.structuredArgs?.unsandboxed) || item.structuredArgs?.sandboxMode === 'unsandboxed_once';
  const risk = classifyApprovalRisk(toolName, item.args, item.structuredArgs);
  const allowSuggestion = !isMcp && !isUnsandboxedOnce && workspace ? suggestAllowRule(toolName, item.args, item.structuredArgs) : null;

  const submitRejectWithReason = () => {
    if (ime.composingRef.current || item.busy) return;
    const trimmed = rejectReason.trim();
    void resolve(item.callId, false, undefined, trimmed || undefined);
  };

  return (
    <article className={`approval-card${risk.highRisk ? ' is-high-risk' : ''}`} data-tool-name={toolName} aria-busy={item.busy}>
      <header className="approval-head">
        <h3 className="approval-title"><StatusDot variant="warning" label="待审批" aria-hidden="true" />需要你批准：{toolLabel(toolName)}</h3>
        <div className="approval-badges">
          <span className="approval-category">{risk.category}</span>
          {risk.highRisk && <span className="approval-risk-badge">高风险操作</span>}
          <DockMetaBadges index={index} total={total} expiresAt={item.expiresAt} now={now} />
        </div>
      </header>
      {formattedArgs && <pre className="approval-args" tabIndex={0} aria-label="操作参数">{formattedArgs}</pre>}
      {previewDiff && (() => {
        const diffLines = previewDiff.split('\n');
        const diffLang = detectCodeLanguage(previewPath);
        return (
          <details className="approval-diff-preview" open={diffLines.length <= 40}>
            <summary>预览改动差异{previewPath ? `（${previewPath}）` : ''}</summary>
            <pre className="approval-diff-lines">
              {diffLines.map((line, i) => {
                const cls = previewDiffLineClass(line);
                const isCode = diffLang && (cls === 'is-add' || cls === 'is-del' || cls === '');
                const prefix = isCode && (line.startsWith('+') || line.startsWith('-') || line.startsWith(' ')) ? line[0] : '';
                const codeBody = prefix ? line.slice(1) : line;
                const tokens = isCode ? tokenizeCodeLine(codeBody, diffLang) : null;
                return (
                  <span key={i} className={`approval-diff-line ${cls}`}>
                    {tokens ? (
                      <>
                        {prefix}
                        {tokens.map((tok, j) => tok.kind === 'plain' ? tok.text : <span key={j} className={`tok-${tok.kind}`}>{tok.text}</span>)}
                      </>
                    ) : line}
                    {'\n'}
                  </span>
                );
              })}
            </pre>
          </details>
        );
      })()}
      {rejectOpen && (
        <form className="approval-reason-form" onSubmit={(event) => { event.preventDefault(); submitRejectWithReason(); }}>
          <input
            className="question-custom"
            value={rejectReason}
            placeholder="说明拒绝原因或期望做法（如：改用 pnpm，别改此文件）…"
            aria-label="拒绝原因或改法建议"
            disabled={item.busy}
            onChange={(event) => setRejectReason(event.target.value)}
            {...ime.inputProps}
          />
          <Button type="submit" size="sm" variant="primary" label="提交拒绝" isDisabled={item.busy} />
        </form>
      )}
      {item.error && <p className="approval-error" role="alert">{item.error}</p>}
      <div className="approval-actions">
        <div className="approval-actions-primary">
          {item.busy && <span role="status">正在确认审批…</span>}
          <Button
            label="拒绝"
            size="sm"
            variant="ghost"
            isDisabled={item.busy}
            tooltip={index === 0 ? `拒绝 (${altShortcut('N')})` : undefined}
            aria-keyshortcuts={index === 0 ? 'Alt+N' : undefined}
            onClick={() => resolve(item.callId, false)}
          />
          <Button
            label={isUnsandboxedOnce ? '允许本次出沙箱执行' : '批准'}
            size="sm"
            variant="primary"
            isDisabled={item.busy}
            tooltip={index === 0 ? `批准 (${altShortcut('Y')})` : undefined}
            aria-keyshortcuts={index === 0 ? 'Alt+Y' : undefined}
            onClick={() => resolve(item.callId, true)}
          />
        </div>
        <div className="approval-actions-secondary">
          <Button
            label={rejectOpen ? '收起说明' : '拒绝并说明'}
            size="sm"
            variant="ghost"
            isDisabled={item.busy}
            onClick={() => setRejectOpen((open) => !open)}
          />
          {allowSuggestion && (
            <Button
              label={allowSuggestion.label}
              size="sm"
              variant="ghost"
              isDisabled={item.busy}
              tooltip={`批准本次并将规则写入工作区权限白名单：${allowSuggestion.rule}`}
              onClick={() => resolveWithRule(item.callId, allowSuggestion.rule)}
            />
          )}
          {isMcp && server && configHash && (
            <Button label="批准并信任服务器" size="sm" variant="ghost" isDisabled={item.busy}
              aria-label={`记住 ${server} 当前这条启动命令，之后再启动不再询问`}
              onClick={() => resolveWithTrust(item.callId, true, { action: 'trust', server, configHash })} />
          )}
          {isMcp && server && tool && toolHash && (
            <Button label="始终允许此工具" size="sm" variant="ghost" isDisabled={item.busy}
              aria-label={`记住 ${server}.${tool}（以当前定义为准），之后自动放行`}
              onClick={() => resolveWithTrust(item.callId, true, { action: 'allow-tool', server, tool, configHash, toolHash })} />
          )}
        </div>
      </div>
    </article>
  );
}

export function QuestionDock() {
  const pending = useStore((state) => state.pendingQuestions);
  const answerQuestion = useStore((state) => state.answerQuestion);
  const entries = Object.values(pending || {});
  const [activeIndex, setActiveIndex] = useState(0);
  useExpiryTick(entries.some((item) => item.expiresAt != null));

  useEffect(() => {
    if (activeIndex >= entries.length && entries.length > 0) {
      setActiveIndex(entries.length - 1);
    } else if (entries.length === 0 && activeIndex !== 0) {
      setActiveIndex(0);
    }
  }, [activeIndex, entries.length]);

  const submitAnswer = useCallback(
    (callId: string, choice: string) => answerQuestion(callId, choice),
    [answerQuestion]
  );

  if (!entries.length) {
    return null;
  }
  const safeIndex = Math.min(activeIndex, entries.length - 1);
  const activeItem = entries[safeIndex];
  const now = Date.now();
  return (
    <section id="question-dock" className="question-dock" aria-label="等待你的选择">
      {entries.length > 1 && (
        <div className="question-pager" role="navigation" aria-label="切换待回答问题">
          <span className="question-pager-label">共 {entries.length} 个问题 · 当前第 {safeIndex + 1} 题</span>
          <div className="question-pager-actions">
            <Button size="sm" variant="ghost" label="上一题" isDisabled={safeIndex <= 0} onClick={() => setActiveIndex((i) => Math.max(0, i - 1))} />
            <Button size="sm" variant="ghost" label="下一题" isDisabled={safeIndex >= entries.length - 1} onClick={() => setActiveIndex((i) => Math.min(entries.length - 1, i + 1))} />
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
  const parsedOptions = useMemo(() => options.map((opt) => parseQuestionOption(opt)), [options]);
  const [selectedIndex, setSelectedIndex] = useState(() => defaultQuestionOptionIndex(options));
  const selectedIndexRef = useRef(selectedIndex);
  selectedIndexRef.current = selectedIndex;

  useEffect(() => {
    setSelectedIndex(defaultQuestionOptionIndex(options));
  }, [item.callId, options.length]);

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
        <span className="question-badge"><Icon name="info" /> 需要你的选择</span>
        <div className="question-meta">
          <DockMetaBadges index={index} total={total} expiresAt={item.expiresAt} now={now} />
        </div>
      </header>
      <p className="question-title">{item.question}</p>
      {parsedOptions.length > 0 && (
        <ul className="question-options" aria-label="候选选项">
          {parsedOptions.map((option, optIndex) => {
            const selected = optIndex === selectedIndex;
            const altAttr = optIndex < 9 ? `Alt+${optIndex + 1}` : undefined;
            const keyTip = optIndex < 9 ? `按 ${optIndex + 1} 勾选并按 Enter 确认，或 ${altShortcut(String(optIndex + 1))} 直选` : undefined;
            return (
              <li key={`${optIndex}:${option.raw}`}>
                <button
                  ref={(el) => { optionRefs.current[optIndex] = el; }}
                  type="button"
                  aria-pressed={selected}
                  className={`question-option${selected ? ' is-selected' : ''}${option.recommended ? ' is-recommended' : ''}`}
                  data-selected={selected ? 'true' : undefined}
                  data-recommended={option.recommended ? 'true' : undefined}
                  disabled={Boolean(item.busy)}
                  title={keyTip}
                  aria-keyshortcuts={altAttr}
                  onFocus={() => setSelectedIndex(optIndex)}
                  onClick={() => void onSubmit(item.callId, option.raw)}
                >
                  <span className="ask-option-index" aria-hidden="true">{optIndex + 1}</span>
                  <span className="ask-option-body">
                    <span className="ask-option-text">{option.label}</span>
                    {option.recommended && <span className="ask-option-recommended">推荐</span>}
                  </span>
                  {selected && (
                    <span className="ask-option-confirm-hint" aria-hidden="true">
                      <Icon name="check" />
                      <span>Enter</span>
                    </span>
                  )}
                </button>
              </li>
            );
          })}
        </ul>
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
        <Button
          type="submit"
          size="sm"
          variant="primary"
          label={item.busy ? '提交中…' : '提交'}
          isDisabled={!custom.trim() || Boolean(item.busy)}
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

/** 子智能体 dock：运行中的子智能体一览。 */
export function AgentDock() {
  const agents = useStore((state) => state.agents);
  const open = useStore((state) => state.ui.agentsDockOpen);
  const list = Object.values(agents || {});
  if (!list.length) {
    return null;
  }
  const summary = summarizeAgents(list);
  // 已结束的子任务留在线程中；只有用户点顶部入口时才重开底部列表。
  if (!open && !summary.running) return null;
  const toggle = () => {
    useStore.getState().setUi({ agentsDockOpen: !open });
    if (open && !summary.running) document.getElementById('agents-chip')?.focus();
  };
  return (
    <div id="agents-dock" className="agents-dock">
      <button type="button" className="agents-dock-head" aria-expanded={open} aria-controls="agents-dock-list" onClick={toggle}>
        <span>{summary.text}</span>
        <span className="queue-toggle">{open ? '收起' : '展开'}</span>
      </button>
      {open && (
        <ul id="agents-dock-list" className="agents-dock-list">
          {list.map((agent) => (
            <li key={agent.id}>
              <StatusDot variant={agentStatusDotVariant(agent.status || '')} label={agentStatusLabel(agent.status || '')} aria-hidden="true" />
              <span className="agent-name" title={agent.task}>{agent.name || agent.task || agent.id}</span>
              <span className="agent-state">{agentStatusLabel(agent.status)}</span>
            </li>
          ))}
        </ul>
      )}
    </div>
  );
}

/** 改动文件汇总条：审阅面板收起且工作区有变更时显示，点击文件名或操作按钮直达 diff。 */
export function ComposerChangesStrip() {
  const files = useStore((state) => state.changeReport?.files);
  const inspectorOpen = useStore((state) => state.ui.inspectorOpen);
  // 只追踪末尾 result 行的 changedFiles 引用，避免流式回复更新末尾 turn 时 60fps 重渲染。
  const lastResultFiles = useStore((state) => {
    const rows = state.thread?.rows;
    const lastRow = rows?.[rows.length - 1];
    return lastRow?.type === 'result' ? lastRow.changedFiles : null;
  });
  if (inspectorOpen || !files || !files.length) return null;
  // 若消息流末尾的运行结果卡已经紧贴输入框展示同一批改动文件，则不重复叠放第二条改动列表。
  if (lastResultFiles?.length) {
    const shown = new Set(lastResultFiles.map((item) => item.path));
    if (files.every((file) => shown.has(file.path))) {
      return null;
    }
  }
  // 这条汇总读的是工作区 git diff，行数都由补丁算出来，不存在「未知」的情况
  let added = 0;
  let removed = 0;
  for (const file of files) {
    added += Number(file.added) || 0;
    removed += Number(file.removed) || 0;
  }
  const openReview = (filePath?: string) => {
    const target = filePath || files[0]?.path || '';
    useStore.getState().setUi({ inspectorOpen: true, inspectorTab: 'changes', changeView: target });
  };
  const visibleFiles = files.slice(0, 3);
  const extraCount = files.length - visibleFiles.length;
  return (
    <div id="composer-changes-strip" className="composer-changes-strip" role="region" aria-label="本次工作区改动汇总">
      <div className="composer-changes-summary">
        <span className="composer-changes-dot" aria-hidden="true" />
        <span className="composer-changes-count">{files.length} 个文件改动</span>
        {(added > 0 || removed > 0) && (
          <span className="composer-changes-diff" aria-label={`新增 ${added} 行，删除 ${removed} 行`}>
            {added > 0 && <span className="diff-add">+{added}</span>}
            {removed > 0 && <span className="diff-del">-{removed}</span>}
          </span>
        )}
      </div>
      <div className="composer-changes-files">
        {visibleFiles.map((file) => {
          const base = String(file.path || '').split(/[\\/]/).filter(Boolean).pop() || file.path;
          return (
            <button
              key={file.path}
              type="button"
              className="composer-change-chip"
              title={file.path}
              onClick={() => openReview(file.path)}
            >
              <span className="composer-change-chip-name">{base}</span>
            </button>
          );
        })}
        {extraCount > 0 && <span className="composer-changes-more">+{extraCount}</span>}
      </div>
      <button type="button" className="composer-changes-action" onClick={() => openReview()}>
        审阅改动
        <span aria-hidden="true">→</span>
      </button>
    </div>
  );
}

export function BrowserControlDock() {
  const mirror = useStore((state) => state.ui.mirror);
  const stopBrowserControl = useStore((state) => state.stopBrowserControl);
  const setUi = useStore((state) => state.setUi);
  const [stopping, setStopping] = useState(false);

  if (!mirror.agentControlled || (mirror.handoffs && mirror.handoffs.length > 0)) {
    return null;
  }

  return (
    <section id="browser-control-dock" className="browser-control-dock" role="status" aria-label="浏览器正在被智能体控制">
      <div className="browser-control-dock-info">
        <span className="browser-control-dot" aria-hidden="true" />
        <strong>Pilot 正在控制浏览器</strong>
        {mirror.controlStatus && <span className="browser-control-dock-step">{mirror.controlStatus}</span>}
      </div>
      <div className="browser-control-dock-actions">
        <Button
          size="sm"
          variant="ghost"
          label="查看浏览器"
          onClick={() => setUi({ inspectorOpen: true, inspectorTab: 'browser' })}
        />
        <button
          type="button"
          className="browser-stop-btn"
          disabled={stopping}
          onClick={async () => {
            setStopping(true);
            try {
              await stopBrowserControl(mirror.activeLane || undefined);
            } finally {
              setStopping(false);
            }
          }}
        >
          {stopping ? '正在停止…' : '停止控制 (Stop)'}
        </button>
      </div>
    </section>
  );
}

export function BrowserHandoffDock() {
  const handoffs = useStore((state) => state.ui.mirror.handoffs);
  const resumeHandoff = useStore((state) => state.resumeBrowserHandoff);
  const cancelHandoff = useStore((state) => state.cancelBrowserHandoff);
  const setUi = useStore((state) => state.setUi);
  const [notes, setNotes] = useState<Record<string, string>>({});
  const [busyId, setBusyId] = useState('');

  if (!handoffs || !handoffs.length) {
    return null;
  }

  return (
    <section id="browser-handoff-dock" className="browser-handoff-dock" role="region" aria-label="浏览器接管请求">
      {handoffs.map((item) => {
        const busy = busyId === item.handoffId;
        const baseLabel = HANDOFF_KIND_LABELS[item.kind];
        const label = baseLabel ? `需要${baseLabel}` : '请求接管浏览器';
        return (
          <article key={item.handoffId} className="browser-handoff-card">
            <div className="browser-handoff-head">
              <span className="browser-handoff-kind">{label}</span>
              {item.url && <span className="browser-handoff-url mono" title={item.url}>{item.url}</span>}
            </div>
            <p className="browser-handoff-reason">{item.reason}</p>
            <div className="browser-handoff-actions">
              <input
                type="text"
                className="browser-handoff-note"
                placeholder="可选备注（例如：已登录完成，请继续验证首页）"
                value={notes[item.handoffId] || ''}
                disabled={busy}
                onChange={(event) => {
                  const val = event.target.value;
                  setNotes((prev) => ({ ...prev, [item.handoffId]: val }));
                }}
              />
              <Button
                size="sm"
                variant="ghost"
                label="打开浏览器"
                onClick={() => setUi({ inspectorOpen: true, inspectorTab: 'browser' })}
              />
              <Button
                size="sm"
                variant="ghost"
                label="取消"
                isDisabled={busy}
                onClick={async () => {
                  setBusyId(item.handoffId);
                  await cancelHandoff(item.browserSessionId, '用户在输入框快捷取消接管');
                  setBusyId('');
                }}
              />
              <Button
                size="sm"
                variant="primary"
                label={busy ? '交回中…' : '我已完成，交回智能体'}
                isDisabled={busy}
                onClick={async () => {
                  setBusyId(item.handoffId);
                  await resumeHandoff(item.browserSessionId, notes[item.handoffId] || '');
                  setBusyId('');
                }}
              />
            </div>
          </article>
        );
      })}
    </section>
  );
}

export function ComposerTopDocks() {
  return (
    <>
      <ApprovalDock />
      <QuestionDock />
      <BrowserControlDock />
      <BrowserHandoffDock />
      <ResumeBar />
    </>
  );
}

