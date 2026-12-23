import { Text } from '@codemirror/state';
import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { errorInfo } from '../../lib/errors.js';
import { ideApi } from '../../lib/ide/ide-api.js';
import { useIdeStore } from '../../lib/ide/ide-store.js';
import { Icon } from '../Icon.js';
import { ActionButton, EmptyState, StatusPill } from '../ui/index.js';
import { IdeFileIcon, IdeIcon } from './IdeIcons.js';
import {
  DOC_MARKER_TONES,
  addCustomDocMarkerRule,
  buildWorkspaceMarkerRegex,
  cloneDefaultDocMarkerRules,
  parseWorkspaceMarkerHits,
  scanCommentMarkersInDoc,
  type IdeDocMarkerHit,
  type IdeDocMarkerRule,
  type IdeDocMarkerTone
} from './ide-doc-markers.js';

interface IdeMarkersTabProps {
  sessionId: string | null;
  workspace: string;
  onSendToChat?: (prompt: string) => void | Promise<void>;
}

type MarkerScope = 'file' | 'workspace';

function toneToPill(tone: IdeDocMarkerTone): 'warn' | 'info' | 'ok' | 'danger' | 'neutral' {
  if (tone === 'warn') return 'warn';
  if (tone === 'danger') return 'danger';
  if (tone === 'ok') return 'ok';
  if (tone === 'info') return 'info';
  return 'neutral';
}

function nextTone(cur: IdeDocMarkerTone): IdeDocMarkerTone {
  const idx = DOC_MARKER_TONES.findIndex((t) => t.value === cur);
  return DOC_MARKER_TONES[(idx + 1) % DOC_MARKER_TONES.length].value;
}

