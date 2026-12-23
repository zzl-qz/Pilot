import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { errorInfo } from '../../lib/errors.js';
import { ideApi, type ActiveRun, type BreakpointSpec } from '../../lib/ide/ide-api.js';
import { formatIdeShortcut, formatShortcutSpec } from '../../lib/ide/ide-keymap.js';
import { useIdeStore } from '../../lib/ide/ide-store.js';
import { useStore } from '../../store.js';
import { Icon } from '../Icon.js';
import { ActionButton, IconActionButton, StatusPill } from '../ui/index.js';
import { IdeIcon, IdeRunKindIcon } from './IdeIcons.js';
import { IdeAttachPopover, IdeRunConfigEditorPopover, IdeRunConfigMenu } from './IdeRunBarPopovers.js';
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
  onSendToChat?: (prompt: string) => void | Promise<void>;
}

const AI_DETECT_RUN_PROMPT = [
  '请检查当前项目（包括多模块 Maven/Gradle/前端子目录之间的构建顺序、依赖与端口），',
  '整理可直接复用的运行配置写入 `.pilot/run-configs.json`，并直接帮我把项目启动起来；',
  '启动完成后告诉我访问地址和各模块状态。'
].join('');

type PopoverMode = 'configs' | 'attach' | 'edit' | null;

const ATTACH_RETRY_DELAYS_MS = [260, 450, 700, 1000, 1400, 1800, 2200, 2600, 3000];
const waitMs = (ms: number): Promise<void> => new Promise((resolve) => { setTimeout(resolve, ms); });

export function findFailedRunExit(
  commandTasks: ReadonlyArray<{ id?: string; taskId?: string; status?: string; exitCode?: number | null }>,
  activeRuns: readonly ActiveRun[],
  taskId?: string,
  configId?: string
): { status: string; exitCode: number | null } | null {
  const check = (statusRaw?: string, exitCode?: number | null) => {
    const status = String(statusRaw || '').trim().toLowerCase();
    return (status === 'exited' || status === 'failed') && exitCode !== 0 ? { status, exitCode: exitCode ?? null } : null;
  };
  if (taskId) {
    const task = commandTasks.find((t) => (t.taskId || t.id) === taskId);
    const hit = task ? check(task.status, task.exitCode) : null;
    if (hit) return hit;
  }
  const run = activeRuns.find((r) => (taskId && r.taskId === taskId) || (!taskId && configId && r.configId === configId));
  return run ? check(run.status, run.exitCode) : null;
}

