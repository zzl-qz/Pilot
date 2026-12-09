import type { CSSProperties } from 'react';
import type { CommandTask } from '../../types/store.js';
import { useEffect, useMemo, useRef, useState } from 'react';
import { useStore } from '../../store.js';
import { writeClipboard } from '../../lib/clipboard.js';
import {
  commandStatusLabel,
  commandTaskTone,
  countCommandTasks,
  filterCommandTasks,
  formatCommandDuration,
  isCommandActive,
  parseAnsiSegments,
  sliceLineWithMatches,
  splitAnsiLines,
  stripAnsi,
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

export function CommandsPanel() {
  const tasks = useStore((state) => state.commandTasks || NO_TASKS);
  const detail = useStore((state) => state.commandDetail);
  const log = useStore((state) => state.commandLog);
  const tasksError = useStore((state) => state.commandTasksError);
  const logError = useStore((state) => state.commandLogError);
  const sessionId = useStore((state) => state.sessionId);

  const [filter, setFilter] = useState<CommandTaskFilter>('all');
  const [follow, setFollow] = useState(true);
  const [wrapLines, setWrapLines] = useState(true);
  const [searchOpen, setSearchOpen] = useState(false);
  const [searchQuery, setSearchQuery] = useState('');
  const [matchOnly, setMatchOnly] = useState(false);
  const [copied, setCopied] = useState(false);
  const [now, setNow] = useState(() => Date.now());

  const logRef = useRef<HTMLPreElement>(null);
  const filterListRef = useRef<HTMLDivElement>(null);
  const searchInputRef = useRef<HTMLInputElement>(null);
  const copyTimerRef = useRef<ReturnType<typeof setTimeout> | null>(null);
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

  const rawLogText = log?.text || '';
  const plainLogText = useMemo(() => stripAnsi(rawLogText), [rawLogText]);
  const parsedLines = useMemo(() => splitAnsiLines(parseAnsiSegments(rawLogText)), [rawLogText]);
  const renderedLines = useMemo(() => (
    parsedLines.map((segments, index) => ({
      lineNumber: index + 1,
      ...sliceLineWithMatches(segments, searchQuery)
    }))
  ), [parsedLines, searchQuery]);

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

  const filterOptions: Array<{ id: CommandTaskFilter; label: string; count: number }> = [
    { id: 'all', label: '全部', count: counts.all },
    { id: 'running', label: '运行中', count: counts.running },
    { id: 'error', label: '异常', count: counts.error }
  ];

  const detailTone = visibleDetail ? commandTaskTone(visibleDetail) : 'cancelled';
  const detailRunning = visibleDetail ? isCommandActive(visibleDetail) : false;
  const detailCommand = visibleDetail ? (visibleDetail.command || visibleDetail.taskId || visibleDetail.id || '') : '';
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
                        {line.parts.length
                          ? line.parts.map((part, idx) => {
                            const cls = part.classes.join(' ');
                            if (part.match) {
                              return (
                                <mark key={idx} className={cls ? `command-log-hit ${cls}` : 'command-log-hit'}>
                                  {part.text}
                                </mark>
                              );
                            }
                            return cls ? <span key={idx} className={cls}>{part.text}</span> : part.text;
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
