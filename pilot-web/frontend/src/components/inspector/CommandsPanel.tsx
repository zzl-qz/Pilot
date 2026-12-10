import type { CSSProperties } from 'react';
import type { CommandTask } from '../../types/store.js';
import { Fragment, useEffect, useMemo, useRef, useState, type FormEvent, type KeyboardEvent } from 'react';
import { api } from '../../api.js';
import { errorInfo } from '../../lib/errors.js';
import { safeLocalStorage } from '../../lib/safe-storage.js';
import { useStore } from '../../store.js';
import { writeClipboard } from '../../lib/clipboard.js';
import {
  buildCommandFailurePrompt,
  commandStatusLabel,
  commandTaskTone,
  countCommandTasks,
  filterCommandTasks,
  formatCommandDuration,
  isCommandActive,
  parseAnsiSegments,
  sliceLineWithFileLinks,
  sliceLineWithMatches,
  splitAnsiLines,
  stripAnsi,
  type AnsiHighlightedPart,
  type CommandFileLink,
  type CommandTaskFilter,
  type CommandTaskTone
} from '../../lib/command-tasks.js';
import { Icon } from '../Icon.jsx';
import { ActionButton } from '../ui/ActionButton.js';
import { EmptyState } from '../ui/EmptyState.js';
import { IconActionButton } from '../ui/IconActionButton.js';
import './inspector.css';
import './commands.css';

/* ---------- 命令现代终端面板 ---------- */

const NO_TASKS: never[] = [];
const CMD_HISTORY_KEY = 'pilot.commands.history';
const CMD_HISTORY_LIMIT = 40;

function readCommandHistory(): string[] {
  try {
    const raw = safeLocalStorage().getItem(CMD_HISTORY_KEY);
    const parsed = raw ? JSON.parse(raw) : [];
    return Array.isArray(parsed) ? parsed.filter((item): item is string => typeof item === 'string' && Boolean(item.trim())).slice(0, CMD_HISTORY_LIMIT) : [];
  } catch {
    return [];
  }
}

function writeCommandHistory(entries: readonly string[]) {
  try {
    safeLocalStorage().setItem(CMD_HISTORY_KEY, JSON.stringify(entries.slice(0, CMD_HISTORY_LIMIT)));
  } catch (error) {
    console.debug('忽略受限存储环境的命令历史持久化失败', error);
  }
}

function insertTextIntoComposer(text: string, trailingBlankLine = false): boolean {
  const composer = useStore.getState().composerApi;
  if (!composer) return false;
  const current = composer.getText() || '';
  const suffix = trailingBlankLine ? '\n\n' : '';
  if (current.trim()) {
    const separator = current.endsWith('\n') ? '\n' : '\n\n';
    composer.appendText(`${separator}${text}${suffix}`);
  } else {
    composer.setText(`${text}${suffix}`);
  }
  composer.focus();
  return true;
}

/** 将失败命令报错一键交由 Pilot 诊断修复：空闲直接发送，运行中安全填入输入框并提示。 */
export async function fixCommandWithPilot(
  task: CommandTask | null | undefined,
  plainLog: string
): Promise<'submitted' | 'drafted' | 'unavailable'> {
  if (!task) return 'unavailable';
  const prompt = buildCommandFailurePrompt(task, plainLog, 'fix');
  const state = useStore.getState();

  if (state.running) {
    if (insertTextIntoComposer(prompt)) {
      state.showNotice('当前对话正在运行，已将诊断修复指令填入输入框，可直接发送加入队列');
      return 'drafted';
    }
    state.showNotice('当前对话正在运行且输入框暂不可用，请稍后重试');
    return 'unavailable';
  }

  const accepted = await state.submitInput(
    prompt,
    undefined,
    undefined,
    state.ui.executionMode === 'plan' ? { mode: 'act' } : undefined
  );
  if (accepted) {
    useStore.getState().showNotice('已交由 Pilot 诊断修复并重跑验证');
    return 'submitted';
  }
  // 发送未受理（如未配置模型或工作区占用）时，若输入框为空则回填提示词避免丢失报错上下文
  const latest = useStore.getState();
  if (latest.composerApi && !latest.composerApi.getText().trim()) {
    latest.composerApi.setText(prompt);
    latest.composerApi.focus();
    return 'drafted';
  }
  return 'unavailable';
}

/** 将失败命令与尾部报错作为干净引用段填入输入框并聚焦，方便用户补充背景后发送。 */
export function quoteCommandFailureToComposer(
  task: CommandTask | null | undefined,
  plainLog: string
): boolean {
  if (!task) return false;
  const prompt = buildCommandFailurePrompt(task, plainLog, 'quote');
  const state = useStore.getState();
  if (!insertTextIntoComposer(prompt, true)) {
    state.showNotice('当前无法引用到输入框');
    return false;
  }
  state.showNotice('已将命令报错引用到输入框，可补充说明后发送');
  return true;
}