/** IDEA 风格标记工具窗（@todo / @focus / 自定义标识）：支持当前文件与全项目扫描、按标识筛选、一键跳行与自定义管理。 */
export function IdeMarkersTab({ sessionId, workspace, onSendToChat }: IdeMarkersTabProps) {
  const tabs = useIdeStore((s) => s.tabs);
  const activeTabPath = useIdeStore((s) => s.activeTabPath);
  const rules = useIdeStore((s) => s.docMarkerRules);
  const filterTag = useIdeStore((s) => s.markerFilterTag);

  const activeTab = useMemo(
    () => tabs.find((item) => item.path === activeTabPath) ?? tabs[0] ?? null,
    [tabs, activeTabPath]
  );

  const [scope, setScope] = useState<MarkerScope>('file');
  const [query, setQuery] = useState('');
  const [manageOpen, setManageOpen] = useState(false);
  const [newTag, setNewTag] = useState('');
  const [newLabel, setNewLabel] = useState('');
  const [newTone, setNewTone] = useState<IdeDocMarkerTone>('info');
  const [formError, setFormError] = useState('');

  const [wsHits, setWsHits] = useState<IdeDocMarkerHit[]>([]);
  const [wsLoading, setWsLoading] = useState(false);
  const [wsError, setWsError] = useState('');
  const [sendingKey, setSendingKey] = useState<string | null>(null);
  const scanSeqRef = useRef(0);

  const fileHits = useMemo(() => {
    if (!activeTab || activeTab.binary || !activeTab.content) return [];
    return scanCommentMarkersInDoc(Text.of(activeTab.content.split('\n')), activeTab.path, rules);
  }, [activeTab?.path, activeTab?.content, activeTab?.binary, rules]);

  const scanWorkspace = useCallback(async () => {
    if (!sessionId) { setWsHits([]); setWsError(''); return; }
    const regex = buildWorkspaceMarkerRegex(rules);
    if (!regex) { setWsHits([]); setWsError(''); return; }
    const seq = ++scanSeqRef.current;
    setWsLoading(true);
    setWsError('');
    try {
      const res = await ideApi.findInFiles(sessionId, regex, { regex: true, caseSensitive: false, limit: 240 });
      if (scanSeqRef.current !== seq) return;
      setWsHits(parseWorkspaceMarkerHits(res.items, rules));
    } catch (err) {
      if (scanSeqRef.current !== seq) return;
      setWsError(errorInfo(err).message || '扫描项目标记失败');
    } finally {
      if (scanSeqRef.current === seq) setWsLoading(false);
    }
  }, [sessionId, rules]);

  useEffect(() => {
    if (scope === 'workspace') void scanWorkspace();
  }, [scope, scanWorkspace, workspace]);

  const activeHits = scope === 'workspace' ? wsHits : fileHits;

  const countsByTag = useMemo(() => {
    const map = new Map<string, number>();
    for (const hit of activeHits) map.set(hit.tag, (map.get(hit.tag) ?? 0) + 1);
    return map;
  }, [activeHits]);

  const filteredHits = useMemo(() => {
    const needle = query.trim().toLowerCase();
    return activeHits.filter((hit) => {
      if (filterTag !== 'all' && hit.tag !== filterTag) return false;
      if (!needle) return true;
      return hit.path.toLowerCase().includes(needle)
        || hit.text.toLowerCase().includes(needle)
        || hit.tag.includes(needle)
        || hit.label.toLowerCase().includes(needle);
    });
  }, [activeHits, filterTag, query]);

  const groupedByFile = useMemo(() => {
    const groups = new Map<string, IdeDocMarkerHit[]>();
    for (const hit of filteredHits) {
      const list = groups.get(hit.path);
      if (list) list.push(hit);
      else groups.set(hit.path, [hit]);
    }
    return [...groups.entries()];
  }, [filteredHits]);

  const handleJump = (hit: IdeDocMarkerHit) => {
    void useIdeStore.getState().openFile(sessionId, workspace, hit.path, { line: hit.line, column: hit.column });
  };

  const handleSendMarkerToChat = async (hit: IdeDocMarkerHit, key: string) => {
    if (!onSendToChat || sendingKey) return;
    setSendingKey(key);
    try {
      await onSendToChat(`请处理 \`${hit.path}:${hit.line}\` 处的 \`@${hit.tag}\` 标记：\n${hit.text}`);
    } finally {
      setSendingKey(null);
    }
  };

  const updateRules = (next: IdeDocMarkerRule[]) => {
    useIdeStore.getState().setDocMarkerRules(next);
  };

  const handleAddRule = () => {
    const result = addCustomDocMarkerRule(rules, { tag: newTag, label: newLabel, tone: newTone });
    if (result.error) { setFormError(result.error); return; }
    updateRules(result.rules);
    setNewTag(''); setNewLabel(''); setFormError('');
  };

  const handleToggleRule = (tag: string) => {
    updateRules(rules.map((r) => (r.tag === tag ? { ...r, enabled: !r.enabled } : r)));
  };

  const handleCycleRuleTone = (tag: string) => {
    updateRules(rules.map((r) => (r.tag === tag ? { ...r, tone: nextTone(r.tone) } : r)));
  };

  const handleDeleteRule = (tag: string) => {
    updateRules(rules.filter((r) => r.tag !== tag || r.builtin));
    if (filterTag === tag) useIdeStore.getState().setMarkerFilterTag('all');
  };

  const enabledRules = rules.filter((r) => r.enabled);

  return (
    <div className="ide-markers-tab" aria-label="注释标记与待办列表">
      <div className="ide-markers-toolbar">
        <div className="ide-markers-scope" role="group" aria-label="扫描范围">
          <ActionButton id="ide-markers-scope-file" size="xs" variant="ghost" active={scope === 'file'} onClick={() => setScope('file')}>
            当前文件 ({fileHits.length})
          </ActionButton>
          <ActionButton
            id="ide-markers-scope-workspace"
            size="xs"
            variant="ghost"
            active={scope === 'workspace'}
            disabled={!sessionId}
            onClick={() => setScope('workspace')}
          >
            整个项目{scope === 'workspace' ? ` (${wsHits.length})` : ''}
          </ActionButton>
        </div>

        <div className="ide-markers-filters" role="group" aria-label="按标识筛选">
          <ActionButton
            size="xs"
            variant="ghost"
            active={filterTag === 'all'}
            onClick={() => useIdeStore.getState().setMarkerFilterTag('all')}
          >
            全部 ({activeHits.length})
          </ActionButton>
          {enabledRules.map((rule) => (
            <ActionButton
              key={rule.tag}
              size="xs"
              variant="ghost"
              active={filterTag === rule.tag}
              className={`ide-marker-filter-btn is-${rule.tone}`}
              onClick={() => useIdeStore.getState().setMarkerFilterTag(rule.tag)}
            >
              @{rule.tag} ({countsByTag.get(rule.tag) ?? 0})
            </ActionButton>
          ))}
        </div>

        <div className="ide-markers-actions">
          <input
            type="text"
            className="ide-console-search"
            value={query}
            placeholder="筛选文件或标记内容…"
            aria-label="筛选注释标记"
            onChange={(e) => setQuery(e.target.value)}
          />
          {scope === 'workspace' && (
            <ActionButton
              size="xs"
              variant="subtle"
              disabled={!sessionId || wsLoading}
              icon={<Icon name="refresh" />}
              onClick={() => { void scanWorkspace(); }}
            >
              {wsLoading ? '扫描中…' : '重扫'}
            </ActionButton>
          )}
          <ActionButton
            id="ide-markers-manage-btn"
            size="xs"
            variant={manageOpen ? 'primary' : 'subtle'}
            onClick={() => { setManageOpen((v) => !v); setFormError(''); }}
          >
            管理标识
          </ActionButton>
        </div>
      </div>

      {manageOpen && (
        <div className="ide-markers-manager" role="region" aria-label="自定义注释标识管理">
          <div className="ide-markers-rule-list">
            {rules.map((rule) => (
              <div key={rule.tag} className={`ide-markers-rule-chip${rule.enabled ? '' : ' is-disabled'}`}>
                <span className={`ide-doc-marker-pill is-${rule.tone}`}>@{rule.tag}</span>
                <span className="ide-markers-rule-label">{rule.label}</span>
                <ActionButton size="xs" variant="ghost" title="切换高亮色" onClick={() => handleCycleRuleTone(rule.tag)}>
                  换色
                </ActionButton>
                <ActionButton size="xs" variant="ghost" onClick={() => handleToggleRule(rule.tag)}>
                  {rule.enabled ? '禁用' : '启用'}
                </ActionButton>
                {!rule.builtin && (
                  <ActionButton size="xs" variant="ghost" onClick={() => handleDeleteRule(rule.tag)}>
                    删除
                  </ActionButton>
                )}
              </div>
            ))}
          </div>

          <div className="ide-markers-add-row">
            <input
              id="ide-marker-new-tag"
              type="text"
              className="ide-console-search ide-marker-input-tag"
              value={newTag}
              placeholder="新标识名，如 @fixme / @perf"
              aria-label="新标识注解名"
              onChange={(e) => { setNewTag(e.target.value); setFormError(''); }}
              onKeyDown={(e) => { if (e.key === 'Enter') handleAddRule(); }}
            />
            <input
              id="ide-marker-new-label"
              type="text"
              className="ide-console-search ide-marker-input-label"
              value={newLabel}
              placeholder="展示别名（可选）"
              aria-label="标识展示别名"
              onChange={(e) => setNewLabel(e.target.value)}
              onKeyDown={(e) => { if (e.key === 'Enter') handleAddRule(); }}
            />
            <div className="ide-marker-tone-group" role="group" aria-label="选择语义配色">
              {DOC_MARKER_TONES.map((t) => (
                <ActionButton
                  key={t.value}
                  size="xs"
                  variant="ghost"
                  active={newTone === t.value}
                  className={`ide-marker-tone-btn is-${t.value}`}
                  onClick={() => setNewTone(t.value)}
                >
                  {t.label}
                </ActionButton>
              ))}
            </div>
            <ActionButton id="ide-marker-add-submit" size="xs" variant="primary" onClick={handleAddRule}>
              添加
            </ActionButton>
            <ActionButton
              size="xs"
              variant="ghost"
              title="恢复默认 @todo 与 @focus"
              onClick={() => { updateRules(cloneDefaultDocMarkerRules()); useIdeStore.getState().setMarkerFilterTag('all'); }}
            >
              恢复默认
            </ActionButton>
          </div>
          {formError && <div className="ide-markers-form-error">{formError}</div>}
        </div>
      )}

      {wsError && scope === 'workspace' && <div className="ide-problems-error">{wsError}</div>}

      <div className="ide-markers-list">
        {scope === 'workspace' && wsLoading && wsHits.length === 0 && (
          <div className="ide-editor-loading">正在扫描工作区中的 @todo / @focus 与自定义标识…</div>
        )}
        {!(scope === 'workspace' && wsLoading && wsHits.length === 0) && groupedByFile.length === 0 && (
          <EmptyState
            title="当前范围暂无注释标识"
            description="在文档注释或行内注释中写入 @todo、@focus 或自定义 @标识，即可高亮展示并一键跳转。"
            icon={<IdeIcon name="sparkle" />}
          />
        )}
        {groupedByFile.map(([filePath, items]) => (
          <div key={filePath} className="ide-markers-group">
            <div className="ide-markers-group-head">
              <IdeFileIcon name={filePath.split('/').pop() || filePath} />
              <span className="ide-markers-group-path">{filePath}</span>
              <StatusPill tone="neutral" mono size="sm">{items.length}</StatusPill>
            </div>
            {items.map((hit, idx) => {
              const rowKey = `${hit.path}:${hit.line}:${hit.column}:${hit.tag}:${idx}`;
              return (
                <div key={rowKey} className="ide-markers-row">
                  <ActionButton
                    size="xs"
                    variant="ghost"
                    className="ide-markers-jump-btn"
                    onClick={() => handleJump(hit)}
                  >
                    <span className={`ide-doc-marker-pill is-${hit.tone}`}>@{hit.tag}</span>
                    <StatusPill tone={toneToPill(hit.tone)} mono size="sm">L{hit.line}</StatusPill>
                    <span className="ide-markers-row-text">{hit.text}</span>
                  </ActionButton>
                  {onSendToChat && (
                    <ActionButton
                      size="xs"
                      variant="ghost"
                      disabled={sendingKey === rowKey}
                      title="将该标记连同源码位置发给 Pilot 处理"
                      onClick={() => { void handleSendMarkerToChat(hit, rowKey); }}
                    >
                      发给 Pilot
                    </ActionButton>
                  )}
                </div>
              );
            })}
          </div>
        ))}
      </div>
    </div>
  );
}
