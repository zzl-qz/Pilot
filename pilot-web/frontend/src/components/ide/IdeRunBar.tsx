import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { errorInfo } from '../../lib/errors.js';
import { ideApi, type ActiveRun, type BreakpointSpec } from '../../lib/ide/ide-api.js';
import { formatIdeShortcut } from '../../lib/ide/ide-keymap.js';
import { useIdeStore } from '../../lib/ide/ide-store.js';
import { useStore } from '../../store.js';
import { Icon } from '../Icon.js';
import { ActionButton, IconActionButton, StatusPill } from '../ui/index.js';
import { IdeIcon, IdeRunKindIcon } from './IdeIcons.js';
import { IdeAttachPopover, IdeRunConfigEditorPopover } from './IdeRunBarPopovers.js';
import {
  extractStartedRuns,
  findActiveRunForConfig,
  isActiveRunStatus,
  resolveRunDebugKind,
  runConfigKindBadge,
  type ExtendedRunConfig
} from './ide-helpers.js';

interface IdeRunBarProps {
  sessionId: string | null;
  workspace: string;
  leftCollapsed: boolean;
  onToggleLeft: () => void;
  agentOpen: boolean;
  onToggleAgent: () => void;
}

type PopoverMode = 'configs' | 'attach' | 'edit' | null;

const ATTACH_RETRY_DELAYS_MS = [260, 450, 700, 1000, 1400, 1800, 2200, 2600, 3000];

function waitMs(ms: number): Promise<void> {
  return new Promise((resolve) => { setTimeout(resolve, ms); });
}

