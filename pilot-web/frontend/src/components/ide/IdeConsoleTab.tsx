import { Fragment, useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { api, apiJson } from '../../api.js';
import {
  buildCommandFailurePrompt,
  commandStatusLabel,
  commandTaskTone,
  isCommandActive,
  mergeCommandLog,
  parseAnsiSegments,
  sliceLineWithFileLinks,
  sliceLineWithMatches,
  splitAnsiLines,
  stripAnsi,
  type AnsiHighlightedPart,
  type CommandFileLink
} from '../../lib/command-tasks.js';
import { errorInfo } from '../../lib/errors.js';
import { ideApi } from '../../lib/ide/ide-api.js';
import { useIdeStore } from '../../lib/ide/ide-store.js';
import { useStore } from '../../store.js';
import type { CommandLog } from '../../types/runtime.js';
import type * as S from '../../types/server.js';
import type { CommandTask } from '../../types/store.js';
import { ActionButton, EmptyState, IconActionButton, StatusPill } from '../ui/index.js';
import { IdeIcon } from './IdeIcons.js';
import { analyzeStacktraceRich, isActiveRunStatus } from './ide-helpers.js';

interface IdeConsoleTabProps {
  sessionId: string | null;
  workspace: string;
  onSendToChat?: (prompt: string) => void | Promise<void>;
  onOpenStacktraceResult?: (rawText: string) => void;
}

interface ConsoleTaskItem {
  taskId: string;
  label: string;
  command: string;
  status: string;
  exitCode?: number | null;
  workdir?: string | null;
  configId?: string;
}

const LOG_CHUNK_LIMIT = 65536;
const POLL_ACTIVE_MS = 650;
const EMPTY_TASKS: CommandTask[] = [];

function renderStyledParts(parts: readonly AnsiHighlightedPart[]) {
  return parts.map((part, idx) => {
    const cls = part.classes.map((c) => `ide-${c}`).join(' ');
    if (part.match) {
      return <mark key={idx} className={cls ? `ide-log-hit ${cls}` : 'ide-log-hit'}>{part.text}</mark>;
    }
    return cls ? <span key={idx} className={cls}>{part.text}</span> : <Fragment key={idx}>{part.text}</Fragment>;
  });
}

function statusPillTone(tone: ReturnType<typeof commandTaskTone>): 'info' | 'ok' | 'danger' | 'neutral' {
  if (tone === 'running') return 'info';
  if (tone === 'ok') return 'ok';
  if (tone === 'danger') return 'danger';
  return 'neutral';
}

/** 运行日志标签页：多任务标签切换、流式拉取、语义 ANSI 染色、源码行号直跳与一键 AI 报错诊断。 */
export function IdeConsoleTab({
  sessionId,
  workspace,
  onSendToChat,
  onOpenStacktraceResult
}: IdeConsoleTabProps) {
  const activeRuns = useIdeStore((s) => s.activeRuns);
  const runConfigs = useIdeStore((s) => s.runConfigs);
  const commandTasks = useStore((s) => s.commandTasks || EMPTY_TASKS);

  const [selectedTaskId, setSelectedTaskId] = useState<string | null>(null);
  const [logByTask, setLogByTask] = useState<Record<string, CommandLog>>({});
  const [clearOffsetByTask, setClearOffsetByTask] = useState<Record<string, number>>({});
  const [logError, setLogError] = useState('');
  const [autoScroll, setAutoScroll] = useState(true);
  const [searchQuery, setSearchQuery] = useState('');
  const [stopping, setStopping] = useState(false);
  const [diagnosing, setDiagnosing] = useState(false);

  const preRef = useRef<HTMLDivElement | null>(null);
  const offsetMapRef = useRef<Record<string, number>>({});

  // 合并 RunConfiguration activeRuns 与全局 commandTasks，优先展示友好的运行配置名称
  const tasks = useMemo<ConsoleTaskItem[]>(() => {
    const configNameById = new Map(runConfigs.map((cfg) => [cfg.id, cfg.name]));
    const runByTaskId = new Map<string, (typeof activeRuns)[number]>();
    for (const run of activeRuns) {
      if (run.taskId) runByTaskId.set(run.taskId, run);
    }
    const list: ConsoleTaskItem[] = [];
    const seen = new Set<string>();

    for (const run of activeRuns) {
      const tid = run.taskId;
      if (!tid || seen.has(tid)) continue;
      seen.add(tid);
      const matchedCmd = commandTasks.find((t) => (t.taskId || t.id) === tid);
      list.push({
        taskId: tid,
        label: configNameById.get(run.configId) || run.name || run.configId,
        command: matchedCmd?.command || run.name || tid,
        status: matchedCmd?.status || run.status,
        exitCode: matchedCmd?.exitCode ?? run.exitCode ?? null,
        workdir: matchedCmd?.workdir,
        configId: run.configId
      });
    }

    for (const task of commandTasks) {
      const tid = task.taskId || task.id;
      if (!tid || seen.has(tid)) continue;
      seen.add(tid);
      const linkedRun = runByTaskId.get(tid);
      const rawCmd = String(task.command || tid);
      const shortLabel = rawCmd.length > 34 ? `${rawCmd.slice(0, 34)}…` : rawCmd;
      list.push({
        taskId: tid,
        label: linkedRun ? (configNameById.get(linkedRun.configId) || linkedRun.name) : shortLabel,
        command: rawCmd,
        status: String(task.status || 'COMPLETED'),
        exitCode: task.exitCode ?? null,
        workdir: task.workdir,
        configId: linkedRun?.configId
      });
    }
    return list;
  }, [activeRuns, runConfigs, commandTasks]);

  // 切换会话时重置日志游标与缓存，防止拿旧会话 taskId 请求新会话返回 404
  useEffect(() => {
    offsetMapRef.current = {};
    setLogByTask({});
    setClearOffsetByTask({});
    setSelectedTaskId(null);
    setLogError('');
    if (sessionId) void useStore.getState().loadCommandTasks();
  }, [sessionId]);

  useEffect(() => {
    if (tasks.length === 0) {
      setSelectedTaskId(null);
      return;
    }
    if (selectedTaskId && tasks.some((item) => item.taskId === selectedTaskId)) return;
    const running = tasks.find((item) => isCommandActive(item.status) || isActiveRunStatus(item.status));
    setSelectedTaskId((running ?? tasks[0]).taskId);
  }, [tasks, selectedTaskId]);

  const currentTask = useMemo(
    () => tasks.find((item) => item.taskId === selectedTaskId) ?? tasks[0] ?? null,
    [tasks, selectedTaskId]
  );

  const currentTaskId = currentTask?.taskId ?? null;
  const currentTaskActive = Boolean(currentTask && (isCommandActive(currentTask.status) || isActiveRunStatus(currentTask.status)));

  // 增量流式拉取当前选中任务日志
  useEffect(() => {
    if (!sessionId || !currentTaskId) return;
    let alive = true;
    let timer: ReturnType<typeof setTimeout> | null = null;

    const pull = async () => {
      if (!alive) return;
      const offset = offsetMapRef.current[currentTaskId] ?? 0;
      try {
        const chunk = await apiJson<S.CommandTaskManagerLogChunk>(
          `/api/sessions/${encodeURIComponent(sessionId)}/commands/${encodeURIComponent(currentTaskId)}/logs?offset=${offset}&limit=${LOG_CHUNK_LIMIT}`
        );
        if (!alive) return;
        setLogError('');
        if (chunk) {
          offsetMapRef.current[currentTaskId] = chunk.nextOffset ?? offset;
          setLogByTask((prev) => ({
            ...prev,
            [currentTaskId]: mergeCommandLog(prev[currentTaskId], chunk)
          }));
        }
        if (chunk?.eof) {
          if (currentTaskActive && alive) {
            void Promise.allSettled([
              useStore.getState().loadCommandTasks(),
              useIdeStore.getState().loadRunConfigs(sessionId)
            ]);
          }
          return;
        }
        if ((currentTaskActive || Boolean(chunk && !chunk.eof)) && alive) {
          timer = setTimeout(() => { void pull(); }, POLL_ACTIVE_MS);
        }
      } catch (err) {
        if (!alive) return;
        setLogError(errorInfo(err).message || '拉取运行日志失败');
      }
    };

    void pull();
    return () => {
      alive = false;
      if (timer) clearTimeout(timer);
    };
  }, [sessionId, currentTaskId, currentTaskActive]);

  const currentLog = currentTaskId ? logByTask[currentTaskId] : undefined;
  const clearMark = currentTaskId ? (clearOffsetByTask[currentTaskId] ?? 0) : 0;
  const visibleRawLog = useMemo(() => {
    const raw = currentLog?.text ?? '';
    return clearMark > 0 && clearMark <= raw.length ? raw.slice(clearMark) : raw;
  }, [currentLog?.text, clearMark]);

  const renderedLines = useMemo(() => {
    if (!visibleRawLog) return [];
    const segments = parseAnsiSegments(visibleRawLog);
    const lines = splitAnsiLines(segments);
    return lines.map((lineSegs) => {
      const { parts } = sliceLineWithMatches(lineSegs, searchQuery);
      return sliceLineWithFileLinks(parts, workspace, currentTask?.workdir || undefined);
    });
  }, [visibleRawLog, searchQuery, workspace, currentTask?.workdir]);

  useEffect(() => {
    if (!autoScroll || !preRef.current) return;
    preRef.current.scrollTop = preRef.current.scrollHeight;
  }, [renderedLines.length, autoScroll, currentTaskId]);

  const handleOpenFileLink = useCallback(async (link: CommandFileLink) => {
    let targetPath = link.path;
    if (!targetPath.includes('/') && sessionId) {
      const ide = useIdeStore.getState();
      const openMatch = ide.tabs.find((t) => t.path.endsWith(`/${targetPath}`) || t.path === targetPath);
      if (openMatch) {
        targetPath = openMatch.path;
      } else {
        try {
          const found = await ideApi.searchEverywhere(sessionId, targetPath, 'files', 10);
          const suffix = `/${targetPath.toLowerCase()}`;
          const best = found.items.find((item) => item.path.toLowerCase() === targetPath.toLowerCase() || item.path.toLowerCase().endsWith(suffix));
          if (best?.path) targetPath = best.path;
        } catch (err) {
          console.debug('[ide-console-resolve-path]', err);
        }
      }
    }
    await useIdeStore.getState().openFile(sessionId, workspace, targetPath, {
      line: link.line,
      column: link.column ?? undefined
    });
  }, [sessionId, workspace]);

  const handleStopTask = async () => {
    if (!sessionId || !currentTask || stopping) return;
    setStopping(true);
    try {
      if (currentTask.configId) {
        await useIdeStore.getState().stopRunConfig(sessionId, currentTask.configId);
      } else {
        await api.stopCommand(sessionId, currentTask.taskId);
      }
      await Promise.allSettled([
        useIdeStore.getState().loadRunConfigs(sessionId),
        useStore.getState().loadCommandTasks()
      ]);
    } catch (err) {
      useIdeStore.getState().setNotice({ tone: 'danger', text: `停止任务失败：${errorInfo(err).message}` });
    } finally {
      setStopping(false);
    }
  };

  const handleDiagnoseError = async () => {
    if (!sessionId || !currentTask || diagnosing) return;
    const plain = stripAnsi(visibleRawLog || currentLog?.text || '').trim();
    const tail = plain.split('\n').slice(-120).join('\n');
    setDiagnosing(true);
    try {
      let prompt = '';
      if (tail) {
        try {
          const rich = await analyzeStacktraceRich(sessionId, tail);
          if (rich.frames.length > 0 && rich.aiPrompt) {
            prompt = rich.aiPrompt;
            onOpenStacktraceResult?.(tail);
          }
        } catch (err) {
          console.debug('[ide-console-stacktrace-fallback]', err);
        }
      }
      if (!prompt) {
        prompt = buildCommandFailurePrompt(currentTask, plain, 'fix');
      }
      if (onSendToChat) {
        await onSendToChat(prompt);
      }
    } finally {
      setDiagnosing(false);
    }
  };

  if (tasks.length === 0) {
    return (
      <div className="ide-dock-empty">
        <EmptyState
          title="暂无运行任务日志"
          description="在顶部工具栏点击「运行」启动项目配置，实时输出和可点击堆栈链接将显示在这里。"
        />
      </div>
    );
  }

  const currentTone = commandTaskTone(currentTask);

  return (
    <div className="ide-console-tab" aria-label="运行日志控制台">
      <div className="ide-console-head">
        <div className="ide-console-task-tabs" role="tablist" aria-label="运行任务标签">
          {tasks.map((task) => {
            const isSelected = task.taskId === currentTask?.taskId;
            const tone = commandTaskTone(task);
            const active = tone === 'running';
            return (
              <ActionButton
                key={task.taskId}
                role="tab"
                size="xs"
                variant="ghost"
                aria-selected={isSelected}
                title={task.command}
                className={`ide-console-task-btn${isSelected ? ' is-active' : ''}`}
                onClick={() => setSelectedTaskId(task.taskId)}
              >
                <span className={`ide-run-dot${active ? ' is-running' : ''}${tone === 'danger' ? ' is-failed' : ''}`} aria-hidden="true" />
                <span className="ide-console-task-label">{task.label}</span>
                {!active && task.exitCode !== null && task.exitCode !== undefined && (
                  <span className={`ide-exit-code${task.exitCode === 0 ? ' is-ok' : ' is-err'}`}>
                    {task.exitCode}
                  </span>
                )}
              </ActionButton>
            );
          })}
        </div>

        <div className="ide-console-actions">
          {currentTask && (
            <StatusPill tone={statusPillTone(currentTone)} size="sm" mono>
              {commandStatusLabel(currentTask)}
            </StatusPill>
          )}
          <input
            type="text"
            className="ide-console-search"
            value={searchQuery}
            placeholder="过滤日志…"
            aria-label="在运行日志中搜索"
            onChange={(e) => setSearchQuery(e.target.value)}
          />
          <ActionButton
            size="xs"
            variant="ghost"
            active={autoScroll}
            title="自动滚动到底部"
            onClick={() => setAutoScroll((prev) => !prev)}
          >
            自动滚动
          </ActionButton>
          <ActionButton
            size="xs"
            variant="ghost"
            title="清空当前控制台显示"
            onClick={() => {
              if (!currentTaskId) return;
              const len = (logByTask[currentTaskId]?.text ?? '').length;
              setClearOffsetByTask((prev) => ({ ...prev, [currentTaskId]: len }));
            }}
          >
            清空
          </ActionButton>
          {currentTaskActive && (
            <IconActionButton
              size="xs"
              variant="ghost"
              className="ide-btn-stop"
              label="停止当前任务"
              title="停止当前运行任务"
              disabled={stopping}
              icon={<IdeIcon name="stop" />}
              onClick={() => { void handleStopTask(); }}
            />
          )}
          <ActionButton
            id="ide-console-ai-diagnose"
            size="xs"
            variant="primary"
            disabled={!sessionId || !currentTask || diagnosing}
            icon={<IdeIcon name="sparkle" />}
            title="提取尾部报错日志并通过堆栈分析引擎直发 Pilot Agent 定位修复"
            onClick={() => { void handleDiagnoseError(); }}
          >
            {diagnosing ? '诊断中…' : 'AI 诊断当前报错'}
          </ActionButton>
        </div>
      </div>

      {logError && <div className="ide-inline-error" role="alert">{logError}</div>}

      <div ref={preRef} className="ide-console-output" role="log" aria-live="polite">
        {renderedLines.length === 0 ? (
          <div className="ide-console-placeholder">
            {currentTaskActive ? '等待进程输出…' : '（当前无日志输出）'}
          </div>
        ) : renderedLines.map((chunks, lineIdx) => (
          <div key={lineIdx} className="ide-console-line">
            {chunks.map((chunk, chunkIdx) => {
              if (chunk.link) {
                const link = chunk.link;
                return (
                  <ActionButton
                    key={chunkIdx}
                    size="xs"
                    variant="ghost"
                    className="ide-console-file-link"
                    title={`点击跳转到 ${link.path}:${link.line}`}
                    onClick={() => { void handleOpenFileLink(link); }}
                  >
                    {renderStyledParts(chunk.parts)}
                  </ActionButton>
                );
              }
              return <Fragment key={chunkIdx}>{renderStyledParts(chunk.parts)}</Fragment>;
            })}
          </div>
        ))}
      </div>
    </div>
  );
}
