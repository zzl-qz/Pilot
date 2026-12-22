import { memo, useEffect, useMemo } from 'react';
import type { ToolRow as ToolView } from '../../types/thread.js';
import { useStore } from '../../store.js';
import { navigateToIdeOrInspector } from '../../lib/navigation.js';
import { isCommandActive, stripAnsi } from '../../lib/command-tasks.js';
import { formatProcessDuration, parseToolDisplay, toolLabel } from '../../lib/tool-meta.js';
import { formatClock } from '../../thread-utils.js';
import { ActionButton } from '../ui/index.js';
import { elapsedSeconds } from './process-helpers.js';
import { ProcessKindIcon } from './ProcessKindIcon.js';

/** 折叠态活跃工具执行流：极简时间线点 + 14px 线性图标 + 流光动词 + 等宽目标胶囊 + 实时耗时。 */
export const LiveActivityStrip = memo(function LiveActivityStrip({ tools }: { tools: ToolView[] }) {
  if (!tools.length) return null;
  return (
    <div className="tool-group-live-feed" role="status" aria-live="polite">
      {tools.map((tool) => {
        const display = parseToolDisplay(tool);
        const sec = tool.startedAt != null ? elapsedSeconds(tool.startedAt, null) : null;
        return (
          <div key={tool.callId} className="tool-live-row">
            <span className="tool-live-dot" aria-hidden="true" />
            <ProcessKindIcon kind={display.kind} />
            <span className="tool-live-name pilot-shimmer process-live-shimmer">{toolLabel(tool.name)}</span>
            {display.primary && (
              <span className="tool-live-target" title={display.fullTarget || display.primary}>
                {display.primary}
              </span>
            )}
            {sec != null && sec >= 1 && (
              <span className="tool-live-time tabular-nums">{formatProcessDuration(sec)}</span>
            )}
          </div>
        );
      })}
    </div>
  );
});

/** 长时间运行命令的实时输出尾片：提供停止命令与查看完整日志入口。 */
export function LiveCommandTail({ seconds }: { seconds: number }) {
  const commandLog = useStore((state) => state.commandLog);
  const commandLogTaskId = useStore((state) => state.commandLogTaskId);
  const runningTask = useStore((state) => (state.commandTasks || []).find((task) => isCommandActive(task)));
  const runningTaskId = runningTask?.taskId || runningTask?.id || null;

  useEffect(() => {
    if (!runningTask || !runningTaskId) return undefined;
    const pull = () => {
      const state = useStore.getState();
      const fresh = (state.commandTasks || []).find((task) => (task.taskId || task.id) === runningTaskId);
      if (fresh && isCommandActive(fresh)) void state.loadCommandLog(fresh);
    };
    pull();
    const timer = setInterval(pull, 2000);
    return () => clearInterval(timer);
  }, [runningTaskId]);

  const tailLines = useMemo(() => {
    if (!runningTaskId || (commandLogTaskId && commandLogTaskId !== runningTaskId)) return [];
    const raw = stripAnsi(commandLog?.text || '').split(/\r?\n/).filter((line) => line.trim().length > 0);
    return raw.slice(-6);
  }, [commandLog?.text, commandLogTaskId, runningTaskId]);

  if (!runningTaskId && seconds < 10) return null;
  return (
    <div className="tool-live-tail" role="status">
      <div className="tool-live-tail-head">
        <span className="tabular-nums">命令已运行 {formatClock(seconds)}</span>
        <div className="tool-body-actions">
          {runningTask && (
            <ActionButton
              variant="danger"
              size="xs"
              className="tool-body-action"
              label="停止命令"
              onClick={() => void useStore.getState().stopCommand(runningTask)}
            />
          )}
          <ActionButton
            variant="ghost"
            size="xs"
            className="tool-body-action"
            label="完整日志"
            onClick={() => navigateToIdeOrInspector('commands')}
          />
        </div>
      </div>
      {tailLines.length > 0 && (
        <pre className="tool-live-tail-log">{tailLines.join('\n')}</pre>
      )}
    </div>
  );
}