/** JetBrains IDEA 风格顶部运行与调试工具栏。 */
export function IdeRunBar({
  sessionId,
  workspace,
  leftCollapsed,
  onToggleLeft,
  agentOpen,
  onToggleAgent
}: IdeRunBarProps) {
  const runConfigs = useIdeStore((s) => s.runConfigs) as ExtendedRunConfig[];
  const activeRuns = useIdeStore((s) => s.activeRuns);
  const selectedConfigId = useIdeStore((s) => s.selectedConfigId);
  const activeDebugId = useIdeStore((s) => s.activeDebugId);
  const pausedLocation = useIdeStore((s) => s.pausedLocation);
  const navHistory = useIdeStore((s) => s.navHistory);
  const navIndex = useIdeStore((s) => s.navIndex);
  const runCommandRequest = useIdeStore((s) => s.runCommandRequest);
  const bottomDockOpen = useIdeStore((s) => s.bottomDockOpen);
  const diagnostics = useIdeStore((s) => s.diagnostics);

  const [popover, setPopover] = useState<PopoverMode>(null);
  const [editingConfig, setEditingConfig] = useState<ExtendedRunConfig | null>(null);
  const [busyAction, setBusyAction] = useState<'run' | 'debug' | 'restart' | 'stop' | null>(null);
  const [attachProgress, setAttachProgress] = useState('');

  const dropdownRef = useRef<HTMLDivElement | null>(null);
  const attachCancelRef = useRef(0);
  const lastRunCmdNonceRef = useRef(runCommandRequest?.nonce ?? 0);

  useEffect(() => () => { attachCancelRef.current += 1; }, []);

  // 会话切换时中止旧会话的调试附着重试并关闭浮层
  useEffect(() => {
    attachCancelRef.current += 1;
    setAttachProgress('');
    setPopover(null);
  }, [sessionId]);

  useEffect(() => {
    if (popover !== 'configs') return;
    const onPointerDown = (event: PointerEvent) => {
      if (dropdownRef.current && !dropdownRef.current.contains(event.target as Node)) setPopover(null);
    };
    const onKeyDown = (event: KeyboardEvent) => {
      if (event.key === 'Escape') setPopover(null);
    };
    document.addEventListener('pointerdown', onPointerDown);
    document.addEventListener('keydown', onKeyDown);
    return () => {
      document.removeEventListener('pointerdown', onPointerDown);
      document.removeEventListener('keydown', onKeyDown);
    };
  }, [popover]);

  const selectedConfig = useMemo<ExtendedRunConfig | null>(() => {
    if (runConfigs.length === 0) return null;
    return runConfigs.find((cfg) => cfg.id === selectedConfigId) ?? runConfigs[0];
  }, [runConfigs, selectedConfigId]);

  const runningByConfig = useMemo(() => {
    const map = new Map<string, ActiveRun>();
    for (const run of activeRuns) {
      if (isActiveRunStatus(run.status)) map.set(run.configId, run);
    }
    return map;
  }, [activeRuns]);

  const selectedActiveRun = useMemo(
    () => findActiveRunForConfig(selectedConfig, runningByConfig, runConfigs),
    [selectedConfig, runningByConfig, runConfigs]
  );
  const activeRunCount = runningByConfig.size;
  const debugKind = useMemo(
    () => resolveRunDebugKind(selectedConfig, runConfigs),
    [selectedConfig, runConfigs]
  );
  const canDebugSelected = debugKind === 'java_jdi' || debugKind === 'node_inspector';
  const errorCount = useMemo(
    () => diagnostics.filter((item) => item.severity === 'error').length,
    [diagnostics]
  );

  const attachWithRetry = useCallback(async (
    sid: string,
    port: number,
    kind: string,
    label: string
  ) => {
    const token = ++attachCancelRef.current;
    const ide = useIdeStore.getState();
    const breakpoints: BreakpointSpec[] = Object.values(ide.breakpoints).flat().filter((bp) => bp.enabled);
    let lastErr: unknown = null;
    for (let attempt = 0; attempt < ATTACH_RETRY_DELAYS_MS.length; attempt += 1) {
      if (attachCancelRef.current !== token) return;
      setAttachProgress(`等待端口 ${port} (${attempt + 1}/${ATTACH_RETRY_DELAYS_MS.length})…`);
      try {
        await ide.attachDebugSession(sid, { runtime: kind, kind, host: '127.0.0.1', port, name: label, breakpoints });
        if (attachCancelRef.current !== token) return;
        setAttachProgress('');
        ide.setBottomDock(true, 'debug');
        ide.setNotice({ tone: 'ok', text: `已连接调试器：${label} (:${port})` });
        return;
      } catch (err) {
        lastErr = err;
        if (attempt < ATTACH_RETRY_DELAYS_MS.length - 1) {
          await waitMs(ATTACH_RETRY_DELAYS_MS[attempt]);
        }
      }
    }
    if (attachCancelRef.current === token) {
      setAttachProgress('');
      useIdeStore.getState().setNotice({
        tone: 'warn',
        text: `进程已启动但暂未能附着端口 ${port}：${errorInfo(lastErr).message || '可稍后点击 Attach 手动连接'}`
      });
    }
  }, []);

  const syncAfterRunChange = useCallback(async (sid: string) => {
    await Promise.allSettled([
      useIdeStore.getState().loadRunConfigs(sid),
      useStore.getState().loadCommandTasks()
    ]);
  }, []);

  const applyStartedRuns = useCallback(async (
    sid: string,
    config: ExtendedRunConfig,
    rawResult: unknown,
    mode: 'run' | 'debug'
  ) => {
    const startedRuns = extractStartedRuns(rawResult, config.id, mode);
    const ide = useIdeStore.getState();
    useIdeStore.setState((prev) => {
      const nextRuns = [...prev.activeRuns];
      let nextDebugId = prev.activeDebugId;
      for (const run of startedRuns) {
        const named: ActiveRun = { ...run, name: run.name || config.name };
        const idx = nextRuns.findIndex((item) => item.runId === named.runId || item.configId === named.configId);
        if (idx >= 0) nextRuns[idx] = named;
        else nextRuns.unshift(named);
        if (named.debugId) nextDebugId = named.debugId;
      }
      return {
        activeRuns: nextRuns,
        activeDebugId: nextDebugId,
        bottomDockOpen: true,
        bottomDockTab: mode === 'debug' ? 'debug' : 'run'
      };
    });
    void syncAfterRunChange(sid);

    if (mode === 'debug') {
      const debugRun = startedRuns.find((r) => r.debugPort != null || r.debugId) ?? startedRuns[0];
      if (debugRun && !debugRun.debugId && debugRun.debugPort != null) {
        const effectiveKind = debugKind !== 'none' ? debugKind : 'java_jdi';
        await attachWithRetry(sid, debugRun.debugPort, effectiveKind, config.name);
      } else if (debugRun?.debugId) {
        await ide.syncActiveDebugBreakpoints(sid);
        ide.setNotice({ tone: 'ok', text: `已启动调试：${config.name}` });
      }
    } else {
      ide.setNotice({ tone: 'ok', text: `已启动：${config.name}` });
    }
  }, [attachWithRetry, debugKind, syncAfterRunChange]);

  const handleStart = useCallback(async (mode: 'run' | 'debug') => {
    if (!sessionId || !selectedConfig || busyAction) return;
    if (mode === 'debug' && !canDebugSelected) {
      useIdeStore.getState().setNotice({
        tone: 'warn',
        text: `当前配置 (${runConfigKindBadge(selectedConfig.kind)}) 不支持直接断点调试，可使用 Attach 连接调试端口`
      });
      return;
    }
    setBusyAction(mode);
    try {
      const raw = await ideApi.startRunConfig(sessionId, selectedConfig.id, { mode });
      await applyStartedRuns(sessionId, selectedConfig, raw, mode);
    } catch (err) {
      useIdeStore.getState().setNotice({
        tone: 'danger',
        text: `${mode === 'debug' ? '启动调试' : '启动运行'}失败：${errorInfo(err).message}`
      });
    } finally {
      setBusyAction(null);
    }
  }, [sessionId, selectedConfig, busyAction, canDebugSelected, applyStartedRuns]);

  const handleRestart = async () => {
    if (!sessionId || !selectedConfig || busyAction) return;
    const restartMode: 'run' | 'debug' = selectedActiveRun?.mode === 'debug' ? 'debug' : 'run';
    setBusyAction('restart');
    attachCancelRef.current += 1;
    setAttachProgress('');
    try {
      const raw = await ideApi.restartRunConfig(sessionId, selectedConfig.id, { mode: restartMode });
      await applyStartedRuns(sessionId, selectedConfig, raw, restartMode);
    } catch (err) {
      useIdeStore.getState().setNotice({ tone: 'danger', text: `重启失败：${errorInfo(err).message}` });
    } finally {
      setBusyAction(null);
    }
  };

  const handleStop = useCallback(async () => {
    if (!sessionId || !selectedConfig || busyAction) return;
    setBusyAction('stop');
    attachCancelRef.current += 1;
    setAttachProgress('');
    try {
      await useIdeStore.getState().stopRunConfig(sessionId, selectedConfig.id);
      if (selectedActiveRun?.mode === 'debug' && activeDebugId) {
        await useIdeStore.getState().controlDebugSession(sessionId, 'terminate');
      }
      await syncAfterRunChange(sessionId);
      useIdeStore.getState().setNotice({ tone: 'info', text: `已停止：${selectedConfig.name}` });
    } catch (err) {
      useIdeStore.getState().setNotice({ tone: 'danger', text: `停止失败：${errorInfo(err).message}` });
    } finally {
      setBusyAction(null);
    }
  }, [sessionId, selectedConfig, busyAction, selectedActiveRun, activeDebugId, syncAfterRunChange]);

  // 响应 IDEA 全局快捷键 ⌃R / Shift+F10（运行）、⌃D / Shift+F9（调试）、⌘F2 / Ctrl+F2（停止）
  useEffect(() => {
    if (!runCommandRequest || runCommandRequest.nonce <= lastRunCmdNonceRef.current) return;
    lastRunCmdNonceRef.current = runCommandRequest.nonce;
    if (runCommandRequest.kind === 'run') void handleStart('run');
    else if (runCommandRequest.kind === 'debug') void handleStart('debug');
    else if (runCommandRequest.kind === 'stop' && selectedActiveRun) void handleStop();
  }, [runCommandRequest, handleStart, handleStop, selectedActiveRun]);

  const handleDeleteConfig = async (config: ExtendedRunConfig) => {
    if (!sessionId) return;
    try {
      await useIdeStore.getState().deleteRunConfig(sessionId, config.id);
      useIdeStore.getState().setNotice({ tone: 'info', text: `已删除配置：${config.name}` });
    } catch (err) {
      useIdeStore.getState().setNotice({ tone: 'danger', text: `删除配置失败：${errorInfo(err).message}` });
    }
  };

  const searchHint = formatIdeShortcut('search-everywhere', 'jetbrains');
  const findFilesHint = formatIdeShortcut('find-in-files', 'jetbrains');
  const backHint = formatIdeShortcut('navigate-back', 'jetbrains');
  const forwardHint = formatIdeShortcut('navigate-forward', 'jetbrains');
  const runHint = formatIdeShortcut('run-current', 'jetbrains');
  const debugHint = formatIdeShortcut('debug-current', 'jetbrains');
  const stopHint = formatIdeShortcut('stop-current', 'jetbrains');
  const canGoBack = navIndex > 0;
  const canGoForward = navIndex >= 0 && navIndex < navHistory.length - 1;
  let debugDisabledReason = '请先选择或新建一个运行配置';
  if (selectedConfig) {
    debugDisabledReason = canDebugSelected
      ? `以调试模式启动 ${selectedConfig.name} (${debugHint})`
      : `当前配置 (${runConfigKindBadge(selectedConfig.kind)}) 未配置 Java JDI 或 Node Inspector 调试命令`;
  }

  return (
    <div className="ide-runbar" role="toolbar" aria-label="IDE 运行与调试工具栏">
      <div className="ide-runbar-left">
        <IconActionButton
          size="xs"
          variant="ghost"
          active={!leftCollapsed}
          label={leftCollapsed ? '展开项目探索栏' : '收起项目探索栏'}
          title={leftCollapsed ? '展开项目探索栏' : '收起项目探索栏'}
          icon={<IdeIcon name="panel-left" />}
          onClick={onToggleLeft}
        />

        <div className="ide-nav-history" role="group" aria-label="光标导航历史">
          <IconActionButton
            id="ide-btn-nav-back"
            size="xs"
            variant="ghost"
            label="光标后退"
            title={`后退到上一光标位置 (${backHint})`}
            disabled={!canGoBack}
            icon={<IdeIcon name="nav-back" />}
            onClick={() => { void useIdeStore.getState().navigateBack(sessionId, workspace); }}
          />
          <IconActionButton
            id="ide-btn-nav-forward"
            size="xs"
            variant="ghost"
            label="光标前进"
            title={`前进到下一光标位置 (${forwardHint})`}
            disabled={!canGoForward}
            icon={<IdeIcon name="nav-forward" />}
            onClick={() => { void useIdeStore.getState().navigateForward(sessionId, workspace); }}
          />
        </div>

        <span className="ide-runbar-sep" aria-hidden="true" />

        <div ref={dropdownRef} className="ide-config-picker">
          <ActionButton
            id="ide-run-config-select"
            size="xs"
            variant="secondary"
            className="ide-config-trigger"
            aria-haspopup="listbox"
            aria-expanded={popover === 'configs'}
            title={selectedConfig ? `${selectedConfig.name} — ${selectedConfig.command || selectedConfig.kind}` : '选择或新建运行配置'}
            onClick={() => setPopover((prev) => (prev === 'configs' ? null : 'configs'))}
          >
            {selectedActiveRun && <span className="ide-run-dot is-running" aria-label="运行中" />}
            <IdeRunKindIcon kind={selectedConfig?.kind ?? 'shell'} />
            <span className="ide-config-name">
              {selectedConfig ? selectedConfig.name : '暂无运行配置'}
            </span>
            <Icon name="chevron" className="ide-config-chevron" />
          </ActionButton>

          {popover === 'configs' && (
            <div className="ide-popover ide-config-menu" role="listbox" aria-label="运行配置列表">
              <div className="ide-config-menu-list">
                {runConfigs.length === 0 ? (
                  <div className="ide-config-empty">工作区未探测到默认配置，可点击下方新建。</div>
                ) : runConfigs.map((cfg) => {
                  const isSelected = cfg.id === selectedConfig?.id;
                  const isRunning = Boolean(findActiveRunForConfig(cfg, runningByConfig, runConfigs));
                  const cfgDebugKind = resolveRunDebugKind(cfg, runConfigs);
                  return (
                    <div key={cfg.id} className={`ide-config-option-row${isSelected ? ' is-selected' : ''}`}>
                      <ActionButton
                        role="option"
                        size="xs"
                        variant="ghost"
                        aria-selected={isSelected}
                        className="ide-config-option-btn"
                        onClick={() => {
                          useIdeStore.getState().selectRunConfig(cfg.id);
                          setPopover(null);
                        }}
                      >
                        <span className={`ide-run-dot${isRunning ? ' is-running' : ''}`} aria-hidden="true" />
                        <IdeRunKindIcon kind={cfg.kind} />
                        <span className="ide-config-option-text">
                          <span className="ide-config-option-title">{cfg.name}</span>
                          <span className="ide-config-option-sub">
                            {cfg.command || (cfg.kind === 'compound' ? `复合 (${cfg.compoundIds?.length ?? 0} 项)` : cfg.kind)}
                          </span>
                        </span>
                        {cfgDebugKind !== 'none' && <StatusPill tone="info" size="sm">Debug</StatusPill>}
                        {cfg.autoDetected && <StatusPill tone="neutral" size="sm">自动</StatusPill>}
                      </ActionButton>
                      <div className="ide-config-option-ops">
                        <IconActionButton
                          size="xs"
                          variant="ghost"
                          label={`编辑 ${cfg.name}`}
                          title={cfg.autoDetected ? '基于此自动探测配置创建自定义副本' : '编辑配置'}
                          icon={<Icon name="edit" />}
                          onClick={() => {
                            setEditingConfig(cfg);
                            setPopover('edit');
                          }}
                        />
                        {!cfg.autoDetected && (
                          <IconActionButton
                            size="xs"
                            variant="ghost"
                            label={`删除 ${cfg.name}`}
                            title="删除自定义配置"
                            icon={<Icon name="trash" />}
                            onClick={() => { void handleDeleteConfig(cfg); }}
                          />
                        )}
                      </div>
                    </div>
                  );
                })}
              </div>
              <div className="ide-config-menu-foot">
                <ActionButton
                  size="xs"
                  variant="subtle"
                  icon={<Icon name="plus" />}
                  onClick={() => {
                    setEditingConfig(null);
                    setPopover('edit');
                  }}
                >
                  新建运行配置…
                </ActionButton>
                {sessionId && (
                  <IconActionButton
                    size="xs"
                    variant="ghost"
                    label="重新探测运行配置"
                    title="重新探测工作区运行配置"
                    icon={<Icon name="refresh" />}
                    onClick={() => { void useIdeStore.getState().loadRunConfigs(sessionId); }}
                  />
                )}
              </div>
            </div>
          )}
        </div>

        <div className="ide-run-actions" role="group" aria-label="进程控制">
          <ActionButton
            id="ide-btn-run"
            size="xs"
            variant="subtle"
            className="ide-btn-run"
            disabled={!sessionId || !selectedConfig || busyAction !== null}
            icon={<IdeIcon name="play" />}
            title={selectedConfig ? `运行 ${selectedConfig.name} (${runHint})` : '请先选择运行配置'}
            onClick={() => { void handleStart('run'); }}
          >
            运行
          </ActionButton>

          <ActionButton
            id="ide-btn-debug"
            size="xs"
            variant="subtle"
            className="ide-btn-debug"
            disabled={!sessionId || !selectedConfig || !canDebugSelected || busyAction !== null}
            icon={<IdeIcon name="bug" />}
            title={debugDisabledReason}
            onClick={() => { void handleStart('debug'); }}
          >
            Debug
          </ActionButton>

          <IconActionButton
            id="ide-btn-restart"
            size="xs"
            variant="ghost"
            className="ide-btn-restart"
            label="重启当前配置"
            title="重启当前运行配置"
            disabled={!sessionId || !selectedConfig || busyAction !== null}
            icon={<IdeIcon name="restart" />}
            onClick={() => { void handleRestart(); }}
          />

          <IconActionButton
            id="ide-btn-stop"
            size="xs"
            variant="ghost"
            className="ide-btn-stop"
            label="停止当前配置"
            title={`停止当前运行配置 (${stopHint})`}
            disabled={!sessionId || !selectedConfig || !selectedActiveRun || busyAction !== null}
            icon={<IdeIcon name="stop" />}
            onClick={() => { void handleStop(); }}
          />
        </div>

        <span className="ide-runbar-sep" aria-hidden="true" />

        <div className="ide-runbar-pop-anchor">
          <ActionButton
            id="ide-btn-attach"
            size="xs"
            variant="ghost"
            active={popover === 'attach'}
            icon={<IdeIcon name="attach" />}
            title="附着到本机 Java JDWP (5005) / Node Inspector (9229) 进程，或直接启动脚本/主类调试"
            onClick={() => setPopover((prev) => (prev === 'attach' ? null : 'attach'))}
          >
            Attach
          </ActionButton>
          {popover === 'attach' && (
            <IdeAttachPopover sessionId={sessionId} onClose={() => setPopover(null)} />
          )}
        </div>

        <div className="ide-runbar-pop-anchor">
          <ActionButton
            id="ide-btn-new-config"
            size="xs"
            variant="ghost"
            active={popover === 'edit'}
            icon={<Icon name="plus" />}
            title="新建或编辑 .pilot/run-configs.json 运行配置"
            onClick={() => {
              setEditingConfig(null);
              setPopover((prev) => (prev === 'edit' ? null : 'edit'));
            }}
          >
            配置
          </ActionButton>
          {popover === 'edit' && (
            <IdeRunConfigEditorPopover
              key={editingConfig?.id ?? '__new__'}
              sessionId={sessionId}
              seedConfig={editingConfig}
              allConfigs={runConfigs}
              onClose={() => setPopover(null)}
            />
          )}
        </div>

        {attachProgress && (
          <StatusPill tone="info" size="sm" pulse>{attachProgress}</StatusPill>
        )}
        {pausedLocation && !attachProgress && (
          <StatusPill tone="warn" size="sm" mono>
            断点暂停 L{pausedLocation.line}
          </StatusPill>
        )}
      </div>

      <div className="ide-runbar-right">
        <ActionButton
          id="ide-btn-find-in-files"
          size="xs"
          variant="ghost"
          icon={<IdeIcon name="find-in-files" colored />}
          title={`全局代码搜索 (${findFilesHint})`}
          onClick={() => useIdeStore.getState().setSearchModal('find-in-files')}
        >
          <span>搜代码</span>
          <kbd className="ide-kbd">{findFilesHint}</kbd>
        </ActionButton>

        <ActionButton
          id="ide-btn-search-everywhere"
          size="xs"
          variant="subtle"
          icon={<Icon name="search" />}
          title={`万能搜索文件、符号、运行配置 (${searchHint})`}
          onClick={() => useIdeStore.getState().setSearchModal('everywhere')}
        >
          <span>搜索</span>
          <kbd className="ide-kbd">{searchHint}</kbd>
        </ActionButton>

        <ActionButton
          id="ide-btn-bottom-dock"
          size="xs"
          variant="ghost"
          active={bottomDockOpen}
          icon={<IdeIcon name="panel-bottom" />}
          title={bottomDockOpen ? '收起底部工具窗' : '展开底部工具窗（运行/调试/问题/堆栈）'}
          onClick={() => useIdeStore.getState().setBottomDock(!bottomDockOpen)}
        >
          <span>工具窗</span>
          {activeRunCount > 0 && <StatusPill tone="ok" size="sm" mono>{activeRunCount}</StatusPill>}
          {errorCount > 0 && <StatusPill tone="danger" size="sm" mono>{errorCount}</StatusPill>}
        </ActionButton>

        <ActionButton
          id="ide-btn-agent-pane"
          size="xs"
          variant={agentOpen ? 'secondary' : 'ghost'}
          active={agentOpen}
          icon={<IdeIcon name="panel-right" />}
          title={agentOpen ? '收起右侧 Pilot Agent 侧栏' : '展开右侧 Pilot Agent 侧栏'}
          onClick={onToggleAgent}
        >
          Agent
        </ActionButton>
      </div>
    </div>
  );
}
