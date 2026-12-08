import { useEffect, useState } from 'react';
import { useStore } from '../../store.js';
import { formatClock } from '../../thread-utils.js';
import { runPhase, runTone } from '../../lib/interaction.js';
import { StatusPill } from '../ui/StatusPill.js';

/** 顶栏运行态胶囊：按 1s tick 按需读取 lastEventAt，保持 60fps 标量订阅纪律。 */
export function RunStatus() {
  const running = useStore((state) => state.running);
  const runStartedAt = useStore((state) => state.runStartedAt);
  const phase = useStore(runPhase);
  const [, setTick] = useState(0);

  useEffect(() => {
    if (!running) return;
    const timer = setInterval(() => setTick((value) => value + 1), 1000);
    return () => clearInterval(timer);
  }, [running]);

  const now = Date.now();
  // 按 1s tick 按需读取 lastEventAt，避免每次 SSE 刷写（~60fps）都重渲染顶栏状态。
  const lastEventAt = running ? useStore.getState().lastEventAt : 0;
  const idleSeconds = running && lastEventAt ? Math.round((now - lastEventAt) / 1000) : 0;
  const stalled = running && runTone(phase) === 'running' && idleSeconds >= 75;
  const tone = runTone(phase, stalled);
  const label = stalled ? '暂无新进展' : phase;
  const detail = running && stalled
    ? `${label} · 已经 ${idleSeconds} 秒没有新事件，请检查执行情况`
    : phase === '就绪' ? '就绪，可以发送新消息' : phase;

  return (
    /* 保留 5 态 data-tone（ready/running/attention/error/paused）以对齐样式回归契约，语义色由 workbench-shell.css 提供 */
    <StatusPill
      id="run-state"
      size="md"
      className={`run-state state-${tone}`}
      data-tone={tone}
      title={detail}
    >
      <span className="run-state-label" role="status">{label}</span>
      {running && runStartedAt ? (
        <span className="run-state-time tabular-nums" aria-hidden="true">
          {formatClock(Math.round((now - runStartedAt) / 1000))}
        </span>
      ) : null}
    </StatusPill>
  );
}
