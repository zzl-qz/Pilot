import { useEffect, useRef, useState, type FormEvent, type KeyboardEvent, type RefObject } from 'react';
import { errorInfo } from '../../lib/errors.js';
import { isImeComposing } from '../../lib/ime-guard.js';
import type { ActiveRun, BreakpointSpec } from '../../lib/ide/ide-api.js';
import { useIdeStore } from '../../lib/ide/ide-store.js';
import { useStore } from '../../store.js';
import { Icon } from '../Icon.js';
import { ActionButton, IconActionButton, SelectField, StatusPill } from '../ui/index.js';
import { IdeRunKindIcon } from './IdeIcons.js';
import {
  DEBUG_KIND_OPTIONS,
  RUN_CONFIG_KIND_OPTIONS,
  buildSaveRunConfigPayload,
  createEmptyRunConfigDraft,
  findActiveRunForConfig,
  resolveRunDebugKind,
  type ExtendedRunConfig,
  type RunConfigFormDraft
} from './ide-helpers.js';

function usePopoverDismiss(ref: RefObject<HTMLDivElement | null>, onClose: () => void): void {
  useEffect(() => {
    const onPointerDown = (event: PointerEvent) => {
      if (ref.current && !ref.current.contains(event.target as Node)) onClose();
    };
    document.addEventListener('pointerdown', onPointerDown);
    return () => document.removeEventListener('pointerdown', onPointerDown);
  }, [ref, onClose]);
}

function handlePopoverEscape(event: KeyboardEvent<HTMLDivElement>, onClose: () => void): void {
  if (isImeComposing(event) || event.key !== 'Escape') return;
  event.preventDefault();
  onClose();
}

export async function resolvePopoverSessionId(sessionId: string | null): Promise<string | null> {
  const existing = sessionId || useStore.getState().sessionId;
  if (existing) return existing;
  const ensure = useStore.getState().ensureSession;
  if (typeof ensure !== 'function') return null;
  return ensure().catch(() => null);
}

interface AttachPopoverProps {
  sessionId: string | null;
  onClose: () => void;
  onAttached?: () => void;
}

