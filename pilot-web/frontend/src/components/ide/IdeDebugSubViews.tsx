import { useState, type KeyboardEvent } from 'react';
import { apiJson } from '../../api.js';
import { writeClipboard } from '../../lib/clipboard.js';
import { isImeComposing } from '../../lib/ime-guard.js';
import type { BreakpointSpec, DebugEvaluateResult, DebugVariable } from '../../lib/ide/ide-api.js';
import { useIdeStore } from '../../lib/ide/ide-store.js';
import { Icon } from '../Icon.js';
import { ActionButton, IconActionButton, StatusPill } from '../ui/index.js';
import type { DebugConsoleEntry } from './ide-helpers.js';

const MAX_VAR_DEPTH = 8;

function debugDirectBase(debugId: string): string {
  return `/api/ide/debug/sessions/${encodeURIComponent(debugId)}`;
}

export async function fetchExceptionBreakpoints(debugId: string): Promise<{ caught: boolean; uncaught: boolean } | null> {
  const raw = await apiJson<{
    exceptionBreakpoints?: { caught?: boolean; uncaught?: boolean };
    summary?: { exceptionBreakpoints?: { caught?: boolean; uncaught?: boolean } };
  }>(debugDirectBase(debugId));
  const exc = raw?.exceptionBreakpoints ?? raw?.summary?.exceptionBreakpoints;
  if (!exc) return null;
  return { caught: Boolean(exc.caught), uncaught: Boolean(exc.uncaught) };
}

export async function updateExceptionBreakpoints(
  debugId: string,
  caught: boolean,
  uncaught: boolean
): Promise<{ caught: boolean; uncaught: boolean }> {
  const res = await apiJson<{ caught?: boolean; uncaught?: boolean }>(
    `${debugDirectBase(debugId)}/exception-breakpoints`,
    {
      method: 'PUT',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ caught, uncaught })
    }
  );
  return { caught: Boolean(res?.caught ?? caught), uncaught: Boolean(res?.uncaught ?? uncaught) };
}

export async function setDebugVariable(
  debugId: string,
  payload: { frameId: string; scope?: string; name: string; value: string }
): Promise<{ ok: boolean; value?: string; type?: string; error?: string }> {
  const res = await apiJson<{ ok?: boolean; value?: string; type?: string; error?: string }>(
    `${debugDirectBase(debugId)}/variables/set`,
    {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(payload)
    }
  );
  if (!res) return { ok: false, error: '服务端返回空响应' };
  return { ok: Boolean(res.ok), value: res.value, type: res.type, error: res.error };
}

export function hasExpandableChildren(variable: DebugVariable): boolean {
  const ref = variable.variablesReference;
  if (ref === undefined || ref === null) return false;
  if (typeof ref === 'number') return ref > 0;
  const trimmed = String(ref).trim();
  return trimmed.length > 0 && trimmed !== '0';
}

interface ExceptionBreakpointsBarProps {
  caught: boolean;
  uncaught: boolean;
  disabled: boolean;
  onToggle: (kind: 'caught' | 'uncaught') => void;
}

export function DebugExceptionBreakpointsBar({
  caught,
  uncaught,
  disabled,
  onToggle
}: ExceptionBreakpointsBarProps) {
  return (
    <div className="ide-debug-exc-group" role="group" aria-label="异常断点">
      <span className="ide-debug-exc-label">异常断点</span>
      <ActionButton
        id="ide-dbg-exc-uncaught"
        size="xs"
        variant="ghost"
        active={uncaught}
        disabled={disabled}
        title="在抛出未捕获异常时自动暂停"
        onClick={() => onToggle('uncaught')}
      >
        未捕获异常
      </ActionButton>
      <ActionButton
        id="ide-dbg-exc-caught"
        size="xs"
        variant="ghost"
        active={caught}
        disabled={disabled}
        title="在抛出已捕获异常时自动暂停"
        onClick={() => onToggle('caught')}
      >
        已捕获异常
      </ActionButton>
    </div>
  );
}

interface VariableNodeProps {
  variable: DebugVariable;
  frameId: string | number;
  depth: number;
  variablesByRef: Record<string, DebugVariable[]>;
  loadingRefs: Record<string, boolean>;
  onLoadChildren: (frameId: string | number, ref: string | number) => Promise<void>;
  canEdit?: boolean;
  scope?: string;
  onSetVariable?: (frameId: string | number, name: string, value: string, scope?: string) => Promise<boolean>;
}

