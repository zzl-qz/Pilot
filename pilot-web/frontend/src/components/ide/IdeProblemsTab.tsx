import { useMemo, useState } from 'react';
import type { IdeDiagnostic, IdeDiagnosticSeverity } from '../../lib/ide/ide-api.js';
import { useIdeStore } from '../../lib/ide/ide-store.js';
import { Icon } from '../Icon.js';
import { ActionButton, EmptyState, StatusPill } from '../ui/index.js';
import { IdeIcon } from './IdeIcons.js';
import { buildDiagnosticsAiPrompt } from './ide-helpers.js';

interface IdeProblemsTabProps {
  sessionId: string | null;
  workspace: string;
  onSendToChat?: (prompt: string) => void | Promise<void>;
}

type ProblemFilter = 'all' | 'error' | 'warning' | 'info';

function severityTone(severity: IdeDiagnosticSeverity): 'danger' | 'warn' | 'info' | 'neutral' {
  if (severity === 'error') return 'danger';
  if (severity === 'warning') return 'warn';
  if (severity === 'info') return 'info';
  return 'neutral';
}

function severityLabel(severity: IdeDiagnosticSeverity): string {
  if (severity === 'error') return '错误';
  if (severity === 'warning') return '警告';
  if (severity === 'info') return '信息';
  return '提示';
}

/** 结构化诊断问题面板：按错误/警告筛选、一键重扫、精确定位跳转与单条/批量 AI 修复。 */
export function IdeProblemsTab({ sessionId, workspace, onSendToChat }: IdeProblemsTabProps) {
  const diagnostics = useIdeStore((s) => s.diagnostics);
  const loading = useIdeStore((s) => s.diagnosticsLoading);
  const error = useIdeStore((s) => s.diagnosticsError);

  const [filter, setFilter] = useState<ProblemFilter>('all');
  const [query, setQuery] = useState('');
  const [sendingKey, setSendingKey] = useState<string | null>(null);

  const counts = useMemo(() => {
    let errors = 0;
    let warnings = 0;
    let infos = 0;
    for (const item of diagnostics) {
      if (item.severity === 'error') errors += 1;
      else if (item.severity === 'warning') warnings += 1;
      else infos += 1;
    }
    return { all: diagnostics.length, error: errors, warning: warnings, info: infos };
  }, [diagnostics]);

  const filtered = useMemo(() => {
    const needle = query.trim().toLowerCase();
    return diagnostics.filter((item) => {
      if (filter === 'error' && item.severity !== 'error') return false;
      if (filter === 'warning' && item.severity !== 'warning') return false;
      if (filter === 'info' && (item.severity === 'error' || item.severity === 'warning')) return false;
      if (!needle) return true;
      return item.path.toLowerCase().includes(needle)
        || item.message.toLowerCase().includes(needle)
        || (item.code?.toLowerCase().includes(needle) ?? false);
    });
  }, [diagnostics, filter, query]);

  const handleJump = (item: IdeDiagnostic) => {
    if (!item.path) return;
    void useIdeStore.getState().openFile(sessionId, workspace, item.path, {
      line: item.line,
      column: item.column
    });
  };

  const handleAiFix = async (items: readonly IdeDiagnostic[], key: string, label?: string) => {
    if (!items.length || !onSendToChat || sendingKey) return;
    setSendingKey(key);
    try {
      const prompt = buildDiagnosticsAiPrompt(items, label);
      await onSendToChat(prompt);
    } finally {
      setSendingKey(null);
    }
  };

  return (
    <div className="ide-problems-tab" aria-label="项目诊断问题列表">
      <div className="ide-problems-toolbar">
        <div className="ide-problems-filters" role="group" aria-label="按级别筛选诊断">
          <ActionButton size="xs" variant="ghost" active={filter === 'all'} onClick={() => setFilter('all')}>
            全部 ({counts.all})
          </ActionButton>
          <ActionButton size="xs" variant="ghost" active={filter === 'error'} onClick={() => setFilter('error')}>
            错误 ({counts.error})
          </ActionButton>
          <ActionButton size="xs" variant="ghost" active={filter === 'warning'} onClick={() => setFilter('warning')}>
            警告 ({counts.warning})
          </ActionButton>
          <ActionButton size="xs" variant="ghost" active={filter === 'info'} onClick={() => setFilter('info')}>
            信息 ({counts.info})
          </ActionButton>
        </div>

        <div className="ide-problems-actions">
          <input
            type="text"
            className="ide-console-search"
            value={query}
            placeholder="筛选文件或消息…"
            aria-label="筛选诊断问题"
            onChange={(e) => setQuery(e.target.value)}
          />
          <ActionButton
            id="ide-problems-rescan"
            size="xs"
            variant="subtle"
            disabled={!sessionId || loading}
            icon={<Icon name="refresh" />}
            onClick={() => { if (sessionId) void useIdeStore.getState().loadDiagnostics(sessionId); }}
          >
            {loading ? '扫描中…' : '重新扫描'}
          </ActionButton>
          <ActionButton
            id="ide-problems-ai-fix-all"
            size="xs"
            variant="primary"
            disabled={filtered.length === 0 || sendingKey !== null}
            icon={<IdeIcon name="sparkle" />}
            title="将当前筛选出的全部问题交由 Pilot Agent 逐项修复"
            onClick={() => {
              const scopeLabel = filter === 'all' ? undefined : `${severityLabel(filter)}项`;
              void handleAiFix(filtered, '__batch__', scopeLabel);
            }}
          >
            {sendingKey === '__batch__' ? '发送中…' : `AI 修复 (${Math.min(filtered.length, 20)})`}
          </ActionButton>
        </div>
      </div>

      {error && <div className="ide-inline-error" role="alert">{error}</div>}

      <div className="ide-problems-list" role="list">
        {loading && diagnostics.length === 0 && (
          <div className="ide-tree-note">正在运行静态代码检查…</div>
        )}
        {!loading && filtered.length === 0 && (
          <EmptyState
            title={diagnostics.length === 0 ? '未发现静态诊断问题' : '当前筛选条件下无匹配问题'}
            description={diagnostics.length === 0 ? '点击右上角「重新扫描」可主动运行编译器与静态检查。' : '尝试切换全部级别或清空筛选词。'}
          />
        )}
        {filtered.map((item, idx) => {
          const rowKey = `${item.path}:${item.line}:${item.column ?? 0}:${idx}`;
          const loc = item.column ? `${item.path}:${item.line}:${item.column}` : `${item.path}:${item.line}`;
          return (
            <div key={rowKey} className="ide-problem-row" role="listitem">
              <ActionButton
                size="xs"
                variant="ghost"
                className="ide-problem-main"
                title={`跳转到 ${loc}`}
                onClick={() => handleJump(item)}
              >
                <StatusPill tone={severityTone(item.severity)} size="sm">
                  {severityLabel(item.severity)}
                </StatusPill>
                <span className="ide-problem-msg">{item.message}</span>
                <span className="ide-problem-loc">{loc}</span>
                {item.code && <StatusPill tone="neutral" mono size="sm">{item.code}</StatusPill>}
              </ActionButton>
              <ActionButton
                size="xs"
                variant="subtle"
                className="ide-problem-fix-btn"
                disabled={sendingKey !== null}
                icon={<IdeIcon name="sparkle" />}
                title="将此问题定位信息直接发给 Pilot Agent 修复"
                onClick={() => { void handleAiFix([item], rowKey); }}
              >
                AI 修复
              </ActionButton>
            </div>
          );
        })}
      </div>
    </div>
  );
}
