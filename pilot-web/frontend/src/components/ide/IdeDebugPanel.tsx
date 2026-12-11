import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { normalizePath } from '../../lib/diff.js';
import { errorInfo } from '../../lib/errors.js';
import {
  ideApi,
  type BreakpointSpec,
  type DebugControlAction,
  type DebugEvaluateResult,
  type DebugFrame
} from '../../lib/ide/ide-api.js';
import { formatIdeShortcut } from '../../lib/ide/ide-keymap.js';
import { useIdeStore } from '../../lib/ide/ide-store.js';
import { ActionButton, EmptyState, IconActionButton, StatusPill } from '../ui/index.js';
import { IdeIcon } from './IdeIcons.js';
import {
  DebugBreakpointsPane,
  DebugExceptionBreakpointsBar,
  DebugOutputPane,
  DebugVariableTreeNode,
  DebugWatchEvalPane,
  fetchExceptionBreakpoints,
  setDebugVariable,
  updateExceptionBreakpoints
} from './IdeDebugSubViews.js';
import {
  buildDebugSnapshotFallbackPrompt,
  type DebugConsoleEntry
} from './ide-helpers.js';
import { useDebugEventStream } from './useDebugEventStream.js';

interface IdeDebugPanelProps {
  sessionId: string | null;
  workspace: string;
  onSendToChat?: (prompt: string) => void | Promise<void>;
}

type DebugRightTab = 'eval' | 'breakpoints' | 'output';

const MAX_OUTPUT_LINES = 500;

function frameRootVarKey(frameId: string | number): string {
  return `frame:${String(frameId)}`;
}