export function DebugVariableTreeNode({
  variable,
  frameId,
  depth,
  variablesByRef,
  loadingRefs,
  onLoadChildren,
  canEdit,
  scope,
  onSetVariable
}: VariableNodeProps) {
  const [expanded, setExpanded] = useState(false);
  const [editing, setEditing] = useState(false);
  const [draft, setDraft] = useState('');
  const [saving, setSaving] = useState(false);

  const expandable = depth < MAX_VAR_DEPTH && hasExpandableChildren(variable);
  const refKey = expandable ? `${frameId}:${String(variable.variablesReference)}` : '';
  const children = refKey ? variablesByRef[refKey] : undefined;
  const isLoading = Boolean(refKey && loadingRefs[refKey]);
  const editable = Boolean(
    canEdit && onSetVariable && variable.name && variable.name !== 'this' && variable.name !== '...' && variable.type !== 'meta'
  );

  let childScope: string | undefined;
  if (variable.name === 'this') {
    childScope = 'this';
  } else if (variable.variablesReference !== undefined && variable.variablesReference !== null) {
    childScope = String(variable.variablesReference);
  }

  const handleToggle = () => {
    if (!expandable || variable.variablesReference === undefined) return;
    const next = !expanded;
    setExpanded(next);
    if (next && children === undefined) {
      void onLoadChildren(frameId, variable.variablesReference);
    }
  };

  const startEdit = () => {
    setDraft(variable.value);
    setEditing(true);
  };

  const commitEdit = async () => {
    if (!onSetVariable || saving) return;
    setSaving(true);
    try {
      const ok = await onSetVariable(frameId, variable.name, draft, scope);
      if (ok) setEditing(false);
    } finally {
      setSaving(false);
    }
  };

  const handleEditKeyDown = (event: KeyboardEvent<HTMLInputElement>) => {
    if (isImeComposing(event)) return;
    if (event.key === 'Escape') {
      event.preventDefault();
      setEditing(false);
      return;
    }
    if (event.key === 'Enter') {
      event.preventDefault();
      void commitEdit();
    }
  };

  return (
    <div className="ide-var-node">
      <div className="ide-var-row" style={{ paddingLeft: `${6 + depth * 14}px` }}>
        {expandable ? (
          <IconActionButton
            size="xs"
            variant="ghost"
            label={expanded ? `收起 ${variable.name}` : `展开 ${variable.name}`}
            className={`ide-var-caret${expanded ? ' is-open' : ''}`}
            icon={<Icon name="chevron" />}
            onClick={handleToggle}
          />
        ) : (
          <span className="ide-var-caret-spacer" aria-hidden="true" />
        )}
        <span className="ide-var-name" title={variable.evaluateName || variable.name}>{variable.name}</span>
        {variable.type && <span className="ide-var-type">{variable.type}</span>}
        <span className="ide-var-eq" aria-hidden="true">=</span>
        {editing ? (
          <span className="ide-var-edit-wrap">
            <input
              type="text"
              className="ide-var-edit-input"
              value={draft}
              disabled={saving}
              autoFocus
              aria-label={`编辑 ${variable.name} 的新值`}
              onChange={(e) => setDraft(e.target.value)}
              onKeyDown={handleEditKeyDown}
            />
            <IconActionButton
              size="xs"
              variant="ghost"
              label={`确认修改 ${variable.name}`}
              disabled={saving}
              icon={<Icon name="check" />}
              onClick={() => { void commitEdit(); }}
            />
            <IconActionButton
              size="xs"
              variant="ghost"
              label={`取消修改 ${variable.name}`}
              disabled={saving}
              icon={<Icon name="close" />}
              onClick={() => setEditing(false)}
            />
          </span>
        ) : (
          <>
            <span className="ide-var-val" title={variable.value}>{variable.value}</span>
            {editable && (
              <ActionButton
                size="xs"
                variant="ghost"
                className="ide-var-edit-btn"
                title="修改当前暂停帧中的变量值"
                aria-label={`修改 ${variable.name} 的值`}
                onClick={startEdit}
              >
                改值
              </ActionButton>
            )}
            <IconActionButton
              size="xs"
              variant="ghost"
              className="ide-var-copy"
              label={`复制 ${variable.name} 的值`}
              title="复制变量值"
              icon={<Icon name="copy" />}
              onClick={() => {
                void writeClipboard(variable.value).then((ok) => {
                  if (ok) useIdeStore.getState().setNotice({ tone: 'ok', text: `已复制 ${variable.name}` });
                });
              }}
            />
          </>
        )}
      </div>
      {expanded && (
        <div className="ide-var-children">
          {isLoading && (
            <div className="ide-debug-note" style={{ paddingLeft: `${22 + depth * 14}px` }}>加载子属性…</div>
          )}
          {!isLoading && children && children.length === 0 && (
            <div className="ide-debug-note" style={{ paddingLeft: `${22 + depth * 14}px` }}>（无子属性）</div>
          )}
          {!isLoading && children && children.map((child, idx) => (
            <DebugVariableTreeNode
              key={`${child.name}:${idx}`}
              variable={child}
              frameId={frameId}
              depth={depth + 1}
              variablesByRef={variablesByRef}
              loadingRefs={loadingRefs}
              onLoadChildren={onLoadChildren}
              canEdit={canEdit}
              scope={childScope}
              onSetVariable={onSetVariable}
            />
          ))}
        </div>
      )}
    </div>
  );
}

