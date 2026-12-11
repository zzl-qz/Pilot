import { useEffect, useRef, useState } from 'react';
import { normalizePath } from '../../lib/diff.js';
import { errorInfo } from '../../lib/errors.js';
import { isImeComposing } from '../../lib/ime-guard.js';
import type { RunConfig, RunConfigInput } from '../../lib/ide/ide-api.js';
import { useIdeStore } from '../../lib/ide/ide-store.js';
import { useStore } from '../../store.js';
import { Icon } from '../Icon.js';
import { ActionButton, IconActionButton } from '../ui/index.js';
import { IdeIcon } from './IdeIcons.js';
import type { GutterRunClickPayload, GutterRunnableEntry } from './ide-code-folding.js';
import { resolveRunDebugKind, type ExtendedRunConfig } from './ide-helpers.js';

export interface BreakpointPopoverState {
  line: number;
  top: number;
  left: number;
  condition: string;
  logMessage: string;
  enabled: boolean;
}

interface IdeBreakpointPopoverProps {
  value: BreakpointPopoverState | null;
  onChange: (updater: (prev: BreakpointPopoverState | null) => BreakpointPopoverState | null) => void;
  onSave: () => void;
  onDelete: () => void;
  onClose: () => void;
}

/** 编辑器断点条件 / 日志消息配置浮层。 */
export function IdeBreakpointPopover({ value, onChange, onSave, onDelete, onClose }: IdeBreakpointPopoverProps) {
  const boxRef = useRef<HTMLDivElement | null>(null);

  useEffect(() => {
    if (!value || typeof document === 'undefined') return;
    const onPointerDown = (event: PointerEvent) => {
      if (boxRef.current && !boxRef.current.contains(event.target as Node)) onClose();
    };
    document.addEventListener('pointerdown', onPointerDown);
    return () => document.removeEventListener('pointerdown', onPointerDown);
  }, [value, onClose]);

  if (!value) return null;
  return (
    <div
      ref={boxRef}
      className="ide-bp-popover"
      role="dialog"
      aria-label={`编辑第 ${value.line} 行断点`}
      style={{ top: `${value.top}px`, left: `${value.left}px` }}
      onKeyDown={(event) => {
        if (isImeComposing(event)) return;
        if (event.key === 'Escape') { event.preventDefault(); onClose(); }
        if (event.key === 'Enter') { event.preventDefault(); onSave(); }
      }}
    >
      <div className="ide-bp-popover-head">
        <span>第 {value.line} 行断点设置</span>
        <IconActionButton size="xs" variant="ghost" label="关闭断点设置" icon={<Icon name="close" />} onClick={onClose} />
      </div>
      <label className="ide-bp-field">
        <span>条件表达式（满足时暂停）</span>
        <input
          type="text"
          value={value.condition}
          placeholder="例如 i == 3 或 user != null"
          onChange={(e) => onChange((prev) => (prev ? { ...prev, condition: e.target.value } : null))}
        />
      </label>
      <label className="ide-bp-field">
        <span>日志断点消息（不暂停输出）</span>
        <input
          type="text"
          value={value.logMessage}
          placeholder="例如 hit count={count}"
          onChange={(e) => onChange((prev) => (prev ? { ...prev, logMessage: e.target.value } : null))}
        />
      </label>
      <label className="ide-bp-toggle">
        <input
          type="checkbox"
          checked={value.enabled}
          onChange={(e) => onChange((prev) => (prev ? { ...prev, enabled: e.target.checked } : null))}
        />
        <span>启用该断点</span>
      </label>
      <div className="ide-bp-popover-actions">
        <ActionButton size="xs" variant="danger" onClick={onDelete}>删除断点</ActionButton>
        <div className="ide-bp-popover-right">
          <ActionButton size="xs" variant="ghost" onClick={onClose}>取消</ActionButton>
          <ActionButton size="xs" variant="primary" onClick={onSave}>保存</ActionButton>
        </div>
      </div>
    </div>
  );
}

interface IdeGutterRunPopoverProps {
  sessionId: string | null;
  filePath: string;
  target: GutterRunClickPayload | null;
  onClose: () => void;
}