/** JetBrains 风格真调试工作台：SSE 实时流、调用栈、可展开变量树、Watch/求值、断点总览与 AI 现场诊断。 */
export function IdeDebugPanel({ sessionId, workspace, onSendToChat }: IdeDebugPanelProps) {
  const debugSessions = useIdeStore((s) => s.debugSessions);
  const activeDebugId = useIdeStore((s) => s.activeDebugId);
  const pausedLocation = useIdeStore((s) => s.pausedLocation);
  const frames = useIdeStore((s) => s.frames);
  const variablesByRef = useIdeStore((s) => s.variablesByRef);
  const breakpointsMap = useIdeStore((s) => s.breakpoints);

  const [selectedFrameId, setSelectedFrameId] = useState<string | number | null>(null);
  const [selectedThreadId, setSelectedThreadId] = useState<string | number | null>(null);
  const [loadingFrames, setLoadingFrames] = useState(false);
  const [loadingVarRefs, setLoadingVarRefs] = useState<Record<string, boolean>>({});
  const [rightTab, setRightTab] = useState<DebugRightTab>('eval');
  const [evalInput, setEvalInput] = useState('');
  const [evaluating, setEvaluating] = useState(false);
  const [evalHistory, setEvalHistory] = useState<DebugEvaluateResult[]>([]);
  const [outputEntries, setOutputEntries] = useState<DebugConsoleEntry[]>([]);
  const [sseReconnectNonce, setSseReconnectNonce] = useState(0);
  const [controlBusy, setControlBusy] = useState(false);
  const [aiBusy, setAiBusy] = useState(false);
  const [excBreakpoints, setExcBreakpoints] = useState({ caught: false, uncaught: false });
  const [excBusy, setExcBusy] = useState(false);

  const outputSeqRef = useRef(0);
  const fetchSeqRef = useRef(0);

  const activeSession = useMemo(
    () => debugSessions.find((item) => item.id === activeDebugId) ?? null,
    [debugSessions, activeDebugId]
  );

  const allBreakpoints = useMemo<BreakpointSpec[]>(() => {
    const list: BreakpointSpec[] = [];
    for (const items of Object.values(breakpointsMap)) {
      for (const bp of items) list.push(bp);
    }
    return list.sort((a, b) => a.path.localeCompare(b.path) || a.line - b.line);
  }, [breakpointsMap]);

  const threadIds = useMemo(() => {
    const set = new Set<string | number>();
    for (const frame of frames) {
      if (frame.threadId !== undefined && frame.threadId !== null) set.add(frame.threadId);
    }
    return [...set];
  }, [frames]);

  const visibleFrames = useMemo(() => {
    if (selectedThreadId === null || threadIds.length <= 1) return frames;
    return frames.filter((frame) => frame.threadId === selectedThreadId);
  }, [frames, selectedThreadId, threadIds.length]);

  const effectiveFrameId = useMemo<string | number | null>(() => {
    if (selectedFrameId !== null && visibleFrames.some((f) => f.id === selectedFrameId)) {
      return selectedFrameId;
    }
    return visibleFrames[0]?.id ?? pausedLocation?.frameId ?? null;
  }, [selectedFrameId, visibleFrames, pausedLocation?.frameId]);

  const effectiveFrameIndex = useMemo(() => {
    if (effectiveFrameId === null) return -1;
    return visibleFrames.findIndex((f) => f.id === effectiveFrameId);
  }, [visibleFrames, effectiveFrameId]);

  const effectiveFrameMeta = useMemo(() => {
    if (effectiveFrameIndex >= 0) {
      const frame = visibleFrames[effectiveFrameIndex];
      return `#${effectiveFrameIndex} · ${frame.name}`;
    }
    return effectiveFrameId !== null ? `Frame #${String(effectiveFrameId).slice(0, 12)}` : '';
  }, [effectiveFrameIndex, visibleFrames, effectiveFrameId]);

  const rootVariables = effectiveFrameId !== null ? (variablesByRef[frameRootVarKey(effectiveFrameId)] ?? []) : [];

  const appendOutput = useCallback((category: DebugConsoleEntry['category'], text: string) => {
    if (!text) return;
    const id = `dbg-out-${++outputSeqRef.current}`;
    setOutputEntries((prev) => {
      const next = [...prev, { id, category, text, timestamp: Date.now() }];
      return next.length > MAX_OUTPUT_LINES ? next.slice(next.length - MAX_OUTPUT_LINES) : next;
    });
  }, []);

  const jumpToSource = useCallback((path: string, line: number, column?: number) => {
    const clean = normalizePath(path);
    if (!clean) return;
    void useIdeStore.getState().openFile(sessionId, workspace, clean, { line: Math.max(1, line), column });
  }, [sessionId, workspace]);

  const loadVariablesForFrame = useCallback(async (
    sid: string,
    debugId: string,
    frameId: string | number
  ) => {
    const key = frameRootVarKey(frameId);
    setLoadingVarRefs((prev) => ({ ...prev, [key]: true }));
    try {
      const vars = await ideApi.debugVariables(sid, debugId, frameId);
      useIdeStore.getState().setVariables(key, vars);
    } catch (err) {
      console.debug('[ide-debug-vars]', err);
    } finally {
      setLoadingVarRefs((prev) => ({ ...prev, [key]: false }));
    }
  }, []);

  const loadChildVariables = useCallback(async (frameId: string | number, ref: string | number) => {
    if (!sessionId || !activeDebugId) return;
    const key = `${frameId}:${String(ref)}`;
    setLoadingVarRefs((prev) => ({ ...prev, [key]: true }));
    try {
      const children = await ideApi.debugVariables(sessionId, activeDebugId, frameId, ref);
      useIdeStore.getState().setVariables(key, children);
    } catch (err) {
      console.debug('[ide-debug-child-vars]', err);
    } finally {
      setLoadingVarRefs((prev) => ({ ...prev, [key]: false }));
    }
  }, [sessionId, activeDebugId]);

  const hydratePausedSnapshot = useCallback(async (
    sid: string,
    debugId: string,
    hint: { path?: string; line?: number; frameId?: string | number; threadId?: string | number }
  ) => {
    const seq = ++fetchSeqRef.current;
    setLoadingFrames(true);
    try {
      const nextFrames = await ideApi.debugFrames(sid, debugId, hint.threadId);
      if (fetchSeqRef.current !== seq) return;
      useIdeStore.getState().setFrames(nextFrames);

      const topFrame = nextFrames[0];
      const targetFrameId = topFrame?.id ?? hint.frameId ?? 0;
      const targetThreadId = topFrame?.threadId ?? hint.threadId ?? 0;
      const targetPath = topFrame?.path ? normalizePath(topFrame.path) : hint.path;
      const targetLine = topFrame?.line ?? hint.line;

      setSelectedFrameId(targetFrameId);
      setSelectedThreadId(targetThreadId);
      if (targetPath && targetLine) {
        useIdeStore.getState().setPausedLocation({
          path: targetPath,
          line: targetLine,
          frameId: targetFrameId,
          threadId: targetThreadId
        });
        jumpToSource(targetPath, targetLine, topFrame?.column);
      }

      await loadVariablesForFrame(sid, debugId, targetFrameId);
      if (fetchSeqRef.current === seq) {
        void useIdeStore.getState().evaluateWatches(sid, targetFrameId);
      }
    } catch (err) {
      if (fetchSeqRef.current === seq) {
        appendOutput('stderr', `读取调用栈失败：${errorInfo(err).message}`);
      }
    } finally {
      if (fetchSeqRef.current === seq) setLoadingFrames(false);
    }
  }, [appendOutput, jumpToSource, loadVariablesForFrame]);

  // 会话切换时清空上一会话的帧选态、求值历史与调试输出
  useEffect(() => {
    setSelectedFrameId(null);
    setSelectedThreadId(null);
    setEvalHistory([]);
    setOutputEntries([]);
  }, [sessionId]);

  // 挂载时自动同步服务端已有的活跃调试会话
  useEffect(() => {
    if (!sessionId || activeDebugId) return;
    let alive = true;
    void ideApi.listDebugSessions(sessionId)
      .then((sessions) => {
        if (!alive || sessions.length === 0) return;
        const active = sessions.find((s) => s.status !== 'terminated') ?? sessions[0];
        if (active) useIdeStore.getState().applyDebugSession(active);
      })
      .catch((err) => { console.debug('[ide-debug-list]', err); });
    return () => { alive = false; };
  }, [sessionId, activeDebugId]);

  useEffect(() => {
    if (!activeDebugId) {
      setExcBreakpoints({ caught: false, uncaught: false });
      return;
    }
    let alive = true;
    void fetchExceptionBreakpoints(activeDebugId)
      .then((state) => { if (alive && state) setExcBreakpoints(state); })
      .catch((err) => { console.debug('[ide-debug-exc-sync]', err); });
    return () => { alive = false; };
  }, [activeDebugId]);

  const sseStatus = useDebugEventStream({
    sessionId,
    activeDebugId,
    reconnectNonce: sseReconnectNonce,
    onPaused: hydratePausedSnapshot,
    onOutput: appendOutput
  });

  const handleSelectFrame = (frame: DebugFrame) => {
    setSelectedFrameId(frame.id);
    if (frame.threadId !== undefined) setSelectedThreadId(frame.threadId);
    if (frame.path) jumpToSource(frame.path, frame.line, frame.column);
    if (sessionId && activeDebugId) {
      void loadVariablesForFrame(sessionId, activeDebugId, frame.id);
      void useIdeStore.getState().evaluateWatches(sessionId, frame.id);
    }
  };

  const handleControl = async (action: DebugControlAction) => {
    if (!sessionId || !activeDebugId || controlBusy) return;
    setControlBusy(true);
    try {
      await useIdeStore.getState().controlDebugSession(sessionId, action);
      if (action === 'terminate') {
        setSelectedFrameId(null);
        setSelectedThreadId(null);
        appendOutput('system', '已主动断开并终止调试会话。');
      }
    } catch (err) {
      useIdeStore.getState().setNotice({ tone: 'danger', text: `调试控制失败：${errorInfo(err).message}` });
    } finally {
      setControlBusy(false);
    }
  };

  const handleToggleExceptionBreakpoint = async (kind: 'caught' | 'uncaught') => {
    if (!activeDebugId || excBusy) return;
    const prev = excBreakpoints;
    const next = {
      caught: kind === 'caught' ? !prev.caught : prev.caught,
      uncaught: kind === 'uncaught' ? !prev.uncaught : prev.uncaught
    };
    setExcBreakpoints(next);
    setExcBusy(true);
    try {
      const saved = await updateExceptionBreakpoints(activeDebugId, next.caught, next.uncaught);
      setExcBreakpoints(saved);
    } catch (err) {
      setExcBreakpoints(prev);
      useIdeStore.getState().setNotice({ tone: 'danger', text: `异常断点设置失败：${errorInfo(err).message}` });
    } finally {
      setExcBusy(false);
    }
  };

  const handleSetVariable = useCallback(async (
    frameId: string | number,
    name: string,
    value: string,
    scope?: string
  ): Promise<boolean> => {
    if (!activeDebugId) return false;
    try {
      const res = await setDebugVariable(activeDebugId, { frameId: String(frameId), scope: scope ?? 'local', name, value });
      if (!res.ok) {
        useIdeStore.getState().setNotice({ tone: 'danger', text: res.error || `修改 ${name} 失败` });
        return false;
      }
      if (sessionId) {
        await loadVariablesForFrame(sessionId, activeDebugId, frameId);
        void useIdeStore.getState().evaluateWatches(sessionId, frameId);
      }
      useIdeStore.getState().setNotice({ tone: 'ok', text: `已更新 ${name} = ${res.value ?? value}` });
      return true;
    } catch (err) {
      useIdeStore.getState().setNotice({ tone: 'danger', text: `修改变量失败：${errorInfo(err).message}` });
      return false;
    }
  }, [activeDebugId, sessionId, loadVariablesForFrame]);

  const handleEvaluateExpression = async (expr: string) => {
    if (!sessionId || !activeDebugId || effectiveFrameId === null || !expr) return;
    setEvaluating(true);
    try {
      const res = await ideApi.debugEvaluate(sessionId, activeDebugId, effectiveFrameId, expr);
      setEvalHistory((prev) => [res, ...prev].slice(0, 30));
      setEvalInput('');
    } catch (err) {
      setEvalHistory((prev) => [{ expression: expr, result: '', error: errorInfo(err).message || '求值失败' }, ...prev].slice(0, 30));
    } finally {
      setEvaluating(false);
    }
  };

  const handleAiAnalyzeSnapshot = async () => {
    if (!sessionId || !activeDebugId || aiBusy) return;
    setAiBusy(true);
    try {
      let prompt = '';
      try {
        const snapshot = await useIdeStore.getState().fetchDebugAiSnapshot(sessionId, effectiveFrameId ?? undefined);
        prompt = snapshot?.prompt?.trim() || '';
      } catch (err) {
        console.debug('[ide-debug-ai-snapshot-fallback]', err);
      }
      if (!prompt) {
        prompt = buildDebugSnapshotFallbackPrompt(activeSession, pausedLocation, visibleFrames, rootVariables);
      }
      if (onSendToChat) {
        await onSendToChat(prompt);
      }
    } finally {
      setAiBusy(false);
    }
  };

  const isPaused = Boolean(pausedLocation || activeSession?.status === 'paused');
  const isTerminated = !activeDebugId || activeSession?.status === 'terminated';

  let statusTone: 'ok' | 'warn' | 'neutral' | 'info' = 'neutral';
  let statusText = '未连接调试器';
  if (isPaused && pausedLocation) {
    statusTone = 'warn';
    const file = pausedLocation.path.split('/').pop() || pausedLocation.path;
    statusText = `已暂停 · ${file}:${pausedLocation.line}`;
  } else if (activeDebugId && !isTerminated) {
    statusTone = 'ok';
    statusText = activeSession?.port ? `运行中 :${activeSession.port}` : '调试运行中';
  } else if (activeSession?.status === 'terminated') {
    statusTone = 'neutral';
    statusText = '会话已结束';
  }

  return (
    <div className="ide-debug-panel" aria-label="IDE 调试工作台">
      <div className="ide-debug-toolbar">
        <div className="ide-debug-controls" role="group" aria-label="调试步进控制">
          {debugSessions.length > 1 && (
            <div className="ide-thread-pills" role="group" aria-label="切换活跃调试会话">
              {debugSessions.map((sess) => (
                <ActionButton
                  key={sess.id}
                  size="xs"
                  variant="ghost"
                  active={sess.id === activeDebugId}
                  onClick={() => useIdeStore.getState().applyDebugSession(sess)}
                >
                  {sess.name || sess.id}
                </ActionButton>
              ))}
            </div>
          )}
          <StatusPill tone={statusTone} size="sm" mono dot={statusTone === 'ok' || statusTone === 'warn'}>
            {statusText}
          </StatusPill>

          <IconActionButton id="ide-dbg-resume" size="xs" variant="ghost" className="ide-btn-resume" label="继续执行"
            title={`继续执行 (${formatIdeShortcut('debug-resume', 'jetbrains')})`}
            disabled={isTerminated || !isPaused || controlBusy} icon={<IdeIcon name="resume" />}
            onClick={() => { void handleControl('resume'); }} />
          <IconActionButton id="ide-dbg-step-over" size="xs" variant="ghost" className="ide-btn-step" label="步过 (Step Over)"
            title={`步过 (${formatIdeShortcut('debug-step-over', 'jetbrains')})`}
            disabled={isTerminated || !isPaused || controlBusy} icon={<IdeIcon name="step-over" />}
            onClick={() => { void handleControl('step-over'); }} />
          <IconActionButton id="ide-dbg-step-into" size="xs" variant="ghost" className="ide-btn-step" label="步入 (Step Into)"
            title={`步入 (${formatIdeShortcut('debug-step-into', 'jetbrains')})`}
            disabled={isTerminated || !isPaused || controlBusy} icon={<IdeIcon name="step-into" />}
            onClick={() => { void handleControl('step-into'); }} />
          <IconActionButton id="ide-dbg-step-out" size="xs" variant="ghost" className="ide-btn-step" label="步出 (Step Out)"
            title={`步出 (${formatIdeShortcut('debug-step-out', 'jetbrains')})`}
            disabled={isTerminated || !isPaused || controlBusy} icon={<IdeIcon name="step-out" />}
            onClick={() => { void handleControl('step-out'); }} />
          <IconActionButton id="ide-dbg-pause" size="xs" variant="ghost" className="ide-btn-pause" label="暂停线程"
            title="暂停当前运行中的进程" disabled={isTerminated || isPaused || controlBusy}
            icon={<IdeIcon name="pause" />} onClick={() => { void handleControl('pause'); }} />
          <IconActionButton id="ide-dbg-stop" size="xs" variant="ghost" className="ide-btn-stop" label="断开并停止调试"
            title="断开并停止调试会话" disabled={!activeDebugId || controlBusy}
            icon={<IdeIcon name="stop" />} onClick={() => { void handleControl('terminate'); }} />

          <DebugExceptionBreakpointsBar
            caught={excBreakpoints.caught}
            uncaught={excBreakpoints.uncaught}
            disabled={!activeDebugId || isTerminated || excBusy}
            onToggle={(kind) => { void handleToggleExceptionBreakpoint(kind); }}
          />

          {activeDebugId && sseStatus === 'closed' && !isTerminated && (
            <ActionButton size="xs" variant="subtle" onClick={() => setSseReconnectNonce((n) => n + 1)}>
              重连事件流
            </ActionButton>
          )}
        </div>

        <div className="ide-debug-toolbar-right">
          <ActionButton id="ide-dbg-ai-snapshot" size="xs" variant="primary"
            disabled={!sessionId || !activeDebugId || aiBusy} icon={<IdeIcon name="sparkle" />}
            title="采集当前断点源码±30行、完整调用栈与局部变量，直发右侧 Pilot Agent 深度诊断"
            onClick={() => { void handleAiAnalyzeSnapshot(); }}>
            {aiBusy ? '采集中…' : 'AI 分析当前断点现场'}
          </ActionButton>
        </div>
      </div>

      <div className="ide-debug-grid">
        {/* Column 1: Threads & Call Stack */}
        <section className="ide-debug-col" aria-label="调用栈">
          <div className="ide-debug-col-head">
            <span>调用栈 ({visibleFrames.length})</span>
            {threadIds.length > 1 && (
              <div className="ide-thread-pills">
                {threadIds.map((tid) => (
                  <ActionButton
                    key={String(tid)}
                    size="xs"
                    variant="ghost"
                    active={selectedThreadId === tid}
                    onClick={() => setSelectedThreadId(tid)}
                  >
                    T-{String(tid)}
                  </ActionButton>
                ))}
              </div>
            )}
          </div>
          <div className="ide-debug-col-body">
            {!activeDebugId && (
              <EmptyState
                title="尚未建立调试会话"
                description="点击顶部工具栏「Debug」启动或「Attach」附着到本机端口（如 5005 / 9229）。"
              />
            )}
            {activeDebugId && loadingFrames && <div className="ide-debug-note">正在读取调用栈…</div>}
            {activeDebugId && !loadingFrames && visibleFrames.length === 0 && (
              <div className="ide-debug-note">
                {isPaused ? '当前未返回可显示的调用栈帧。' : '进程运行中，命中断点或点击「暂停」后展示调用栈。'}
              </div>
            )}
            {visibleFrames.map((frame, idx) => {
              const isSelected = frame.id === effectiveFrameId;
              const shortPath = frame.path ? (frame.path.split('/').pop() || frame.path) : (frame.source || 'native');
              return (
                <ActionButton
                  key={`${String(frame.id)}:${idx}`}
                  size="xs"
                  variant="ghost"
                  className={`ide-frame-row${isSelected ? ' is-selected' : ''}`}
                  title={frame.path ? `${frame.name} — ${frame.path}:${frame.line}` : frame.name}
                  onClick={() => handleSelectFrame(frame)}
                >
                  <span className="ide-frame-name">{frame.name}</span>
                  <span className="ide-frame-loc">{shortPath}:{frame.line}</span>
                </ActionButton>
              );
            })}
          </div>
        </section>

        {/* Column 2: Variables Tree */}
        <section className="ide-debug-col" aria-label="变量树">
          <div className="ide-debug-col-head">
            <span>变量 ({rootVariables.length})</span>
            {effectiveFrameMeta && (
              <span className="ide-debug-col-meta" title={effectiveFrameMeta}>{effectiveFrameMeta}</span>
            )}
          </div>
          <div className="ide-debug-col-body">
            {effectiveFrameId === null && (
              <div className="ide-debug-note">暂停于断点后将在此展示局部变量与可展开对象树。</div>
            )}
            {effectiveFrameId !== null && loadingVarRefs[frameRootVarKey(effectiveFrameId)] && (
              <div className="ide-debug-note">正在读取变量…</div>
            )}
            {effectiveFrameId !== null && !loadingVarRefs[frameRootVarKey(effectiveFrameId)] && rootVariables.length === 0 && (
              <div className="ide-debug-note">当前栈帧暂无局部变量。</div>
            )}
            {effectiveFrameId !== null && rootVariables.map((variable, idx) => (
              <DebugVariableTreeNode
                key={`${variable.name}:${idx}`}
                variable={variable}
                frameId={effectiveFrameId}
                depth={0}
                variablesByRef={variablesByRef}
                loadingRefs={loadingVarRefs}
                onLoadChildren={loadChildVariables}
                canEdit={Boolean(activeDebugId && isPaused && !isTerminated)}
                scope="local"
                onSetVariable={handleSetVariable}
              />
            ))}
          </div>
        </section>

        {/* Column 3: Watch & Eval / Breakpoints / Output */}
        <section className="ide-debug-col" aria-label="表达式求值与断点管理">
          <div className="ide-debug-col-head ide-debug-subtabs" role="tablist" aria-label="调试辅助视图">
            <ActionButton role="tab" size="xs" variant="ghost" aria-selected={rightTab === 'eval'}
              className={`ide-debug-subtab${rightTab === 'eval' ? ' is-active' : ''}`}
              onClick={() => setRightTab('eval')}>
              Watch &amp; 求值
            </ActionButton>
            <ActionButton role="tab" size="xs" variant="ghost" aria-selected={rightTab === 'breakpoints'}
              className={`ide-debug-subtab${rightTab === 'breakpoints' ? ' is-active' : ''}`}
              onClick={() => setRightTab('breakpoints')}>
              断点 ({allBreakpoints.length})
            </ActionButton>
            <ActionButton role="tab" size="xs" variant="ghost" aria-selected={rightTab === 'output'}
              className={`ide-debug-subtab${rightTab === 'output' ? ' is-active' : ''}`}
              onClick={() => setRightTab('output')}>
              输出 ({outputEntries.length})
            </ActionButton>
          </div>

          {rightTab === 'eval' && (
            <DebugWatchEvalPane
              canEvaluate={Boolean(sessionId && activeDebugId && isPaused && effectiveFrameId !== null)}
              evalInput={evalInput}
              evaluating={evaluating}
              evalHistory={evalHistory}
              onInputChange={setEvalInput}
              onEvaluate={handleEvaluateExpression}
              onAddWatch={(expr) => {
                useIdeStore.getState().addWatch(expr);
                if (sessionId && effectiveFrameId !== null && isPaused) {
                  void useIdeStore.getState().evaluateWatches(sessionId, effectiveFrameId);
                }
              }}
              onRemoveWatch={(id) => useIdeStore.getState().removeWatch(id)}
            />
          )}

          {rightTab === 'breakpoints' && (
            <DebugBreakpointsPane
              sessionId={sessionId}
              allBreakpoints={allBreakpoints}
              onJumpToFile={(path, line) => jumpToSource(path, line)}
            />
          )}

          {rightTab === 'output' && (
            <DebugOutputPane
              entries={outputEntries}
              onClear={() => setOutputEntries([])}
            />
          )}
        </section>
      </div>
    </div>
  );
}