interface WatchEvalPaneProps {
  canEvaluate: boolean;
  evalInput: string;
  evaluating: boolean;
  evalHistory: readonly DebugEvaluateResult[];
  onInputChange: (value: string) => void;
  onEvaluate: (expr: string) => Promise<void>;
  onAddWatch: (expr: string) => void;
  onRemoveWatch: (id: string) => void;
}

export function DebugWatchEvalPane({
  canEvaluate,
  evalInput,
  evaluating,
  evalHistory,
  onInputChange,
  onEvaluate,
  onAddWatch,
  onRemoveWatch
}: WatchEvalPaneProps) {
  const watches = useIdeStore((s) => s.watches);

  const handleKeyDown = (event: KeyboardEvent<HTMLInputElement>) => {
    if (isImeComposing(event)) return;
    if (event.key === 'Enter' && evalInput.trim()) {
      event.preventDefault();
      void onEvaluate(evalInput.trim());
    }
  };

  return (
    <div className="ide-debug-col-body">
      <div className="ide-eval-bar">
        <input
          type="text"
          className="ide-eval-input"
          value={evalInput}
          disabled={!canEvaluate || evaluating}
          placeholder={canEvaluate ? '输入表达式回车立即求值…' : '命中断点暂停后可对当前帧求值'}
          aria-label="调试表达式求值输入框"
          onChange={(e) => onInputChange(e.target.value)}
          onKeyDown={handleKeyDown}
        />
        <ActionButton
          size="xs"
          variant="secondary"
          disabled={!canEvaluate || !evalInput.trim() || evaluating}
          onClick={() => { void onEvaluate(evalInput.trim()); }}
        >
          求值
        </ActionButton>
        <ActionButton
          size="xs"
          variant="ghost"
          disabled={!evalInput.trim()}
          title="添加到持久 Watch 列表"
          onClick={() => {
            onAddWatch(evalInput.trim());
            onInputChange('');
          }}
        >
          + Watch
        </ActionButton>
      </div>

      {watches.length > 0 && (
        <div className="ide-debug-section">
          <div className="ide-debug-sublabel">Watch 监视 ({watches.length})</div>
          {watches.map((item) => (
            <div key={item.id} className="ide-watch-row">
              <span className="ide-var-name">{item.expression}</span>
              <span className="ide-var-eq" aria-hidden="true">=</span>
              {item.error ? (
                <span className="ide-watch-err">{item.error}</span>
              ) : (
                <span className="ide-var-val">{item.result ?? '（待暂停求值）'}</span>
              )}
              <IconActionButton
                size="xs"
                variant="ghost"
                label={`移除 Watch ${item.expression}`}
                icon={<Icon name="close" />}
                onClick={() => onRemoveWatch(item.id)}
              />
            </div>
          ))}
        </div>
      )}

      {evalHistory.length > 0 && (
        <div className="ide-debug-section">
          <div className="ide-debug-sublabel">求值历史</div>
          {evalHistory.map((entry, idx) => (
            <div key={`${entry.expression}:${idx}`} className="ide-eval-history-row">
              <div className="ide-eval-expr">&gt; {entry.expression}</div>
              {entry.error ? (
                <div className="ide-watch-err">{entry.error}</div>
              ) : (
                <div className="ide-eval-res">
                  <span>{entry.result || '(empty)'}</span>
                  {entry.type && <span className="ide-var-type">{entry.type}</span>}
                </div>
              )}
            </div>
          ))}
        </div>
      )}

      {watches.length === 0 && evalHistory.length === 0 && (
        <div className="ide-debug-note">输入表达式回车即可在当前栈帧求值，或点 + Watch 持续跟踪。</div>
      )}
    </div>
  );
}