function renderHighlightedParts(parts: readonly AnsiHighlightedPart[]) {
  return parts.map((part, idx) => {
    const cls = part.classes.join(' ');
    if (part.match) {
      return (
        <mark key={idx} className={cls ? `command-log-hit ${cls}` : 'command-log-hit'}>
          {part.text}
        </mark>
      );
    }
    return cls ? <span key={idx} className={cls}>{part.text}</span> : part.text;
  });
}

export function CommandsPanel() {
  const tasks = useStore((state) => state.commandTasks || NO_TASKS);
  const detail = useStore((state) => state.commandDetail);
  const log = useStore((state) => state.commandLog);
  const tasksError = useStore((state) => state.commandTasksError);
  const logError = useStore((state) => state.commandLogError);
  const sessionId = useStore((state) => state.sessionId);
  const workspace = useStore((state) => state.workspace);
  const draftWorkspace = useStore((state) => state.draftSession?.workspace || '');

  const [filter, setFilter] = useState<CommandTaskFilter>('all');
  const [follow, setFollow] = useState(true);
  const [wrapLines, setWrapLines] = useState(true);
  const [searchOpen, setSearchOpen] = useState(false);
  const [searchQuery, setSearchQuery] = useState('');
  const [matchOnly, setMatchOnly] = useState(false);
  const [copied, setCopied] = useState(false);
  const [submittingFix, setSubmittingFix] = useState(false);
  const [commandDraft, setCommandDraft] = useState('');
  const [runningCommand, setRunningCommand] = useState(false);
  const [commandRunError, setCommandRunError] = useState('');
  const [commandHistory, setCommandHistory] = useState<string[]>(readCommandHistory);
  const [historyCursor, setHistoryCursor] = useState(-1);
  const [stdinDraft, setStdinDraft] = useState('');
  const [sendingStdin, setSendingStdin] = useState(false);
  const [stdinClosedIds, setStdinClosedIds] = useState<Record<string, boolean>>({});
  const [openingExternal, setOpeningExternal] = useState(false);
  const [now, setNow] = useState(() => Date.now());

  const logRef = useRef<HTMLPreElement>(null);
  const filterListRef = useRef<HTMLDivElement>(null);
  const searchInputRef = useRef<HTMLInputElement>(null);
  const copyTimerRef = useRef<ReturnType<typeof setTimeout> | null>(null);
  const fastPollTimerRef = useRef<ReturnType<typeof setTimeout> | null>(null);
  const matchCursorRef = useRef(0);

  const counts = useMemo(() => countCommandTasks(tasks), [tasks]);
  const filteredTasks = useMemo(() => filterCommandTasks(tasks, filter), [tasks, filter]);
  const selectedId = detail?.taskId || detail?.id;
  const hasSelectedInFiltered = Boolean(selectedId && filteredTasks.some((task) => (task.taskId || task.id) === selectedId));
  const visibleDetail = filter === 'all' ? detail : (hasSelectedInFiltered ? detail : null);

  // 打开面板时先主动拉一次最新任务列表
  useEffect(() => {
    if (sessionId) {
      useStore.getState().loadCommandTasks();
      useStore.getState().loadBrowserStatus();
    }
  }, [sessionId]);

  // 初始进入或切换筛选后当前选中不在过滤结果时，自动选中新列表首项
  useEffect(() => {
    if (!filteredTasks.length) return;
    if (selectedId && filteredTasks.some((task) => (task.taskId || task.id) === selectedId)) return;
    const target = filteredTasks.find((task) => isCommandActive(task)) || filteredTasks[0];
    useStore.getState().loadCommandLog(target);
  }, [filteredTasks, selectedId]);

  // 有运行中命令时：1.5s 轮询详情与日志，同时 1s 更新实时计时
  useEffect(() => {
    if (!sessionId || !counts.running) return undefined;
    const pollTimer = setInterval(async () => {
      await useStore.getState().loadCommandTasks();
      const current = useStore.getState().commandDetail;
      if (!current) return;
      const taskId = current.taskId || current.id;
      const fresh = (useStore.getState().commandTasks || NO_TASKS)
        .find((task) => (task.taskId || task.id) === taskId);
      useStore.getState().loadCommandLog(fresh || current);
    }, 1500);
    const tickTimer = setInterval(() => setNow(Date.now()), 1000);
    return () => {
      clearInterval(pollTimer);
      clearInterval(tickTimer);
    };
  }, [sessionId, counts.running]);

  useEffect(() => () => {
    if (copyTimerRef.current) clearTimeout(copyTimerRef.current);
    if (fastPollTimerRef.current) clearTimeout(fastPollTimerRef.current);
  }, []);

  useEffect(() => {
    setCopied(false);
    matchCursorRef.current = 0;
  }, [selectedId]);

  useEffect(() => {
    if (searchOpen) {
      requestAnimationFrame(() => searchInputRef.current?.focus());
    }
  }, [searchOpen]);

  useEffect(() => {
    if (follow && logRef.current) {
      logRef.current.scrollTop = logRef.current.scrollHeight;
    }
  }, [log, follow, wrapLines]);

  const detailTone = visibleDetail ? commandTaskTone(visibleDetail) : 'cancelled';
  const detailRunning = visibleDetail ? isCommandActive(visibleDetail) : false;
  const detailCommand = visibleDetail ? (visibleDetail.command || visibleDetail.taskId || visibleDetail.id || '') : '';
  const detailWorkdir = visibleDetail?.workdir || '';
  const canDiagnoseFailure = Boolean(visibleDetail && detailTone === 'danger' && !detailRunning);
  const effectiveWorkspace = workspace || detailWorkdir;
  const effectiveWorkdir = workspace ? detailWorkdir : undefined;

  const rawLogText = log?.text || '';
  const plainLogText = useMemo(() => stripAnsi(rawLogText), [rawLogText]);
  const parsedLines = useMemo(() => splitAnsiLines(parseAnsiSegments(rawLogText)), [rawLogText]);
  const renderedLines = useMemo(() => (
    parsedLines.map((segments, index) => {
      const matched = sliceLineWithMatches(segments, searchQuery);
      return {
        lineNumber: index + 1,
        matchCount: matched.matchCount,
        chunks: sliceLineWithFileLinks(matched.parts, effectiveWorkspace, effectiveWorkdir)
      };
    })
  ), [parsedLines, searchQuery, effectiveWorkspace, effectiveWorkdir]);

  const totalMatches = useMemo(
    () => renderedLines.reduce((sum, line) => sum + line.matchCount, 0),
    [renderedLines]
  );

  const displayedLines = useMemo(() => {
    if (!searchQuery.trim() || !matchOnly) return renderedLines;
    return renderedLines.filter((line) => line.matchCount > 0);
  }, [renderedLines, searchQuery, matchOnly]);

  const jumpToMatch = (direction = 1) => {
    const container = logRef.current;
    if (!container) return;
    const hitLines = [...container.querySelectorAll<HTMLElement>('.command-log-line.is-match-line')];
    if (!hitLines.length) return;
    if (follow) setFollow(false);
    const index = ((matchCursorRef.current % hitLines.length) + hitLines.length) % hitLines.length;
    hitLines[index].scrollIntoView({ block: 'nearest' });
    matchCursorRef.current = (index + direction + hitLines.length) % hitLines.length;
  };

  useEffect(() => {
    matchCursorRef.current = 0;
    if (!searchQuery.trim()) return;
    const container = logRef.current;
    const firstHit = container?.querySelector<HTMLElement>('.command-log-line.is-match-line');
    if (firstHit) {
      if (follow) setFollow(false);
      firstHit.scrollIntoView({ block: 'nearest' });
      matchCursorRef.current = 1;
    }
  }, [searchQuery]);

  const copyLog = async () => {
    try {
      if (!await writeClipboard(plainLogText)) throw new Error('clipboard unavailable');
      setCopied(true);
      if (copyTimerRef.current) clearTimeout(copyTimerRef.current);
      copyTimerRef.current = setTimeout(() => setCopied(false), 1600);
      useStore.getState().showNotice('已复制命令输出');
    } catch {
      useStore.getState().showNotice('复制失败，请手动选择输出');
    }
  };

  const openFileLink = (link: CommandFileLink) => {
    void useStore.getState().openPreview(link.path, link.line);
  };

  const handleFixWithPilot = async () => {
    if (!visibleDetail || submittingFix) return;
    setSubmittingFix(true);
    try {
      await fixCommandWithPilot(visibleDetail, plainLogText);
    } finally {
      setSubmittingFix(false);
    }
  };

  const handleQuoteFailure = () => {
    if (!visibleDetail) return;
    quoteCommandFailureToComposer(visibleDetail, plainLogText);
  };

  const handleRunUserCommand = async (event?: FormEvent) => {
    event?.preventDefault();
    const cmd = commandDraft.trim();
    if (!cmd || runningCommand) return;
    const state = useStore.getState();
    const targetWorkspace = state.workspace || state.draftSession?.workspace || '';
    if (!state.sessionId && !targetWorkspace) {
      setCommandRunError('请先选择工作区目录后再运行命令');
      return;
    }
    setRunningCommand(true);
    setCommandRunError('');
    try {
      const activeSessionId = state.sessionId || await state.ensureSession();
      if (!activeSessionId) {
        setCommandRunError('无法创建会话，请稍后重试');
        return;
      }
      const created = await api.runCommand(activeSessionId, { command: cmd });
      const nextHistory = [cmd, ...commandHistory.filter((item) => item !== cmd)].slice(0, CMD_HISTORY_LIMIT);
      setCommandHistory(nextHistory);
      writeCommandHistory(nextHistory);
      setCommandDraft('');
      setHistoryCursor(-1);
      setFilter('all');
      setFollow(true);
      await useStore.getState().loadCommandTasks();
      if (created) {
        useStore.getState().loadCommandLog(created);
        // 短命令通常在几十毫秒内退出，补一次 220ms 快速刷新避免等待 1.5s 轮询周期
        if (fastPollTimerRef.current) clearTimeout(fastPollTimerRef.current);
        const createdId = created.taskId;
        fastPollTimerRef.current = setTimeout(async () => {
          fastPollTimerRef.current = null;
          if (useStore.getState().sessionId !== activeSessionId) return;
          await useStore.getState().loadCommandTasks();
          const fresh = (useStore.getState().commandTasks || NO_TASKS)
            .find((task) => (task.taskId || task.id) === createdId);
          useStore.getState().loadCommandLog(fresh || created);
        }, 220);
      }
    } catch (error) {
      setCommandRunError(errorInfo(error).message || '执行命令失败');
    } finally {
      setRunningCommand(false);
    }
  };

  const handleCommandKeyDown = (event: KeyboardEvent<HTMLInputElement>) => {
    if (event.nativeEvent.isComposing || event.keyCode === 229) return;
    if (event.key === 'ArrowUp' && commandHistory.length) {
      event.preventDefault();
      const nextIndex = Math.min(historyCursor + 1, commandHistory.length - 1);
      setHistoryCursor(nextIndex);
      setCommandDraft(commandHistory[nextIndex] || '');
    } else if (event.key === 'ArrowDown' && historyCursor >= 0) {
      event.preventDefault();
      const nextIndex = historyCursor - 1;
      setHistoryCursor(nextIndex);
      setCommandDraft(nextIndex < 0 ? '' : (commandHistory[nextIndex] || ''));
    }
  };

  const sendStdinPayload = async (text: string, endInput: boolean) => {
    if (!sessionId || !visibleDetail || !detailRunning || sendingStdin) return;
    const taskId = visibleDetail.taskId || visibleDetail.id || '';
    if (!taskId) return;
    setSendingStdin(true);
    try {
      await api.commandInput(sessionId, taskId, text, endInput);
      if (endInput) {
        setStdinClosedIds((prev) => ({ ...prev, [taskId]: true }));
        useStore.getState().showNotice('已向命令发送输入结束信号（EOF）');
      } else {
        setStdinDraft('');
      }
      setFollow(true);
      await useStore.getState().loadCommandLog(visibleDetail);
    } catch (error) {
      const info = errorInfo(error);
      if (info.status === 409) {
        setStdinClosedIds((prev) => ({ ...prev, [taskId]: true }));
      }
      useStore.getState().showNotice(info.message || '发送命令输入失败');
    } finally {
      setSendingStdin(false);
    }
  };

  const handleSendStdin = async (event?: FormEvent) => {
    event?.preventDefault();
    await sendStdinPayload(`${stdinDraft}\n`, false);
  };

  const handleOpenExternalTerminal = async () => {
    if (openingExternal) return;
    const targetWorkspace = effectiveWorkspace || draftWorkspace;
    if (!targetWorkspace) {
      useStore.getState().showNotice('请先选择工作区目录');
      return;
    }
    setOpeningExternal(true);
    try {
      const res = await api.openFileNative(sessionId, targetWorkspace, '.', 'terminal');
      useStore.getState().showNotice(res?.ok ? res.message : [res?.message, res?.alternative].filter(Boolean).join(' ') || '打开外部终端失败');
    } catch (error) {
      useStore.getState().showNotice(errorInfo(error).message || '打开外部终端失败');
    } finally {
      setOpeningExternal(false);
    }
  };

  const filterOptions: Array<{ id: CommandTaskFilter; label: string; count: number }> = [
    { id: 'all', label: '全部', count: counts.all },
    { id: 'running', label: '运行中', count: counts.running },
    { id: 'error', label: '异常', count: counts.error }
  ];

  const gutterWidthCh = Math.max(2, String(parsedLines.length || 1).length);

  return (
    <div id="panel-commands" className="panel commands-panel">
      <div className="commands-toolbar">
        <div
          ref={filterListRef}
          className="commands-filter-tabs"
          role="tablist"
          aria-label="命令状态筛选"
          onKeyDown={(event) => {
            if (!['ArrowLeft', 'ArrowRight', 'Home', 'End'].includes(event.key)) return;
            event.preventDefault();
            const tabs = [...(filterListRef.current?.querySelectorAll<HTMLElement>('[role="tab"]') || [])];
            if (!tabs.length) return;
            const currentIndex = tabs.findIndex((el) => el === event.target);
            const nextIndex = event.key === 'Home'
              ? 0
              : event.key === 'End'
                ? tabs.length - 1
                : ((currentIndex < 0 ? 0 : currentIndex) + (event.key === 'ArrowRight' ? 1 : -1) + tabs.length) % tabs.length;
            tabs[nextIndex].click();
            tabs[nextIndex].focus();
          }}
        >
          {filterOptions.map((item) => {
            const selected = filter === item.id;
            return (
              <ActionButton
                key={item.id}
                role="tab"
                size="xs"
                variant="ghost"
                aria-selected={selected}
                tabIndex={selected ? 0 : -1}
                className={`commands-filter-tab${selected ? ' is-active' : ''}`}
                label={`${item.label} ${item.count}`}
                onClick={() => setFilter(item.id)}
              >
                <span>{item.label}</span>
                <span className="commands-filter-count tabular-nums">{item.count}</span>
              </ActionButton>
            );
          })}
        </div>
        <div className="commands-toolbar-actions">
          <ActionButton
            id="commands-open-terminal"
            size="xs"
            variant="ghost"
            label="外部终端"
            title="在系统终端中打开当前工作区"
            disabled={openingExternal || !(effectiveWorkspace || draftWorkspace)}
            onClick={() => { void handleOpenExternalTerminal(); }}
          />
          <IconActionButton
            size="xs"
            variant="ghost"
            className="commands-refresh-btn"
            label="刷新命令列表"
            title="刷新命令列表"
            icon={<Icon name="refresh" />}
            onClick={() => void useStore.getState().loadCommandTasks()}
          />
        </div>
      </div>

      <form className="commands-runner" onSubmit={(event) => { void handleRunUserCommand(event); }}>
        <span className="commands-runner-prompt" aria-hidden="true">$</span>
        <input
          id="commands-runner-input"
          type="text"
          className="commands-runner-input"
          value={commandDraft}
          disabled={runningCommand}
          placeholder="在当前工作区执行命令（Enter 运行，↑/↓ 翻历史）"
          aria-label="在当前工作区执行命令"
          autoComplete="off"
          spellCheck={false}
          onChange={(event) => {
            setCommandDraft(event.target.value);
            setHistoryCursor(-1);
            if (commandRunError) setCommandRunError('');
          }}
          onKeyDown={handleCommandKeyDown}
        />
        <ActionButton
          id="commands-runner-submit"
          type="submit"
          size="xs"
          variant="secondary"
          label={runningCommand ? '启动中…' : '运行'}
          disabled={runningCommand || !commandDraft.trim()}
          aria-busy={runningCommand}
        />
      </form>
      {commandRunError && (
        <p className="commands-inline-alert" role="alert">
          <span>{commandRunError}</span>
        </p>
      )}

      <div id="commands-list" className={`commands-list${visibleDetail ? '' : ' is-full'}`} role="list" aria-label="命令列表">
        {tasksError && (
          <p className="commands-inline-alert" role="alert">
            <span>{tasksError}</span>
            <ActionButton size="xs" variant="ghost" label="重试" onClick={() => void useStore.getState().loadCommandTasks()} />
          </p>
        )}

        {filteredTasks.map((task) => {
          const taskId = task.taskId || task.id || '';
          const tone = commandTaskTone(task);
          const running = tone === 'running';
          const selected = selectedId === taskId;
          const duration = formatCommandDuration(task, running, now);
          const statusText = commandStatusLabel(task);

          return (
            <div
              key={taskId}
              role="listitem"
              className={`command-row-wrap${selected ? ' is-active' : ''}${running ? ' is-running' : ''}`}
            >
              <ActionButton
                variant="ghost"
                size="sm"
                className={`command-item${selected ? ' is-active' : ''}`}
                label={task.command || taskId}
                title={task.command || ''}
                aria-current={selected ? 'true' : undefined}
                onClick={() => useStore.getState().loadCommandLog(task)}
              >
                <CommandStatusIcon tone={tone} label={statusText} />
                <span className="command-name">{task.command || taskId}</span>
                <CommandRowMeta task={task} tone={tone} duration={duration} statusText={statusText} />
              </ActionButton>
              {running && (
                <IconActionButton
                  size="xs"
                  variant="ghost"
                  className="command-row-stop"
                  label={`停止 ${task.command || taskId}`}
                  title="停止这个命令"
                  icon={<CommandStopGlyph />}
                  onClick={() => void useStore.getState().stopCommand(task)}
                />
              )}
            </div>
          );
        })}

        {!tasks.length && (
          <div id="commands-empty" className="commands-empty">
            <EmptyState
              borderless
              title="还没有命令任务"
              description="智能体跑构建、测试或脚本时会在这里生成任务；命令在后台继续运行，随时可以回来看输出或停止。"
            />
          </div>
        )}

        {tasks.length > 0 && !filteredTasks.length && (
          <div className="commands-empty">
            <EmptyState
              borderless
              title={filter === 'running' ? '当前没有运行中的命令' : '当前没有异常命令'}
              action={<ActionButton size="xs" variant="secondary" label="查看全部命令" onClick={() => setFilter('all')} />}
            />
          </div>
        )}
      </div>

      {visibleDetail && (
        <div id="command-detail" className="command-detail">
          <div className="command-detail-head">
            <div className="command-prompt-title" title={detailCommand}>
              <span className="command-prompt-sigil" aria-hidden="true">$</span>
              <span id="command-title" className="command-title">{detailCommand}</span>
            </div>
            <div className="command-terminal-actions">
              {canDiagnoseFailure && (
                <span className="command-pair-actions">
                  <ActionButton
                    id="command-fix-with-pilot"
                    size="xs"
                    variant="primary"
                    className="command-pair-btn"
                    label={submittingFix ? '发送中…' : '诊断修复'}
                    title="交由 Pilot 定位报错根因、修复代码并重跑验证"
                    disabled={submittingFix}
                    onClick={() => void handleFixWithPilot()}
                  />
                  <ActionButton
                    id="command-quote-error"
                    size="xs"
                    variant="secondary"
                    className="command-pair-btn"
                    label="引用报错"
                    title="将失败命令与关键报错引用到输入框，补充说明后再发送"
                    onClick={handleQuoteFailure}
                  />
                </span>
              )}
              {detailRunning && (
                <ActionButton
                  size="xs"
                  variant="danger"
                  className="command-stop-btn"
                  label="停止"
                  title="停止这个命令"
                  onClick={() => void useStore.getState().stopCommand(visibleDetail)}
                />
              )}
              <IconActionButton
                size="xs"
                variant="ghost"
                className={`command-ctrl-icon${searchOpen ? ' is-active' : ''}`}
                active={searchOpen}
                label="在输出中搜索"
                title={searchOpen ? '关闭输出搜索' : '在输出中搜索'}
                icon={<Icon name="search" />}
                onClick={() => {
                  setSearchOpen((open) => {
                    if (open) setSearchQuery('');
                    return !open;
                  });
                }}
              />
              <ActionButton
                size="xs"
                variant="ghost"
                className={`command-ctrl-btn${wrapLines ? ' is-active' : ''}`}
                active={wrapLines}
                label="换行"
                title={wrapLines ? '已开启自动换行（点击切换横向滚动）' : '已关闭自动换行（点击开启自动换行）'}
                onClick={() => setWrapLines((value) => !value)}
              />
              <ActionButton
                size="xs"
                variant="ghost"
                className={`command-ctrl-btn${follow ? ' is-active' : ''}`}
                active={follow}
                label="跟随"
                title={follow ? '正在跟随最新输出（点击暂停）' : '已暂停跟随（点击滚底并恢复）'}
                onClick={() => setFollow((value) => !value)}
              />
              <ActionButton
                size="xs"
                variant="ghost"
                className={`command-ctrl-btn${copied ? ' is-copied' : ''}`}
                label={copied ? '已复制' : '复制'}
                title="复制纯文本输出"
                onClick={() => void copyLog()}
              />
            </div>
          </div>

          {searchOpen && (
            <div className="command-search-bar">
              <input
                ref={searchInputRef}
                type="search"
                className="command-search-input"
                aria-label="搜索命令输出"
                placeholder="搜索输出关键词（Enter 下一处 / Esc 关闭）"
                value={searchQuery}
                onChange={(event) => setSearchQuery(event.target.value)}
                onKeyDown={(event) => {
                  if (event.key === 'Escape') {
                    event.preventDefault();
                    event.stopPropagation();
                    setSearchQuery('');
                    setSearchOpen(false);
                    return;
                  }
                  if (event.key === 'Enter' && !event.nativeEvent.isComposing && event.keyCode !== 229) {
                    event.preventDefault();
                    jumpToMatch(event.shiftKey ? -1 : 1);
                  }
                }}
              />
              <span className="command-search-count tabular-nums">
                {searchQuery.trim() ? `${totalMatches} 处匹配` : '输入关键词'}
              </span>
              {searchQuery.trim() && (
                <ActionButton
                  size="xs"
                  variant="ghost"
                  className={`command-ctrl-btn${matchOnly ? ' is-active' : ''}`}
                  active={matchOnly}
                  label="仅匹配行"
                  title="仅显示包含匹配关键词的行"
                  onClick={() => setMatchOnly((value) => !value)}
                />
              )}
              <IconActionButton
                size="xs"
                variant="ghost"
                label="关闭搜索"
                title="关闭输出搜索"
                icon={<Icon name="close" />}
                onClick={() => {
                  setSearchQuery('');
                  setSearchOpen(false);
                }}
              />
            </div>
          )}

          <dl className="command-facts">
            <div className="command-fact-item">
              <dt>状态</dt>
              <dd className="command-fact-status" data-tone={detailTone}>{commandStatusLabel(visibleDetail)}</dd>
            </div>
            {visibleDetail.workdir && (
              <div className="command-fact-item">
                <dt>目录</dt>
                <dd className="command-fact-path" title={visibleDetail.workdir}>{visibleDetail.workdir}</dd>
              </div>
            )}
            <div className="command-fact-item">
              <dt>耗时</dt>
              <dd>{formatCommandDuration(visibleDetail, detailRunning, now) || '—'}</dd>
            </div>
            {visibleDetail.exitCode != null && (
              <div className="command-fact-item">
                <dt>退出码</dt>
                <dd
                  className={visibleDetail.exitCode !== 0 ? 'command-fact-status' : undefined}
                  data-tone={visibleDetail.exitCode !== 0 ? 'danger' : undefined}
                >
                  {visibleDetail.exitCode}
                </dd>
              </div>
            )}
            {visibleDetail.pid != null && (
              <div className="command-fact-item">
                <dt>PID</dt>
                <dd>{visibleDetail.pid}</dd>
              </div>
            )}
          </dl>

          {visibleDetail.reason && <p className="command-reason">{visibleDetail.reason}</p>}
          {logError && (
            <p className="commands-inline-alert" role="alert">
              <span>{logError}</span>
              <ActionButton size="xs" variant="ghost" label="重试" onClick={() => void useStore.getState().loadCommandLog(visibleDetail)} />
            </p>
          )}
          {(log?.truncated || Boolean(log?.trimmed)) && (
            <p className="command-log-banner">
              {log?.truncated ? '输出超过上限，仅保留最新内容。' : `已省略较早的 ${log?.trimmed || 0} 个字符。`}
            </p>
          )}

          <pre
            id="command-log"
            ref={logRef}
            tabIndex={0}
            role="region"
            aria-label="命令输出"
            className={`command-log${plainLogText ? '' : ' is-empty'}${wrapLines ? ' is-wrap' : ' is-nowrap'}`}
            onScroll={(event) => {
              const el = event.currentTarget;
              if (el.scrollHeight <= el.clientHeight + 24) return;
              const atBottom = el.scrollHeight - el.scrollTop - el.clientHeight < 24;
              if (follow && !atBottom) setFollow(false);
            }}
          >
            {plainLogText
              ? (
                <span className="command-log-lines" style={{ '--cmd-gutter-w': `${gutterWidthCh}ch` } as CSSProperties}>
                  {displayedLines.length ? displayedLines.map((line) => (
                    <span key={line.lineNumber} className={`command-log-line${line.matchCount > 0 ? ' is-match-line' : ''}`}>
                      <span className="command-log-ln" aria-hidden="true">{line.lineNumber}</span>
                      <span className="command-log-text">
                        {line.chunks.length
                          ? line.chunks.map((chunk, chunkIdx) => {
                            if (chunk.link) {
                              const targetLink = chunk.link;
                              const locationLabel = `${targetLink.path}:${targetLink.line}`;
                              return (
                                <a
                                  key={chunkIdx}
                                  href="#open-file"
                                  role="button"
                                  className="command-log-file-link"
                                  title={`点击在文件面板定位 ${locationLabel}`}
                                  aria-label={`在文件面板定位 ${locationLabel}`}
                                  data-file-path={targetLink.path}
                                  data-file-line={targetLink.line}
                                  onClick={(event) => {
                                    event.preventDefault();
                                    openFileLink(targetLink);
                                  }}
                                  onKeyDown={(event) => {
                                    if (event.key === 'Enter' || event.key === ' ') {
                                      event.preventDefault();
                                      openFileLink(targetLink);
                                    }
                                  }}
                                >
                                  {renderHighlightedParts(chunk.parts)}
                                </a>
                              );
                            }
                            return <Fragment key={chunkIdx}>{renderHighlightedParts(chunk.parts)}</Fragment>;
                          })
                          : ' '}
                      </span>
                    </span>
                  )) : (
                    <span className="command-log-line">
                      <span className="command-log-ln" aria-hidden="true">0</span>
                      <span className="command-log-text">没有匹配「{searchQuery.trim()}」的输出行。</span>
                    </span>
                  )}
                </span>
              )
              : (detailRunning ? '命令正在运行，等待输出…' : '这条命令没有留下输出。')}
          </pre>
          {detailRunning && sessionId && !(selectedId && stdinClosedIds[selectedId]) && (
            <form className="commands-stdin-form" onSubmit={(event) => { void handleSendStdin(event); }}>
              <input
                id="commands-stdin-input"
                type="text"
                className="commands-runner-input"
                value={stdinDraft}
                disabled={sendingStdin}
                placeholder="向运行中的命令发送标准输入（Enter 提交）"
                aria-label="向运行中的命令发送标准输入"
                autoComplete="off"
                spellCheck={false}
                onChange={(event) => setStdinDraft(event.target.value)}
              />
              <ActionButton
                type="submit"
                size="xs"
                variant="subtle"
                label={sendingStdin ? '发送中…' : '发送'}
                disabled={sendingStdin}
              />
              <ActionButton
                type="button"
                size="xs"
                variant="ghost"
                label="结束输入"
                title="向命令发送 EOF（关闭标准输入）"
                disabled={sendingStdin}
                onClick={() => { void sendStdinPayload('', true); }}
              />
            </form>
          )}
        </div>
      )}
    </div>
  );
}