export function IdeAttachPopover({ sessionId, onClose, onAttached }: AttachPopoverProps) {
  const activeTabPath = useIdeStore((s) => s.activeTabPath);
  const initialScript = activeTabPath && /\.(m?js|cjs|ts|mts)$/i.test(activeTabPath) ? activeTabPath : '';

  const [mode, setMode] = useState<'attach' | 'launch'>('attach');
  const [kind, setKind] = useState<'java_jdi' | 'node_inspector'>(initialScript ? 'node_inspector' : 'java_jdi');
  const [host, setHost] = useState('127.0.0.1');
  const [port, setPort] = useState(initialScript ? '9229' : '5005');
  const [name, setName] = useState('');
  const [script, setScript] = useState(initialScript);
  const [mainClass, setMainClass] = useState('');
  const [classpath, setClasspath] = useState('');
  const [workdir, setWorkdir] = useState('');
  const [stopOnEntry, setStopOnEntry] = useState(true);
  const [submitting, setSubmitting] = useState(false);
  const [error, setError] = useState('');
  const boxRef = useRef<HTMLDivElement | null>(null);

  usePopoverDismiss(boxRef, onClose);

  const handleKindChange = (nextKind: 'java_jdi' | 'node_inspector') => {
    setKind(nextKind);
    if (nextKind === 'java_jdi' && port === '9229') setPort('5005');
    if (nextKind === 'node_inspector' && port === '5005') setPort('9229');
  };

  const handleSubmit = async (event: FormEvent) => {
    event.preventDefault();
    const ide = useIdeStore.getState();
    const breakpoints: BreakpointSpec[] = Object.values(ide.breakpoints).flat().filter((bp) => bp.enabled);

    if (mode === 'launch') {
      if (kind === 'node_inspector' && !script.trim()) {
        setError('请输入要调试的 Node.js 脚本相对路径（如 scripts/demo.mjs）。');
        return;
      }
      if (kind === 'java_jdi' && !mainClass.trim()) {
        setError('请输入要调试的 Java 主类名（如 com.example.App）。');
        return;
      }
      setSubmitting(true);
      setError('');
      try {
        const sid = await resolvePopoverSessionId(sessionId);
        if (!sid) {
          setError('当前尚无活跃会话，请先绑定项目目录或打开会话。');
          return;
        }
        await ide.launchDebugSession(sid, {
          runtime: kind === 'java_jdi' ? 'java' : 'node',
          kind,
          script: kind === 'node_inspector' ? script.trim() : undefined,
          mainClass: kind === 'java_jdi' ? mainClass.trim() : undefined,
          classpath: kind === 'java_jdi' && classpath.trim() ? classpath.trim() : undefined,
          workdir: workdir.trim() || undefined,
          stopOnEntry,
          breakpoints
        });
        ide.setBottomDock(true, 'debug');
        ide.setNotice({ tone: 'ok', text: `已启动调试会话：${kind === 'node_inspector' ? script.trim() : mainClass.trim()}` });
        onAttached?.();
        onClose();
      } catch (err) {
        setError(errorInfo(err).message || '启动调试失败，请检查脚本/类路径与工作目录。');
      } finally {
        setSubmitting(false);
      }
      return;
    }

    const portNum = Number(port.trim());
    if (!Number.isInteger(portNum) || portNum < 1 || portNum > 65535) {
      setError('端口号必须是 1–65535 之间的整数。');
      return;
    }
    setSubmitting(true);
    setError('');
    try {
      const sid = await resolvePopoverSessionId(sessionId);
      if (!sid) {
        setError('当前尚无活跃会话，请先绑定项目目录或打开会话。');
        return;
      }
      await ide.attachDebugSession(sid, {
        runtime: kind === 'java_jdi' ? 'java' : 'node',
        kind,
        host: host.trim() || '127.0.0.1',
        port: portNum,
        name: name.trim() || `${kind === 'java_jdi' ? 'Java JDWP' : 'Node Inspector'} :${portNum}`,
        breakpoints
      });
      ide.setBottomDock(true, 'debug');
      ide.setNotice({ tone: 'ok', text: `已附着调试端口 ${portNum}` });
      onAttached?.();
      onClose();
    } catch (err) {
      setError(errorInfo(err).message || '附着调试器失败，请确认目标进程已开启调试端口。');
    } finally {
      setSubmitting(false);
    }
  };

  let submitLabel = '立即附着';
  if (mode === 'launch') submitLabel = submitting ? '启动中…' : '启动调试';
  else if (submitting) submitLabel = '附着中…';

  return (
    <div
      ref={boxRef}
      className="ide-popover ide-attach-popover"
      role="dialog"
      aria-label="附着或启动调试会话"
      onKeyDown={(event) => handlePopoverEscape(event, onClose)}
    >
      <div className="ide-popover-head">
        <span>调试会话 ({mode === 'attach' ? 'Attach' : 'Launch'})</span>
        <IconActionButton size="xs" variant="ghost" label="关闭调试弹层" icon={<Icon name="close" />} onClick={onClose} />
      </div>
      <form className="ide-popover-form" onSubmit={(e) => { void handleSubmit(e); }}>
        <div className="ide-segmented" role="group" aria-label="调试连接方式">
          <ActionButton size="xs" variant="ghost" active={mode === 'attach'} onClick={() => setMode('attach')}>
            附着进程 (Attach)
          </ActionButton>
          <ActionButton size="xs" variant="ghost" active={mode === 'launch'} onClick={() => setMode('launch')}>
            直接启动 (Launch)
          </ActionButton>
        </div>

        <div className="ide-segmented" role="group" aria-label="调试运行时">
          <ActionButton
            size="xs"
            variant="ghost"
            active={kind === 'java_jdi'}
            onClick={() => handleKindChange('java_jdi')}
          >
            Java JDWP
          </ActionButton>
          <ActionButton
            size="xs"
            variant="ghost"
            active={kind === 'node_inspector'}
            onClick={() => handleKindChange('node_inspector')}
          >
            Node Inspector
          </ActionButton>
        </div>

        {mode === 'attach' ? (
          <>
            <div className="ide-form-row-2">
              <label className="ide-field">
                <span>主机</span>
                <input
                  type="text"
                  value={host}
                  placeholder="127.0.0.1"
                  onChange={(e) => setHost(e.target.value)}
                />
              </label>
              <label className="ide-field">
                <span>端口</span>
                <input
                  type="number"
                  min={1}
                  max={65535}
                  value={port}
                  placeholder={kind === 'java_jdi' ? '5005' : '9229'}
                  onChange={(e) => setPort(e.target.value)}
                />
              </label>
            </div>
            <label className="ide-field">
              <span>会话名称（可选）</span>
              <input
                type="text"
                value={name}
                placeholder={kind === 'java_jdi' ? '例如 本地 Spring Boot' : '例如 本地 Node 服务'}
                onChange={(e) => setName(e.target.value)}
              />
            </label>
          </>
        ) : (
          <>
            {kind === 'node_inspector' ? (
              <label className="ide-field">
                <span>脚本路径（相对工作区）</span>
                <input
                  id="ide-debug-launch-script"
                  type="text"
                  className="is-mono"
                  value={script}
                  placeholder="例如 scripts/app.mjs"
                  onChange={(e) => setScript(e.target.value)}
                />
              </label>
            ) : (
              <>
                <label className="ide-field">
                  <span>主类名 (Main Class)</span>
                  <input
                    id="ide-debug-launch-main"
                    type="text"
                    className="is-mono"
                    value={mainClass}
                    placeholder="例如 com.example.Main"
                    onChange={(e) => setMainClass(e.target.value)}
                  />
                </label>
                <label className="ide-field">
                  <span>Classpath（相对工作区，可选）</span>
                  <input
                    type="text"
                    className="is-mono"
                    value={classpath}
                    placeholder="例如 target/classes"
                    onChange={(e) => setClasspath(e.target.value)}
                  />
                </label>
              </>
            )}
            <label className="ide-field">
              <span>工作目录（相对项目根，可选）</span>
              <input
                type="text"
                className="is-mono"
                value={workdir}
                placeholder="留空默认项目根"
                onChange={(e) => setWorkdir(e.target.value)}
              />
            </label>
            <label className="ide-checkbox-row">
              <input type="checkbox" checked={stopOnEntry} onChange={(e) => setStopOnEntry(e.target.checked)} />
              <span>在入口首行暂停 (stopOnEntry)</span>
            </label>
          </>
        )}

        {error && <div className="ide-form-error" role="alert">{error}</div>}

        <div className="ide-popover-actions">
          <ActionButton size="xs" variant="ghost" onClick={onClose}>取消</ActionButton>
          <ActionButton id="ide-debug-popover-submit" type="submit" size="xs" variant="primary" disabled={submitting}>
            {submitLabel}
          </ActionButton>
        </div>
      </form>
    </div>
  );
}