function isWindowsBrowser(): boolean {
  if (typeof navigator === 'undefined') return false;
  return /Win/i.test(navigator.platform || navigator.userAgent || '');
}

function findMatchingRunConfig(
  configs: readonly ExtendedRunConfig[],
  filePath: string,
  entry: GutterRunnableEntry
): ExtendedRunConfig | null {
  const cleanFile = normalizePath(filePath);
  if (entry.kind === 'npm_script' && entry.symbol) {
    const pkgDir = cleanFile.includes('/') ? cleanFile.slice(0, cleanFile.lastIndexOf('/')) : '';
    const exact = configs.find((c) =>
      c.kind === 'npm'
      && normalizePath(c.workdir || c.cwd || '') === pkgDir
      && c.id.endsWith(`:${entry.symbol}`)
    );
    if (exact) return exact;
  }
  if (entry.kind === 'spring_boot' || entry.kind === 'java_main') {
    const byFile = configs.find((c) => c.sourceFile && normalizePath(c.sourceFile) === cleanFile);
    if (byFile) return byFile;
    if (entry.symbol) {
      const byClass = configs.find((c) => c.mainClass === entry.symbol || c.mainClass?.endsWith(`.${entry.symbol}`));
      if (byClass) return byClass;
    }
  }
  if (entry.kind === 'python_main' || entry.kind === 'go_main' || entry.kind === 'rust_main') {
    const kindPrefix = entry.kind.split('_')[0];
    const byKind = configs.find((c) => c.kind === kindPrefix && (!c.sourceFile || normalizePath(c.sourceFile) === cleanFile));
    if (byKind) return byKind;
  }
  return null;
}

function buildOnDemandConfig(filePath: string, entry: GutterRunnableEntry): RunConfigInput {
  const cleanFile = normalizePath(filePath);
  const modPrefix = cleanFile.includes('/src/') ? cleanFile.slice(0, cleanFile.indexOf('/src/')) : '';
  const quotedMod = modPrefix.includes(' ') ? `"${modPrefix}"` : modPrefix;
  if (entry.kind === 'java_test' && entry.symbol) {
    const modFlag = quotedMod ? `-pl ${quotedMod} -Dsurefire.failIfNoSpecifiedTests=false ` : '';
    return {
      name: `Test: ${entry.label}`,
      kind: 'maven',
      command: `mvn ${modFlag}-Dtest="${entry.symbol}" test`,
      workdir: ''
    };
  }
  if (entry.kind === 'npm_script' && entry.symbol) {
    const pkgDir = cleanFile.includes('/') ? cleanFile.slice(0, cleanFile.lastIndexOf('/')) : '';
    return {
      name: `npm: ${entry.symbol}`,
      kind: 'npm',
      command: `npm run ${entry.symbol}`,
      workdir: pkgDir
    };
  }
  if (entry.kind === 'python_main') {
    const py = isWindowsBrowser() ? 'python' : 'python3';
    return { name: entry.label, kind: 'python', command: `${py} "${cleanFile}"`, workdir: '' };
  }
  if (entry.kind === 'go_main') {
    return { name: 'Go Run', kind: 'go', command: 'go run .', workdir: '' };
  }
  if (entry.kind === 'rust_main') {
    return { name: 'Cargo Run', kind: 'rust', command: 'cargo run', workdir: '' };
  }
  const plFlag = quotedMod ? ` -pl ${quotedMod}` : '';
  if (entry.kind === 'spring_boot') {
    const runCmd = `mvn${plFlag} spring-boot:run`;
    return {
      name: `Spring Boot: ${entry.label}`,
      kind: 'spring_boot',
      command: runCmd,
      debugCommand: `${runCmd} "-Dspring-boot.run.jvmArguments=-agentlib:jdwp=transport=dt_socket,server=y,suspend=y,address=127.0.0.1:{{DEBUG_PORT}}"`,
      debugKind: 'java_jdi',
      beforeLaunchCommand: quotedMod ? `mvn -pl ${quotedMod} -am -DskipTests install` : '',
      workdir: ''
    };
  }
  const mainClass = entry.symbol || '';
  return {
    name: `Java Main: ${entry.label}`,
    kind: 'java_main',
    command: `mvn${plFlag} exec:java "-Dexec.mainClass=${mainClass}"`,
    debugCommand: `mvn${plFlag} exec:exec "-Dexec.executable=java" "-Dexec.args=-agentlib:jdwp=transport=dt_socket,server=y,suspend=y,address=127.0.0.1:{{DEBUG_PORT}} -classpath %classpath ${mainClass}"`,
    debugKind: 'java_jdi',
    beforeLaunchCommand: `mvn${quotedMod ? ` -pl ${quotedMod} -am` : ''} -DskipTests compile`,
    workdir: ''
  };
}