function CommandRowMeta({
  task,
  tone,
  duration,
  statusText
}: {
  task: CommandTask;
  tone: CommandTaskTone;
  duration: string;
  statusText: string;
}) {
  if (tone === 'ok') {
    return (
      <span className="command-row-meta">
        <span className="command-duration">{duration || '—'}</span>
      </span>
    );
  }
  if (tone === 'danger') {
    const primary = task.exitCode != null && task.exitCode !== 0 ? `exit ${task.exitCode}` : statusText;
    return (
      <span className="command-row-meta">
        <span className="command-exit-code">{primary}</span>
        {duration && (
          <>
            <span className="command-meta-sep" aria-hidden="true">·</span>
            <span className="command-duration">{duration}</span>
          </>
        )}
      </span>
    );
  }
  if (tone === 'cancelled') {
    return (
      <span className="command-row-meta">
        <span className="command-meta-muted">{statusText}</span>
        {duration && (
          <>
            <span className="command-meta-sep" aria-hidden="true">·</span>
            <span className="command-duration">{duration}</span>
          </>
        )}
      </span>
    );
  }
  return (
    <span className="command-row-meta">
      <span className="command-duration is-live">{duration || '运行中'}</span>
    </span>
  );
}

function CommandStatusIcon({ tone, label }: { tone: CommandTaskTone; label: string }) {
  if (tone === 'running') {
    return (
      <span className="command-status-icon is-running" role="img" aria-label={label} title={label}>
        <svg viewBox="0 0 14 14" width="14" height="14" aria-hidden="true">
          <circle cx="7" cy="7" r="5.2" fill="none" stroke="currentColor" strokeWidth="1.3" opacity="0.4" />
          <circle cx="7" cy="7" r="2.7" fill="currentColor" className="command-status-pulse" />
        </svg>
      </span>
    );
  }
  if (tone === 'ok') {
    return (
      <span className="command-status-icon is-ok" role="img" aria-label={label} title={label}>
        <svg viewBox="0 0 14 14" width="14" height="14" fill="none" stroke="currentColor" strokeWidth="1.35" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">
          <circle cx="7" cy="7" r="5.2" />
          <path d="M4.8 7.1 6.4 8.7 9.4 5.5" />
        </svg>
      </span>
    );
  }
  if (tone === 'danger') {
    return (
      <span className="command-status-icon is-danger" role="img" aria-label={label} title={label}>
        <svg viewBox="0 0 14 14" width="14" height="14" fill="none" stroke="currentColor" strokeWidth="1.35" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">
          <circle cx="7" cy="7" r="5.2" />
          <path d="M5.1 5.1 8.9 8.9 M8.9 5.1 5.1 8.9" />
        </svg>
      </span>
    );
  }
  return (
    <span className="command-status-icon is-cancelled" role="img" aria-label={label} title={label}>
      <svg viewBox="0 0 14 14" width="14" height="14" fill="none" stroke="currentColor" strokeWidth="1.3" aria-hidden="true">
        <circle cx="7" cy="7" r="5.2" />
        <rect x="5.2" y="5.2" width="3.6" height="3.6" rx="0.6" fill="currentColor" stroke="none" />
      </svg>
    </span>
  );
}

function CommandStopGlyph() {
  return (
    <svg viewBox="0 0 14 14" width="12" height="12" aria-hidden="true">
      <rect x="3.5" y="3.5" width="7" height="7" rx="1.2" fill="currentColor" />
    </svg>
  );
}