interface ConfigEditorPopoverProps {
  sessionId: string | null;
  seedConfig: ExtendedRunConfig | null;
  allConfigs: readonly ExtendedRunConfig[];
  onClose: () => void;
}

export function IdeRunConfigEditorPopover({
  sessionId,
  seedConfig,
  allConfigs,
  onClose
}: ConfigEditorPopoverProps) {
  const [draft, setDraft] = useState<RunConfigFormDraft>(() => createEmptyRunConfigDraft(seedConfig));
  const [saving, setSaving] = useState(false);
  const [error, setError] = useState('');
  const boxRef = useRef<HTMLDivElement | null>(null);

  usePopoverDismiss(boxRef, onClose);

  const isCompound = draft.kind === 'compound';
  const selectableChildren = allConfigs.filter((cfg) => cfg.id !== draft.id);

  const toggleCompoundChild = (childId: string) => {
    setDraft((prev) => {
      const exists = prev.compoundIds.includes(childId);
      const nextIds = exists
        ? prev.compoundIds.filter((id) => id !== childId)
        : [...prev.compoundIds, childId];
      return { ...prev, compoundIds: nextIds };
    });
  };

  const handleSubmit = async (event: FormEvent) => {
    event.preventDefault();
    const sid = await resolvePopoverSessionId(sessionId);
    if (!sid) {
      setError('请先绑定项目目录后再保存运行配置。');
      return;
    }
    if (!draft.name.trim()) {
      setError('请输入运行配置名称。');
      return;
    }
    if (!isCompound && !draft.command.trim()) {
      setError('请输入运行命令。');
      return;
    }
    if (isCompound && draft.compoundIds.length === 0) {
      setError('复合配置请至少勾选一个子运行配置。');
      return;
    }
    setSaving(true);
    setError('');
    try {
      const payload = buildSaveRunConfigPayload(draft);
      const saved = await useIdeStore.getState().saveRunConfig(sid, payload);
      useIdeStore.getState().setNotice({ tone: 'ok', text: `已保存运行配置：${saved.name}` });
      onClose();
    } catch (err) {
      setError(errorInfo(err).message || '保存运行配置失败，请检查表单字段。');
    } finally {
      setSaving(false);
    }
  };

  const isEditingCustom = Boolean(seedConfig && !seedConfig.autoDetected);

  return (
    <div
      ref={boxRef}
      className="ide-popover ide-config-popover"
      role="dialog"
      aria-label={isEditingCustom ? '编辑运行配置' : '新建运行配置'}
      onKeyDown={(event) => handlePopoverEscape(event, onClose)}
    >
      <div className="ide-popover-head">
        <span>{isEditingCustom ? '编辑运行配置' : '新建运行配置'}</span>
        <IconActionButton size="xs" variant="ghost" label="关闭配置表单" icon={<Icon name="close" />} onClick={onClose} />
      </div>
      <form className="ide-popover-form" onSubmit={(e) => { void handleSubmit(e); }}>
        <div className="ide-form-row-2">
          <label className="ide-field">
            <span>配置名称</span>
            <input
              type="text"
              value={draft.name}
              placeholder="例如 Backend Dev"
              onChange={(e) => setDraft((prev) => ({ ...prev, name: e.target.value }))}
            />
          </label>
          <SelectField
            label="类型"
            size="sm"
            wrapperClassName="ide-field"
            value={draft.kind}
            onChange={(e) => setDraft((prev) => ({ ...prev, kind: e.target.value }))}
          >
            {RUN_CONFIG_KIND_OPTIONS.map((opt) => (
              <option key={opt.value} value={opt.value}>{opt.label}</option>
            ))}
          </SelectField>
        </div>

        {isCompound ? (
          <div className="ide-field">
            <span>包含的子配置（按勾选顺序启动）</span>
            <div className="ide-compound-list">
              {selectableChildren.length === 0 ? (
                <span className="ide-field-hint">暂无其他运行配置可供组合。</span>
              ) : selectableChildren.map((child) => (
                <label key={child.id} className="ide-checkbox-row">
                  <input
                    type="checkbox"
                    checked={draft.compoundIds.includes(child.id)}
                    onChange={() => toggleCompoundChild(child.id)}
                  />
                  <span>{child.name}</span>
                </label>
              ))}
            </div>
          </div>
        ) : (
          <>
            <label className="ide-field">
              <span>运行命令 (Command)</span>
              <input
                type="text"
                className="is-mono"
                value={draft.command}
                placeholder="例如 mvn -pl pilot-server spring-boot:run 或 npm run dev"
                onChange={(e) => setDraft((prev) => ({ ...prev, command: e.target.value }))}
              />
            </label>

            <div className="ide-form-row-2">
              <label className="ide-field">
                <span>调试命令（可选，支持 &#123;&#123;DEBUG_PORT&#125;&#125;）</span>
                <input
                  type="text"
                  className="is-mono"
                  value={draft.debugCommand}
                  placeholder="留空则按类型自动推断"
                  onChange={(e) => setDraft((prev) => ({ ...prev, debugCommand: e.target.value }))}
                />
              </label>
              <SelectField
                label="调试协议"
                size="sm"
                wrapperClassName="ide-field"
                value={draft.debugKind}
                onChange={(e) => setDraft((prev) => ({ ...prev, debugKind: e.target.value }))}
              >
                {DEBUG_KIND_OPTIONS.map((opt) => (
                  <option key={opt.value || 'auto'} value={opt.value}>{opt.label}</option>
                ))}
              </SelectField>
            </div>

            <div className="ide-form-row-2">
              <label className="ide-field">
                <span>工作目录（相对项目根，可选）</span>
                <input
                  type="text"
                  className="is-mono"
                  value={draft.workdir}
                  placeholder="例如 pilot-web/frontend"
                  onChange={(e) => setDraft((prev) => ({ ...prev, workdir: e.target.value }))}
                />
              </label>
              <label className="ide-field">
                <span>Before Launch 前置命令（可选）</span>
                <input
                  type="text"
                  className="is-mono"
                  value={draft.beforeLaunchCommand}
                  placeholder="例如 mvn test-compile"
                  onChange={(e) => setDraft((prev) => ({ ...prev, beforeLaunchCommand: e.target.value }))}
                />
              </label>
            </div>
          </>
        )}

        <p className="ide-field-hint">配置将持久化保存至工作区 `.pilot/run-configs.json`。</p>
        {error && <div className="ide-form-error" role="alert">{error}</div>}

        <div className="ide-popover-actions">
          <ActionButton size="xs" variant="ghost" onClick={onClose}>取消</ActionButton>
          <ActionButton type="submit" size="xs" variant="primary" disabled={saving}>
            {saving ? '保存中…' : '保存配置'}
          </ActionButton>
        </div>
      </form>
    </div>
  );
}