/** 极简单行不折行（36px，≤6 视觉锚点）IDE 顶栏：左侧栏开关 + 运行组合控件 + 单一搜索条 + 底栏与 Agent 开关。 */
export function IdeRunBar({
  sessionId,
  workspace,
  leftCollapsed,
  onToggleLeft,
  agentOpen,
  onToggleAgent,
  onSendToChat
}: IdeRunBarProps) {
  const runConfigs = useIdeStore((s) => s.runConfigs) as ExtendedRunConfig[];
  const activeRuns = useIdeStore((s) => s.activeRuns);
  const selectedConfigId = useIdeStore((s) => s.selectedConfigId);
  const activeDebugId = useIdeStore((s) => s.activeDebugId);
  const pausedLocation = useIdeStore((s) => s.pausedLocation);
  const keymap = useIdeStore((s) => s.keymap);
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

  const selectedConfig = useMemo<ExtendedRunConfig | null>(
    () => (runConfigs.length === 0 ? null : (runConfigs.find((cfg) => cfg.id === selectedConfigId) ?? runConfigs[0])),
    [runConfigs, selectedConfigId]
  );
  const runningByConfig = useMemo(() => {
    const map = new Map<string, ActiveRun>();
    for (const run of activeRuns) if (isActiveRunStatus(run.status)) map.set(run.configId, run);
    return map;
  }, [activeRuns]);
  const selectedActiveRun = useMemo(() => findActiveRunForConfig(selectedConfig, runningByConfig, runConfigs), [selectedConfig, runningByConfig, runConfigs]);
  const activeRunCount = runningByConfig.size;
  const debugKind = useMemo(() => resolveRunDebugKind(selectedConfig, runConfigs), [selectedConfig, runConfigs]);
  const canDebugSelected = debugKind === 'java_jdi' || debugKind === 'node_inspector';
  const errorCount = useMemo(() => diagnostics.filter((item) => item.severity === 'error').length, [diagnostics]);

  const attachWithRetry = useCallback(async (
    sid: string, port: number, kind: string, label: string, token: number, taskId?: string, configId?: string
  ): Promise<boolean> => {
    const ide = useIdeStore.getState();
    const breakpoints: BreakpointSpec[] = Object.values(ide.breakpoints).flat().filter((bp) => bp.enabled);
    let lastErr: unknown = null;
    for (let attempt = 0; attempt < ATTACH_RETRY_DELAYS_MS.length; attempt += 1) {
      if (attachCancelRef.current !== token) return false;
      if (attempt > 0) await useStore.getState().loadCommandTasks().catch(() => undefined);
      if (attachCancelRef.current !== token) return false;
      const failed = findFailedRunExit(useStore.getState().commandTasks || [], useIdeStore.getState().activeRuns, taskId, configId);
      if (failed) {
        const codeText = failed.exitCode != null ? `（退出码 ${failed.exitCode}）` : '';
        useIdeStore.getState().setBottomDock(true, 'run');
        useIdeStore.getState().setNotice({ tone: 'danger', text: `${label} 启动或构建已异常退出${codeText}，已停止等待调试连接并切回运行控制台` });
        return false;
      }
      setAttachProgress(`连接调试 ${label} :${port} (${attempt + 1}/${ATTACH_RETRY_DELAYS_MS.length})…`);
      try {
        await ide.attachDebugSession(sid, { runtime: kind, kind, host: '127.0.0.1', port, name: label, breakpoints });
        if (attachCancelRef.current !== token) return false;
        ide.setBottomDock(true, 'debug');
        return true;
      } catch (err) {
        lastErr = err;
        if (attempt < ATTACH_RETRY_DELAYS_MS.length - 1) await waitMs(ATTACH_RETRY_DELAYS_MS[attempt]);
      }
    }
    if (attachCancelRef.current === token) {
      useIdeStore.getState().setNotice({
        tone: 'warn',
        text: `进程已启动但暂未能附着 ${label} (:${port})：${errorInfo(lastErr).message || '可在配置菜单中手动 Attach'}`
      });
    }
    return false;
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
    const allConfigs = ide.runConfigs as ExtendedRunConfig[];
    const nameById = new Map(allConfigs.map((c) => [c.id, c.name]));
    useIdeStore.setState((prev) => {
      const nextRuns = [...prev.activeRuns];
      let nextDebugId = prev.activeDebugId;
      for (const run of startedRuns) {
        const named: ActiveRun = { ...run, name: nameById.get(run.configId) || run.name || config.name };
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
      const pendingAttach = startedRuns.filter((r) => !r.debugId && r.debugPort != null);
      if (pendingAttach.length > 0) {
        const token = ++attachCancelRef.current;
        const results = await Promise.all(pendingAttach.map((run) => {
          const childCfg = allConfigs.find((c) => c.id === run.configId);
          let effectiveKind = run.debugKind && run.debugKind !== 'none'
            ? run.debugKind
            : resolveRunDebugKind(childCfg, allConfigs);
          if (effectiveKind === 'none') effectiveKind = debugKind !== 'none' ? debugKind : 'java_jdi';
          return attachWithRetry(sid, run.debugPort!, effectiveKind, childCfg?.name || run.name || config.name, token, run.taskId, run.configId);
        }));
        if (attachCancelRef.current === token) {
          setAttachProgress('');
          const okCount = results.filter(Boolean).length;
          if (okCount > 0) {
            ide.setNotice({
              tone: 'ok',
              text: pendingAttach.length > 1
                ? `已连接 ${okCount}/${pendingAttach.length} 个模块的调试器：${config.name}`
                : `已连接调试器：${config.name} (:${pendingAttach[0].debugPort})`
            });
          }
        }
      } else if (startedRuns.some((r) => Boolean(r.debugId))) {
        await ide.syncActiveDebugBreakpoints(sid);
        ide.setNotice({ tone: 'ok', text: `已启动调试：${config.name}` });
      }
    } else {
      ide.setNotice({ tone: 'ok', text: `已启动：${config.name}` });
    }
  }, [attachWithRetry, debugKind, syncAfterRunChange]);

  const resolveSessionId = useCallback(async (): Promise<string | null> => {
    const existing = sessionId || useStore.getState().sessionId;
    if (existing) return existing;
    if (!workspace || typeof useStore.getState().ensureSession !== 'function') return null;
    try {
      return await useStore.getState().ensureSession();
    } catch {
      return null;
    }
  }, [sessionId, workspace]);

  const handleStart = useCallback(async (mode: 'run' | 'debug') => {
    if (busyAction) return;
    setPopover(null);
    const ide = useIdeStore.getState();
    const configs = ide.runConfigs as ExtendedRunConfig[];
    const targetConfig = configs.find((c) => c.id === ide.selectedConfigId) ?? configs[0] ?? selectedConfig;
    const sid = await resolveSessionId();
    if (!sid) {
      ide.setNotice({ tone: 'warn', text: '请先在左上角绑定项目目录后再启动运行' });
      return;
    }
    if (!targetConfig) {
      setPopover('configs');
      void ide.loadRunConfigs(sid).catch((e) => { void e; });
      ide.setNotice({ tone: 'info', text: '请先选择、新建或让 Pilot 自动识别启动配置' });
      return;
    }
    const targetDebugKind = resolveRunDebugKind(targetConfig, configs);
    if (mode === 'debug' && targetDebugKind !== 'java_jdi' && targetDebugKind !== 'node_inspector') {
      ide.setNotice({
        tone: 'warn',
        text: `当前配置 (${runConfigKindBadge(targetConfig.kind)}) 不支持直接断点调试，可使用 Attach 连接调试端口`
      });
      return;
    }
    setBusyAction(mode);
    try {
      await useIdeStore.getState().saveAllDirtyTabs(sid, workspace, { silent: true });
      const raw = await ideApi.startRunConfig(sid, targetConfig.id, { mode });
      await applyStartedRuns(sid, targetConfig, raw, mode);
    } catch (err) {
      useIdeStore.getState().setNotice({
        tone: 'danger',
        text: `${mode === 'debug' ? '启动调试' : '启动运行'}失败：${errorInfo(err).message}`
      });
    } finally {
      setBusyAction(null);
    }
  }, [busyAction, selectedConfig, resolveSessionId, applyStartedRuns]);

  const handleRestart = async () => {
    if (!selectedConfig || busyAction) return;
    const sid = await resolveSessionId();
    if (!sid) return;
    const restartMode: 'run' | 'debug' = selectedActiveRun?.mode === 'debug' ? 'debug' : 'run';
    setBusyAction('restart');
    attachCancelRef.current += 1;
    setAttachProgress('');
    try {
      await useIdeStore.getState().saveAllDirtyTabs(sid, workspace, { silent: true });
      const raw = await ideApi.restartRunConfig(sid, selectedConfig.id, { mode: restartMode });
      await applyStartedRuns(sid, selectedConfig, raw, restartMode);
    } catch (err) {
      useIdeStore.getState().setNotice({ tone: 'danger', text: `重启失败：${errorInfo(err).message}` });
    } finally {
      setBusyAction(null);
    }
  };

  const handleStop = useCallback(async () => {
    if (!selectedConfig || busyAction) return;
    const sid = await resolveSessionId();
    if (!sid) return;
    setBusyAction('stop');
    attachCancelRef.current += 1;
    setAttachProgress('');
    try {
      await useIdeStore.getState().stopRunConfig(sid, selectedConfig.id);
      if (selectedActiveRun?.mode === 'debug') {
        const ide = useIdeStore.getState();
        let activeIds: string[] = [];
        if (selectedConfig.kind === 'compound') activeIds = ide.debugSessions.map((d) => d.id).filter(Boolean);
        else if (activeDebugId) activeIds = [activeDebugId];
        await Promise.allSettled(activeIds.map((dbgId) => ideApi.debugAction(sid, dbgId, 'terminate')));
        if (activeIds.length > 0) {
          useIdeStore.setState({ activeDebugId: null, pausedLocation: null, frames: [], variablesByRef: {} });
        }
      }
      await syncAfterRunChange(sid);
      useIdeStore.getState().setNotice({ tone: 'info', text: `已停止：${selectedConfig.name}` });
    } catch (err) {
      useIdeStore.getState().setNotice({ tone: 'danger', text: `停止失败：${errorInfo(err).message}` });
    } finally {
      setBusyAction(null);
    }
  }, [selectedConfig, busyAction, resolveSessionId, selectedActiveRun, activeDebugId, syncAfterRunChange]);

  useEffect(() => {
    if (!runCommandRequest || runCommandRequest.nonce <= lastRunCmdNonceRef.current) return;
    lastRunCmdNonceRef.current = runCommandRequest.nonce;
    if (runCommandRequest.kind === 'run') void handleStart('run');
    else if (runCommandRequest.kind === 'debug') void handleStart('debug');
    else if (runCommandRequest.kind === 'stop' && selectedActiveRun) void handleStop();
  }, [runCommandRequest, handleStart, handleStop, selectedActiveRun]);

  const handleDeleteConfig = async (config: ExtendedRunConfig) => {
    const sid = await resolveSessionId();
    if (!sid) return;
    try { await useIdeStore.getState().deleteRunConfig(sid, config.id); useIdeStore.getState().setNotice({ tone: 'info', text: `已删除配置：${config.name}` }); }
    catch (err) { useIdeStore.getState().setNotice({ tone: 'danger', text: `删除配置失败：${errorInfo(err).message}` }); }
  };
  const handleRefreshConfigs = () => { void resolveSessionId().then((sid) => (sid ? useIdeStore.getState().loadRunConfigs(sid) : undefined)); };
  const handleAiDetectRun = onSendToChat ? () => { setPopover(null); void onSendToChat(AI_DETECT_RUN_PROMPT); } : undefined;

  const quickOpenHint = formatShortcutSpec('Mod+P');
  const searchHint = formatIdeShortcut('search-everywhere', keymap);
  const findFilesHint = formatIdeShortcut('find-in-files', keymap);
  const runHint = formatIdeShortcut('run-current', keymap);
  const debugHint = formatIdeShortcut('debug-current', keymap);
  const stopHint = formatIdeShortcut('stop-current', keymap);
  const dockToggleHint = formatShortcutSpec('Mod+J');
  let dockStatusClass = '';
  if (errorCount > 0) dockStatusClass = ' has-error';
  else if (activeRunCount > 0) dockStatusClass = ' has-running';

  return (
    <div className="ide-runbar" role="toolbar" aria-label="IDE 顶部工具栏">
      <div className="ide-runbar-left">
        <IconActionButton
          id="ide-btn-toggle-left"
          size="xs"
          variant="ghost"
          active={!leftCollapsed}
          label={leftCollapsed ? '展开项目探索栏' : '收起项目探索栏'}
          title={`${leftCollapsed ? '展开' : '收起'}项目探索栏`}
          icon={<IdeIcon name="panel-left" />}
          onClick={onToggleLeft}
        />

        <div ref={dropdownRef} className="ide-run-combo">
          <div className="ide-config-picker">
            <ActionButton
              id="ide-run-config-select"
              size="xs"
              variant="secondary"
              className="ide-config-trigger"
              aria-haspopup="listbox"
              aria-expanded={popover === 'configs'}
              title={selectedConfig ? `${selectedConfig.name} — 点击切换配置、Debug、Attach 或 Pilot 启动` : '选择或新建运行配置'}
              onClick={() => setPopover((prev) => (prev === 'configs' ? null : 'configs'))}
            >
              {selectedActiveRun && <span className="ide-run-dot is-running" aria-label="运行中" />}
              <IdeRunKindIcon kind={selectedConfig?.kind ?? 'shell'} />
              <span className="ide-config-name">
                {selectedConfig ? selectedConfig.name : '运行配置…'}
              </span>
              <Icon name="chevron" className="ide-config-chevron" />
            </ActionButton>

            {popover === 'configs' && (
              <div className="ide-popover ide-config-popover-wrap">
                <div className="ide-config-quick-actions" role="group" aria-label="调试与启动方式">
                  <ActionButton
                    id="ide-menu-btn-debug"
                    size="xs"
                    variant="subtle"
                    className="ide-btn-debug"
                    disabled={(!sessionId && !workspace) || !selectedConfig || !canDebugSelected || busyAction !== null}
                    icon={<IdeIcon name="bug" />}
                    title={canDebugSelected ? `以调试模式启动 (${debugHint})` : '当前配置不支持直接断点调试'}
                    onClick={() => { void handleStart('debug'); }}
                  >
                    Debug
                  </ActionButton>
                  <ActionButton
                    id="ide-menu-btn-attach"
                    size="xs"
                    variant="ghost"
                    icon={<IdeIcon name="attach" />}
                    title="附着到运行中的 Java JDWP / Node Inspector 或直接 Launch 调试"
                    onClick={() => setPopover('attach')}
                  >
                    Attach / Launch
                  </ActionButton>
                  {handleAiDetectRun && (
                    <ActionButton
                      id="ide-btn-pilot-launch"
                      size="xs"
                      variant="subtle"
                      className="ide-btn-pilot-launch"
                      disabled={!sessionId && !workspace}
                      icon={<Icon name="skill" />}
                      title="让 Pilot 自动识别多模块依赖与端口并启动项目"
                      onClick={handleAiDetectRun}
                    >
                      Pilot 启动
                    </ActionButton>
                  )}
                </div>
                <IdeRunConfigMenu
                  runConfigs={runConfigs}
                  selectedConfigId={selectedConfig?.id ?? null}
                  runningByConfig={runningByConfig}
                  canRefresh={Boolean(sessionId || workspace)}
                  runHint={runHint}
                  debugHint={debugHint}
                  onSelect={(id) => { useIdeStore.getState().selectRunConfig(id); setPopover(null); }}
                  onEdit={(cfg) => { setEditingConfig(cfg); setPopover('edit'); }}
                  onDelete={(cfg) => { void handleDeleteConfig(cfg); }}
                  onCreate={() => { setEditingConfig(null); setPopover('edit'); }}
                  onRefresh={handleRefreshConfigs}
                  onAiDetect={handleAiDetectRun}
                />
              </div>
            )}
            {popover === 'attach' && <IdeAttachPopover sessionId={sessionId} onClose={() => setPopover(null)} />}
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

          <ActionButton
            id="ide-btn-run"
            size="xs"
            variant="subtle"
            className="ide-btn-run"
            disabled={(!sessionId && !workspace) || busyAction !== null}
            icon={<IdeIcon name="play" />}
            title={selectedConfig ? `运行 ${selectedConfig.name} (${runHint})` : '选择或新建运行配置'}
            onClick={() => { void handleStart('run'); }}
          >
            <span className="ide-run-btn-label">运行</span>
          </ActionButton>

          <ActionButton
            id="ide-btn-debug"
            size="xs"
            variant="subtle"
            className="ide-btn-debug"
            disabled={(!sessionId && !workspace) || !selectedConfig || !canDebugSelected || busyAction !== null}
            icon={<IdeIcon name="bug" />}
            title={canDebugSelected ? `以调试模式启动 ${selectedConfig?.name ?? ''} (${debugHint})` : `当前配置不支持直接断点调试 (${debugHint})`}
            onClick={() => { void handleStart('debug'); }}
          >
            <span className="ide-run-btn-label">Debug</span>
          </ActionButton>

          <ActionButton
            id="ide-btn-attach"
            size="xs"
            variant="ghost"
            active={popover === 'attach'}
            className="ide-btn-attach"
            icon={<IdeIcon name="attach" />}
            aria-expanded={popover === 'attach'}
            title="附着到运行中的 Java JDWP / Node Inspector 或直接 Launch 调试"
            onPointerDown={(e) => { if (popover === 'attach') e.stopPropagation(); }}
            onClick={() => setPopover((prev) => (prev === 'attach' ? null : 'attach'))}
          >
            <span className="ide-run-btn-label ide-attach-btn-label">Attach</span>
          </ActionButton>

          {selectedActiveRun && (
            <>
              <IconActionButton
                id="ide-btn-restart"
                size="xs"
                variant="ghost"
                className="ide-btn-restart"
                label="重启当前配置"
                title="重启当前运行配置"
                disabled={(!sessionId && !workspace) || !selectedConfig || busyAction !== null}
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
                disabled={(!sessionId && !workspace) || !selectedConfig || busyAction !== null}
                icon={<IdeIcon name="stop" />}
                onClick={() => { void handleStop(); }}
              />
            </>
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
          id="ide-btn-search-everywhere"
          size="xs"
          variant="subtle"
          className="ide-search-trigger"
          icon={<Icon name="search" />}
          title={`快速打开文件、符号或命令 (${quickOpenHint} / ${searchHint})，全局搜代码 ${findFilesHint}`}
          onClick={() => useIdeStore.getState().setSearchModal('everywhere')}
        >
          <span className="ide-search-trigger-text">搜索文件或命令…</span>
          <kbd className="ide-kbd">{quickOpenHint}</kbd>
        </ActionButton>

        <IconActionButton
          id="ide-btn-bottom-dock"
          size="xs"
          variant="ghost"
          active={bottomDockOpen}
          className={`ide-dock-toggle-btn${dockStatusClass}`}
          label={bottomDockOpen ? '收起底部面板' : '展开底部面板'}
          title={`${bottomDockOpen ? '收起' : '展开'}底部面板 (${dockToggleHint})`}
          icon={<IdeIcon name="panel-bottom" />}
          onClick={() => useIdeStore.getState().setBottomDock(!bottomDockOpen)}
        />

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