interface BreakpointsPaneProps {
  sessionId: string | null;
  allBreakpoints: readonly BreakpointSpec[];
  onJumpToFile: (path: string, line: number) => void;
}

export function DebugBreakpointsPane({ sessionId, allBreakpoints, onJumpToFile }: BreakpointsPaneProps) {
  const handleToggleCurrentLine = () => {
    useIdeStore.getState().toggleCurrentLineBreakpoint(sessionId);
  };
  return (
    <div className="ide-debug-col-body">
      <div className="ide-bp-list-head">
        <span>共 {allBreakpoints.length} 个断点</span>
        <div className="ide-bp-head-actions">
          <ActionButton
            id="ide-debug-toggle-current-bp"
            size="xs"
            variant="subtle"
            title="在当前激活编辑器光标所在行设置或取消断点"
            onClick={handleToggleCurrentLine}
          >
            + 当前行断点
          </ActionButton>
          {allBreakpoints.length > 0 && (
            <ActionButton
              size="xs"
              variant="ghost"
              onClick={() => useIdeStore.getState().clearBreakpoints(undefined, sessionId)}
            >
              全部清除
            </ActionButton>
          )}
        </div>
      </div>
      {allBreakpoints.length === 0 ? (
        <div className="ide-debug-note">暂无断点。点击编辑器行号或左侧断点槽即可设置/取消断点，右键可设条件/日志断点。</div>
      ) : allBreakpoints.map((bp) => {
        const fileName = bp.path.split('/').pop() || bp.path;
        return (
          <div key={`${bp.path}:${bp.line}`} className={`ide-bp-row${bp.enabled ? '' : ' is-disabled'}`}>
            <input
              type="checkbox"
              checked={bp.enabled}
              aria-label={`启用 ${fileName}:${bp.line} 断点`}
              onChange={(e) => {
                useIdeStore.getState().updateBreakpoint(bp.path, bp.line, { enabled: e.target.checked }, sessionId);
              }}
            />
            <ActionButton
              size="xs"
              variant="ghost"
              className="ide-bp-jump"
              title={`${bp.path}:${bp.line}`}
              onClick={() => onJumpToFile(bp.path, bp.line)}
            >
              <span className="ide-bp-file">{fileName}:{bp.line}</span>
              {bp.condition && <StatusPill tone="warn" mono size="sm">if {bp.condition}</StatusPill>}
              {bp.logMessage && <StatusPill tone="info" size="sm">log</StatusPill>}
            </ActionButton>
            <IconActionButton
              size="xs"
              variant="ghost"
              label={`删除断点 ${fileName}:${bp.line}`}
              icon={<Icon name="trash" />}
              onClick={() => useIdeStore.getState().toggleBreakpoint(bp.path, bp.line, { sessionId })}
            />
          </div>
        );
      })}
    </div>
  );
}

export function DebugOutputPane({
  entries,
  onClear
}: {
  entries: readonly DebugConsoleEntry[];
  onClear: () => void;
}) {
  return (
    <div className="ide-debug-col-body">
      <div className="ide-bp-list-head">
        <span>调试输出 ({entries.length})</span>
        {entries.length > 0 && (
          <ActionButton size="xs" variant="ghost" onClick={onClear}>清空</ActionButton>
        )}
      </div>
      {entries.length === 0 ? (
        <div className="ide-debug-note">等待调试会话输出…</div>
      ) : (
        <div className="ide-debug-output-log">
          {entries.map((item) => (
            <div key={item.id} className={`ide-debug-out-line is-${item.category}`}>
              {item.text}
            </div>
          ))}
        </div>
      )}
    </div>
  );
}