interface IdeRunConfigMenuProps {
  runConfigs: readonly ExtendedRunConfig[];
  selectedConfigId: string | null;
  runningByConfig: ReadonlyMap<string, ActiveRun>;
  canRefresh: boolean;
  runHint: string;
  debugHint: string;
  onSelect: (id: string) => void;
  onEdit: (cfg: ExtendedRunConfig) => void;
  onDelete: (cfg: ExtendedRunConfig) => void;
  onCreate: () => void;
  onRefresh: () => void;
  onAiDetect?: () => void;
}

/** 运行配置下拉菜单：含自动探测列表、AI 一键识别启动方式与 IDEA 快捷键指引。 */
export function IdeRunConfigMenu(props: IdeRunConfigMenuProps) {
  const { runConfigs, selectedConfigId, runningByConfig, canRefresh, runHint, debugHint } = props;
  return (
    <div className="ide-popover ide-config-menu" role="listbox" aria-label="运行配置列表">
      <div className="ide-config-menu-list">
        {runConfigs.length === 0 ? (
          <div className="ide-config-empty">
            <div>暂未探测到默认运行配置，可直接让 Pilot 帮你配置并启动，或像在 IDEA 中一样手动新建。</div>
            <div className="ide-config-empty-actions">
              {props.onAiDetect && (
                <ActionButton size="xs" variant="primary" onClick={props.onAiDetect}>Pilot 帮我启动</ActionButton>
              )}
              <ActionButton size="xs" variant="secondary" icon={<Icon name="plus" />} onClick={props.onCreate}>手动新建配置…</ActionButton>
            </div>
          </div>
        ) : runConfigs.map((cfg) => {
          const isSelected = cfg.id === selectedConfigId;
          const isRunning = Boolean(findActiveRunForConfig(cfg, runningByConfig, runConfigs));
          const cfgDebugKind = resolveRunDebugKind(cfg, runConfigs);
          const subCmd = cfg.command || (cfg.kind === 'compound' ? `多模块组合 (${cfg.compoundIds?.length ?? 0} 项)` : cfg.kind);
          const subLine = cfg.modulePath && !cfg.name.includes(cfg.modulePath) ? `[${cfg.modulePath}] ${subCmd}` : subCmd;
          return (
            <div key={cfg.id} className={`ide-config-option-row${isSelected ? ' is-selected' : ''}`}>
              <ActionButton
                role="option" size="xs" variant="ghost" aria-selected={isSelected}
                className="ide-config-option-btn" onClick={() => props.onSelect(cfg.id)}
              >
                <span className={`ide-run-dot${isRunning ? ' is-running' : ''}`} aria-hidden="true" />
                <IdeRunKindIcon kind={cfg.kind} />
                <span className="ide-config-option-text">
                  <span className="ide-config-option-title">{cfg.name}</span>
                  <span className="ide-config-option-sub">{subLine}</span>
                </span>
                {cfgDebugKind !== 'none' && <StatusPill tone="info" size="sm">Debug</StatusPill>}
                {cfg.autoDetected && <StatusPill tone="neutral" size="sm">自动</StatusPill>}
              </ActionButton>
              <div className="ide-config-option-ops">
                <IconActionButton
                  size="xs" variant="ghost" label={`编辑 ${cfg.name}`}
                  title={cfg.autoDetected ? '基于此自动探测配置创建自定义副本' : '编辑配置'}
                  icon={<Icon name="edit" />} onClick={() => props.onEdit(cfg)}
                />
                {!cfg.autoDetected && (
                  <IconActionButton
                    size="xs" variant="ghost" label={`删除 ${cfg.name}`}
                    title="删除自定义配置" icon={<Icon name="trash" />} onClick={() => props.onDelete(cfg)}
                  />
                )}
              </div>
            </div>
          );
        })}
      </div>
      <div className="ide-config-menu-foot">
        <ActionButton size="xs" variant="subtle" icon={<Icon name="plus" />} onClick={props.onCreate}>
          新建 / 组合运行配置…
        </ActionButton>
        {canRefresh && (
          <IconActionButton
            size="xs" variant="ghost" label="重新探测运行配置" title="重新探测工作区运行配置"
            icon={<Icon name="refresh" />} onClick={props.onRefresh}
          />
        )}
      </div>
      <div className="ide-run-guide-foot">
        {runHint} 运行 · {debugHint} 调试 · 源码 main() / @SpringBootApplication 行号槽可直接点 ▶
      </div>
    </div>
  );
}