/** JetBrains IDEA 编辑器行号槽绿色 ▶ 点击后的快捷运行 / 调试浮层。 */
export function IdeGutterRunPopover({ sessionId, filePath, target, onClose }: IdeGutterRunPopoverProps) {
  const runConfigs = useIdeStore((s) => s.runConfigs) as ExtendedRunConfig[];
  const popRef = useRef<HTMLDivElement | null>(null);
  const [busy, setBusy] = useState(false);

  useEffect(() => {
    if (!target || typeof document === 'undefined') return;
    const onPointerDown = (event: PointerEvent) => {
      if (popRef.current && !popRef.current.contains(event.target as Node)) onClose();
    };
    const onKeyDown = (event: KeyboardEvent) => {
      if (event.key === 'Escape') onClose();
    };
    document.addEventListener('pointerdown', onPointerDown);
    document.addEventListener('keydown', onKeyDown);
    return () => {
      document.removeEventListener('pointerdown', onPointerDown);
      document.removeEventListener('keydown', onKeyDown);
    };
  }, [target, onClose]);

  if (!target) return null;

  const matched = findMatchingRunConfig(runConfigs, filePath, target.entry);
  const debugKind = matched ? resolveRunDebugKind(matched, runConfigs) : 'none';
  const canDebug = matched
    ? (debugKind === 'java_jdi' || debugKind === 'node_inspector')
    : (target.entry.kind === 'spring_boot' || target.entry.kind === 'java_main');
  const displayName = matched ? matched.name : target.entry.label;

  const launch = async (mode: 'run' | 'debug') => {
    if (busy) return;
    setBusy(true);
    try {
      const sid = sessionId || await useStore.getState().ensureSession();
      if (!sid) {
        useIdeStore.getState().setNotice({ tone: 'warn', text: '请先在左上角绑定项目目录后再启动运行' });
        onClose();
        return;
      }
      const ide = useIdeStore.getState();
      let config: RunConfig | null = matched;
      if (!config) {
        await ide.loadRunConfigs(sid).catch((e) => { void e; });
        config = findMatchingRunConfig(useIdeStore.getState().runConfigs as ExtendedRunConfig[], filePath, target.entry);
      }
      if (!config) {
        config = await ide.saveRunConfig(sid, buildOnDemandConfig(filePath, target.entry));
      }
      ide.selectRunConfig(config.id);
      ide.triggerRunCommand(mode);
      onClose();
    } catch (err) {
      useIdeStore.getState().setNotice({ tone: 'danger', text: `启动失败：${errorInfo(err).message}` });
    } finally {
      setBusy(false);
    }
  };

  return (
    <div
      ref={popRef}
      className="ide-gutter-run-popover"
      role="menu"
      aria-label={`运行 ${target.entry.label}`}
      data-workbench-menu-open="true"
      style={{ top: `${target.anchor.top}px`, left: `${target.anchor.left}px` }}
    >
      <ActionButton
        role="menuitem"
        size="xs"
        variant="ghost"
        className="ide-ctx-item"
        disabled={busy}
        onClick={() => { void launch('run'); }}
      >
        <span className="ide-ctx-label">
          <IdeIcon name="play" colored />
          <span>运行 {displayName}</span>
        </span>
      </ActionButton>
      {canDebug && (
        <ActionButton
          role="menuitem"
          size="xs"
          variant="ghost"
          className="ide-ctx-item"
          disabled={busy}
          onClick={() => { void launch('debug'); }}
        >
          <span className="ide-ctx-label">
            <IdeIcon name="bug" colored />
            <span>Debug {displayName}</span>
          </span>
        </ActionButton>
      )}
    </div>
  );
}
