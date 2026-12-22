import { useCallback, useEffect, useMemo, useRef, useState, type RefObject } from 'react';
import { splitAttachmentMarkers } from '../lib/attachments/attachments.js';
import { readDraft, writeDraft } from '../lib/drafts.js';
import { comparisonOptions } from '../lib/project/sessions.js';
import { safeSessionStorage } from '../lib/safe-storage.js';
import { submissions } from '../lib/submissions.js';
import { SubmissionNotice } from './SubmissionNotice.js';
import { apiJson } from '../api.js';
import { errorInfo } from '../lib/errors.js';
import { isRunEnd, RUN_END_EVENTS } from '../lib/events.js';
import { useStore } from '../store.js';
import { sameUserInput } from '../thread-utils.js';
import type { EventEnvelope } from '../types/events.js';
import { Icon } from './Icon.jsx';
import { MarkdownBody } from './MarkdownBody.jsx';
import { ActionButton } from './ui/ActionButton.js';
import { EmptyState } from './ui/EmptyState.js';
import { IconActionButton } from './ui/IconActionButton.js';
import { SelectField } from './ui/SelectField.js';
import { StatusPill, type StatusPillTone } from './ui/StatusPill.js';
import './SplitSessionPane.css';

type SplitPaneMode = 'chat' | 'diff';
interface LineageChild { id: string; title: string; forkedAtSequence: number; worktreeBranch?: string; createdAt?: string; }
interface LineageResponse {
  sessionId: string; title: string; forkedFromSessionId?: string | null;
  forkedFromTitle?: string | null; forkedAtSequence?: number; children?: LineageChild[];
}
interface CompareSessionSummary { id: string; title: string; workspace?: string | null; worktreeBranch?: string; }
interface CompareFileDiff { path: string; status: string; additions: number; deletions: number; patch: string; }
interface CompareResponse {
  left: CompareSessionSummary; right: CompareSessionSummary;
  sameWorkspace: boolean; sharedForkOrigin: boolean; diffAvailable: boolean; diffNote: string;
  files: CompareFileDiff[];
}
interface TranscriptTurn {
  key: string; role: 'user' | 'assistant'; text: string;
  userBody?: string; attachmentNames?: string[];
  sequence: number; timestamp?: string | number; runId?: string | null;
}
interface QuickChip { id: string; label: string; tag: string; }

const MODE_TABS: ReadonlyArray<{ id: SplitPaneMode; label: string }> = [
  { id: 'chat', label: '对话对照' }, { id: 'diff', label: 'Worktree 代码差异' }
];
const DIFF_LINE_PREVIEW_LIMIT = 400;

function formatTurnTime(raw?: string | number): string {
  if (raw == null || raw === '') return '';
  const millis = typeof raw === 'number' ? raw : Date.parse(String(raw));
  if (!Number.isFinite(millis) || millis <= 0) return '';
  const date = new Date(millis);
  return `${String(date.getHours()).padStart(2, '0')}:${String(date.getMinutes()).padStart(2, '0')}`;
}

function appendTurnFromEvent(turns: TranscriptTurn[], event: EventEnvelope): TranscriptTurn[] {
  const payload = (event.payload || {}) as Record<string, unknown>;
  if (event.type === 'user.message' || event.type === 'run.started') {
    const text = String(payload.input || payload.text || '');
    const { body, files } = splitAttachmentMarkers(text);
    const names = files.map(file => file.name);
    if (Array.isArray(payload.attachments)) {
      for (const item of payload.attachments) {
        if (typeof item?.name === 'string' && item.name && !names.includes(item.name)) names.push(item.name);
      }
    }
    if (!body.trim() && !names.length) return turns;
    const prev = turns[turns.length - 1];
    if (prev?.role === 'user' && sameUserInput(prev.text, text) && (!prev.runId || !event.runId || prev.runId === event.runId)
      && prev.attachmentNames?.join('\0') === names.join('\0')) return turns;
    return [...turns, { key: `u-${event.sequence}-${turns.length}`, role: 'user', text, userBody: body, attachmentNames: names, sequence: event.sequence, timestamp: event.timestamp, runId: event.runId }];
  }
  if (event.type === 'assistant.block') {
    if (payload.kind !== 'text' || !payload.settled || payload.aborted) return turns;
    const text = String(payload.text || '');
    if (!text) return turns;
    const prev = turns[turns.length - 1];
    if (prev && prev.role === 'assistant' && prev.runId === event.runId) {
      const merged = [...turns];
      merged[merged.length - 1] = { ...prev, text: prev.text + text, timestamp: event.timestamp ?? prev.timestamp };
      return merged;
    }
    return [...turns, { key: `a-${event.sequence}-${turns.length}`, role: 'assistant', text, sequence: event.sequence, timestamp: event.timestamp, runId: event.runId }];
  }
  return turns;
}

function extractTurns(events: readonly EventEnvelope[]): TranscriptTurn[] {
  let turns: TranscriptTurn[] = [];
  for (const event of events) turns = appendTurnFromEvent(turns, event);
  return turns;
}

function diffStatusMeta(status: string): { label: string; tone: StatusPillTone } {
  if (status === 'A') return { label: '新增', tone: 'ok' };
  if (status === 'D') return { label: '删除', tone: 'danger' };
  return { label: '修改', tone: 'info' };
}

function classifyPatchLine(line: string): 'add' | 'del' | 'hunk' | 'meta' | 'ctx' {
  if (
    line.startsWith('diff --git ') || line.startsWith('--- ') || line.startsWith('+++ ')
    || line.startsWith('index ') || line.startsWith('new file') || line.startsWith('deleted file')
  ) {
    return 'meta';
  }
  if (line.startsWith('@@')) return 'hunk';
  if (line.startsWith('+')) return 'add';
  if (line.startsWith('-')) return 'del';
  return 'ctx';
}

/** 双会话分屏对照面板：支持分叉血缘互跳、并排对话收发与双 Worktree 文件级代码差异审阅。 */
export function SplitSessionPane({
  primarySessionId, compareSessionId, onChangeCompareSession, onSwitchPrimary, onClose
}: {
  primarySessionId: string | null;
  compareSessionId: string;
  onChangeCompareSession: (id: string) => void;
  onSwitchPrimary: (id: string) => void;
  onClose: () => void;
}) {
  const sessions = useStore((state) => state.sessions);
  const [mode, setMode] = useState<SplitPaneMode>('chat');
  const [compareLineage, setCompareLineage] = useState<LineageResponse | null>(null);
  const [primaryLineage, setPrimaryLineage] = useState<LineageResponse | null>(null);
  const [turns, setTurns] = useState<TranscriptTurn[]>([]);
  const [liveReply, setLiveReply] = useState('');
  const [chatLoading, setChatLoading] = useState(false);
  const [chatError, setChatError] = useState('');
  const [running, setRunning] = useState(false);
  const draftId = 'compare:' + compareSessionId;
  const [draft, setDraft] = useState(() => readDraft(safeSessionStorage(), draftId));
  const [revision, setRevision] = useState(0);
  const alive = useRef(true);
  useEffect(() => {
    alive.current = true;
    return () => { alive.current = false; };
  }, []);
  const [sending, setSending] = useState(false);
  const [compareData, setCompareData] = useState<CompareResponse | null>(null);
  const [diffLoading, setDiffLoading] = useState(false);
  const [diffError, setDiffError] = useState('');
  const [expandedFiles, setExpandedFiles] = useState<Record<string, boolean>>({});
  const composingRef = useRef(false);
  const chatScrollRef = useRef<HTMLDivElement>(null);
  const followBottom = useRef(true);

  const sideChats = useStore(state => state.sideChats.items);
  const { choices: selectableSessions } = useMemo(
    () => comparisonOptions(sessions, primarySessionId, sideChats), [sessions, primarySessionId, sideChats]
  );
  const compareSessionMeta = useMemo(() => sessions.find((item) => item.id === compareSessionId) ?? null, [sessions, compareSessionId]);

  const loadLineage = useCallback(async () => {
    if (!compareSessionId) return;
    try {
      const compareReq = apiJson<LineageResponse>(`/api/sessions/${encodeURIComponent(compareSessionId)}/lineage`);
      const primaryReq = primarySessionId && primarySessionId !== compareSessionId
        ? apiJson<LineageResponse>(`/api/sessions/${encodeURIComponent(primarySessionId)}/lineage`)
        : Promise.resolve(null);
      const [compareRes, primaryRes] = await Promise.all([compareReq, primaryReq]);
      setCompareLineage(compareRes); setPrimaryLineage(primaryRes);
    } catch (loadError) { console.debug('[split-session-pane] lineage load failed', loadError); }
  }, [compareSessionId, primarySessionId]);

  const loadDiff = useCallback(async () => {
    if (!primarySessionId || !compareSessionId) { setCompareData(null); setDiffError(''); return; }
    setDiffLoading(true); setDiffError('');
    try {
      const loaded = await apiJson<CompareResponse>(`/api/sessions/${encodeURIComponent(primarySessionId)}/compare/${encodeURIComponent(compareSessionId)}`);
      setCompareData(loaded);
      const initialExpanded: Record<string, boolean> = {};
      for (const file of (loaded?.files || []).slice(0, 3)) initialExpanded[file.path] = true;
      setExpandedFiles(initialExpanded);
    } catch (loadError) { setDiffError(errorInfo(loadError).message || '读取双 Worktree 差异失败'); setCompareData(null); }
    finally { setDiffLoading(false); }
  }, [primarySessionId, compareSessionId]);

  const loadChatSnapshot = useCallback(async (signal: AbortSignal) => {
    if (!compareSessionId) return null;
    setChatLoading(true); setChatError('');
    try {
      const [history, active] = await Promise.all([
        apiJson<{ events?: EventEnvelope[] }>(`/api/sessions/${encodeURIComponent(compareSessionId)}/history?limit=120`, { signal }),
        apiJson<{ runId?: string | null }>(`/api/sessions/${encodeURIComponent(compareSessionId)}/runs/active`, { signal })
      ]);
      if (signal.aborted) return null;
      const events = history?.events || [];
      setTurns(extractTurns(events)); setLiveReply(''); setRunning(Boolean(active?.runId));
      return events.reduce((max, event) => Math.max(max, Number(event.sequence) || 0), 0);
    } catch (loadError) {
      if (!signal.aborted) setChatError(errorInfo(loadError).message || '读取对照会话历史失败');
      return null;
    } finally { if (!signal.aborted) setChatLoading(false); }
  }, [compareSessionId]);

  useEffect(() => { void loadLineage(); }, [loadLineage]);

  useEffect(() => {
    if (!compareSessionId) return undefined;
    const controller = new AbortController();
    let source: EventSource | null = null;
    void loadChatSnapshot(controller.signal).then((lastSeq) => {
      if (controller.signal.aborted || lastSeq == null || typeof EventSource === 'undefined') return;
      let cursor = lastSeq;
      source = new EventSource(`/api/sessions/${encodeURIComponent(compareSessionId)}/events?after=${cursor}`);
      const handleEvent = (message: MessageEvent<string>) => {
        let envelope: EventEnvelope;
        try { envelope = JSON.parse(message.data) as EventEnvelope; } catch (parseError) {
          console.debug('[split-session-pane] ignored malformed SSE event', parseError);
          return;
        }
        if (controller.signal.aborted || envelope.sessionId !== compareSessionId) return;
        const isPreview = envelope.type === 'assistant.block.preview';
        if (!isPreview && envelope.sequence && envelope.sequence <= cursor) return;
        if (!isPreview) cursor = Math.max(cursor, Number(envelope.sequence) || 0);
        if (isPreview) {
          const payload = (envelope.payload || {}) as { kind?: string; delta?: string; reset?: boolean };
          if (payload.kind === 'text') setLiveReply((current) => (payload.reset ? '' : current + (payload.delta || '')));
          return;
        }
        setTurns((current) => appendTurnFromEvent(current, envelope));
        if (envelope.type === 'run.started') { setRunning(true); setLiveReply(''); }
        if (envelope.type === 'assistant.block') {
          const payload = (envelope.payload || {}) as { kind?: string; settled?: boolean; aborted?: boolean };
          if (payload.kind === 'text' && (payload.settled || payload.aborted)) setLiveReply('');
        }
        if (isRunEnd(envelope.type)) { setRunning(false); setLiveReply(''); }
      };
      for (const type of ['user.message', 'run.started', 'assistant.block', 'assistant.block.preview', ...RUN_END_EVENTS]) {
        source.addEventListener(type, handleEvent);
      }
      source.onerror = () => { if (!controller.signal.aborted) console.debug('[split-session-pane] SSE interrupted'); };
    });
    return () => { controller.abort(); source?.close(); };
  }, [compareSessionId, loadChatSnapshot, revision]);

  useEffect(() => { if (mode === 'diff') void loadDiff(); }, [mode, loadDiff]);
  useEffect(() => {
    const container = chatScrollRef.current;
    if (container && mode === 'chat' && followBottom.current) container.scrollTop = container.scrollHeight;
  }, [turns.length, liveReply, mode]);

  const handleSendReply = async () => {
    const trimmed = draft.trim();
    if (!trimmed || !compareSessionId || sending) return;
    setSending(true); setChatError('');
    try {
      const result = await submissions.submit(compareSessionId, { content: trimmed }, () => alive.current);
      if (result.state !== 'accepted') throw Error(result.message || '对照会话已切换，消息未发送');
      const storage = safeSessionStorage();
      if (readDraft(storage, draftId) === draft) writeDraft(storage, draftId, '');
      if (!alive.current) return;
      followBottom.current = true;
      setDraft('');
      setRevision(value => value + 1);
    } catch (sendError) {
      setChatError(errorInfo(sendError).message || '向对照会话发送消息失败');
    } finally { setSending(false); }
  };

  const quickChips = useMemo<QuickChip[]>(() => {
    const map = new Map<string, QuickChip>();
    const addChip = (id: string | null | undefined, label: string, tag: string) => {
      if (!id || id === compareSessionId || map.has(id) || !selectableSessions.some(item => item.id === id)) return;
      map.set(id, { id, label: label || id, tag });
    };
    if (compareLineage?.forkedFromSessionId) addChip(compareLineage.forkedFromSessionId, compareLineage.forkedFromTitle || '原对话', '来源');
    for (const child of compareLineage?.children || []) addChip(child.id, child.title, child.worktreeBranch ? '分支' : '子分叉');
    if (primaryLineage?.forkedFromSessionId) addChip(primaryLineage.forkedFromSessionId, primaryLineage.forkedFromTitle || '主对话来源', '主源');
    for (const child of primaryLineage?.children || []) addChip(child.id, child.title, '同源分支');
    return [...map.values()].slice(0, 6);
  }, [compareLineage, primaryLineage, compareSessionId, selectableSessions]);

  const lineageNotice = useMemo(() => {
    if (compareLineage?.forkedFromSessionId) {
      return { prefix: '分叉自', originId: compareLineage.forkedFromSessionId, originTitle: compareLineage.forkedFromTitle || compareLineage.forkedFromSessionId, sequence: compareLineage.forkedAtSequence || 0 };
    }
    if (primaryLineage?.forkedFromSessionId) {
      return { prefix: '主会话分叉自', originId: primaryLineage.forkedFromSessionId, originTitle: primaryLineage.forkedFromTitle || primaryLineage.forkedFromSessionId, sequence: primaryLineage.forkedAtSequence || 0 };
    }
    return null;
  }, [compareLineage, primaryLineage]);

  const diffTotals = useMemo(() => {
    const files = compareData?.files || [];
    let additions = 0; let deletions = 0;
    for (const file of files) { additions += file.additions; deletions += file.deletions; }
    return { count: files.length, additions, deletions };
  }, [compareData]);

  const allFilesExpanded = useMemo(() => {
    const files = compareData?.files || [];
    return files.length > 0 && files.every((file) => Boolean(expandedFiles[file.path]));
  }, [compareData, expandedFiles]);

  const toggleAllFiles = () => {
    const nextState = !allFilesExpanded;
    const nextMap: Record<string, boolean> = {};
    for (const file of compareData?.files || []) nextMap[file.path] = nextState;
    setExpandedFiles(nextMap);
  };

  const displayTitle = compareLineage?.title || compareSessionMeta?.title || '分屏对照会话';
  const branchBadge = compareData?.right?.id === compareSessionId ? compareData.right.worktreeBranch : '';
  const compareWorkspace = compareSessionMeta?.workspace
    || (compareData?.right?.id === compareSessionId ? compareData.right.workspace || '' : '')
    || undefined;

  return (
    <aside className="split-pane" data-testid="split-session-pane" aria-label="双会话分屏对照">
      <header className="split-pane-header">
        <div className="split-pane-title-row">
          <div className="split-pane-title-group">
            <Icon name="branch" className="split-pane-icon" />
            <h3 className="split-pane-title" title={displayTitle}>{displayTitle}</h3>
            {branchBadge && <StatusPill size="sm" tone="info" mono>{branchBadge}</StatusPill>}
            {running && <StatusPill size="sm" tone="info" dot pulse>运行中</StatusPill>}
          </div>
          <div className="split-pane-actions">
            <ActionButton
              size="xs" variant="secondary" label="设为主视图" title="将此会话切换为主对话视图"
              disabled={!compareSessionId || compareSessionId === primarySessionId}
              onClick={() => onSwitchPrimary(compareSessionId)}
            />
            <IconActionButton
              size="xs" variant="ghost" label="刷新对照内容" title="刷新对照内容" icon={<Icon name="refresh" />}
              onClick={() => { void loadLineage(); if (mode === 'chat') setRevision(value => value + 1); else void loadDiff(); }}
            />
            <IconActionButton size="xs" variant="ghost" label="关闭分屏" title="关闭分屏对照" icon={<Icon name="close" />} onClick={onClose} />
          </div>
        </div>
        <div className="split-pane-picker-row">
          <label className="split-pane-picker-label" htmlFor="split-session-select">对照会话</label>
          <SelectField
            id="split-session-select"
            size="sm"
            wrapperClassName="split-pane-select-wrap"
            className="split-pane-select"
            value={compareSessionId}
            onChange={(event) => onChangeCompareSession(event.target.value)}
          >
            {!selectableSessions.some(item => item.id === compareSessionId) && <option value={compareSessionId}>{displayTitle}</option>}
            {selectableSessions.map((item) => (
              <option key={item.id} value={item.id}>
                {item.title || item.id}
              </option>
            ))}
          </SelectField>
        </div>
        {quickChips.length > 0 && (
          <div className="split-pane-chips" aria-label="分叉血缘快捷切换">
            {quickChips.map((chip) => (
              <ActionButton key={chip.id} size="xs" variant="ghost" className="split-pane-chip" label={`${chip.tag}：${chip.label}`} title={`切换到「${chip.label}」`} onClick={() => onChangeCompareSession(chip.id)}>
                <span className="split-pane-chip-tag">{chip.tag}</span>
                <span className="split-pane-chip-text">{chip.label}</span>
              </ActionButton>
            ))}
          </div>
        )}
      </header>

      {lineageNotice && (
        <div className="split-pane-lineage" data-testid="split-pane-lineage">
          <span className="split-pane-lineage-text">
            {lineageNotice.prefix}
            <strong className="split-pane-lineage-origin">{lineageNotice.originTitle}</strong>
            {lineageNotice.sequence > 0 && <span className="split-pane-mono"> · #{lineageNotice.sequence}</span>}
          </span>
          <div className="split-pane-lineage-actions">
            {lineageNotice.originId !== compareSessionId && selectableSessions.some(item => item.id === lineageNotice.originId) && (
              <ActionButton size="xs" variant="ghost" label="对照原对话" onClick={() => onChangeCompareSession(lineageNotice.originId)} />
            )}
            {selectableSessions.some(item => item.id === lineageNotice.originId) && (
              <ActionButton size="xs" variant="ghost" label="主视图打开" onClick={() => onSwitchPrimary(lineageNotice.originId)} />
            )}
          </div>
        </div>
      )}

      <div className="split-pane-tabs" role="tablist" aria-label="分屏对照模式">
        <div className="split-pane-tab-track">
          {MODE_TABS.map((tab) => {
            const selected = mode === tab.id;
            return (
              <ActionButton
                key={tab.id} size="xs" variant="ghost" role="tab" aria-selected={selected}
                className={`split-pane-tab${selected ? ' is-selected' : ''}`} label={tab.label}
                onClick={() => setMode(tab.id)}
              >
                <span>{tab.label}</span>
                {tab.id === 'diff' && compareData?.diffAvailable && <span className="split-pane-tab-badge">{diffTotals.count}</span>}
              </ActionButton>
            );
          })}
        </div>
      </div>

      <SubmissionNotice sessionId={compareSessionId} />
      {mode === 'chat' ? (
        <ChatCompareView
          scrollRef={chatScrollRef}
          workspace={compareWorkspace}
          onScroll={node => {
            followBottom.current = node.scrollHeight - node.clientHeight - node.scrollTop < 48;
          }}
          turns={turns} liveReply={liveReply} loading={chatLoading} error={chatError}
          running={running} draft={draft} sending={sending} composingRef={composingRef}
          onDraftChange={(value) => {
            setDraft(value);
            writeDraft(safeSessionStorage(), draftId, value);
          }}
          onSend={() => void handleSendReply()}
        />
      ) : (
        <WorktreeDiffView
          primarySessionId={primarySessionId} compareData={compareData} loading={diffLoading} error={diffError}
          diffTotals={diffTotals} expandedFiles={expandedFiles} allFilesExpanded={allFilesExpanded}
          onRetry={() => void loadDiff()} onToggleAll={toggleAllFiles}
          onToggleFile={(path) => setExpandedFiles((prev) => ({ ...prev, [path]: !prev[path] }))}
        />
      )}
    </aside>
  );
}

function ChatCompareView({
  scrollRef, workspace, onScroll, turns, liveReply, loading, error, running, draft, sending, composingRef, onDraftChange, onSend
}: {
  scrollRef: RefObject<HTMLDivElement | null>; workspace?: string; turns: TranscriptTurn[]; liveReply: string;
  onScroll: (node: HTMLDivElement) => void;
  loading: boolean; error: string; running: boolean; draft: string; sending: boolean;
  composingRef: RefObject<boolean>; onDraftChange: (value: string) => void; onSend: () => void;
}) {
  let body = null;
  if (loading && turns.length === 0) body = <EmptyState borderless title="正在加载对照会话…" />;
  else if (turns.length === 0 && !liveReply) {
    body = <EmptyState borderless title="该会话暂无消息" description="可以直接在下方输入框向此分叉会话发送指令，与主会话并行推进。" />;
  } else {
    body = (
      <>
        {turns.map((turn) => (
          <article key={turn.key} className={`split-pane-turn is-${turn.role}`}>
            <header className="split-pane-turn-head">
              <StatusPill size="sm" tone={turn.role === 'user' ? 'info' : 'neutral'}>{turn.role === 'user' ? '用户' : 'Pilot'}</StatusPill>
              <span className="split-pane-turn-meta">
                <span className="split-pane-mono">#{turn.sequence}</span>
                {formatTurnTime(turn.timestamp) && <span className="split-pane-mono">{formatTurnTime(turn.timestamp)}</span>}
              </span>
            </header>
            {turn.role === 'assistant'
              ? <div className="split-pane-turn-markdown"><MarkdownBody text={turn.text} workspace={workspace} /></div>
              : (
                <>
                  {turn.userBody && <p className="split-pane-turn-text">{turn.userBody}</p>}
                  {turn.attachmentNames?.map((name, index) => (
                    <span key={index} className="split-pane-attachment">
                      <Icon name="file" />{name}
                    </span>
                  ))}
                </>
              )}
          </article>
        ))}
        {liveReply && (
          <article className="split-pane-turn is-assistant is-streaming">
            <header className="split-pane-turn-head"><StatusPill size="sm" tone="info" dot pulse>生成中</StatusPill></header>
            <div className="split-pane-turn-markdown"><MarkdownBody text={liveReply} streaming workspace={workspace} /></div>
          </article>
        )}
      </>
    );
  }
  return (
    <section className="split-pane-chat" aria-label="对照会话消息流">
      {error && <p className="split-pane-alert" role="alert">{error}</p>}
      <div ref={scrollRef} className="split-pane-messages" onScroll={event => onScroll(event.currentTarget)}>{body}</div>
      <form className="split-pane-composer" onSubmit={(event) => { event.preventDefault(); if (!composingRef.current) onSend(); }}>
        <textarea
          className="split-pane-textarea" rows={2} placeholder="直接向此对照会话发消息（Enter 发送，Shift+Enter 换行）…"
          aria-label="向对照会话发送消息" value={draft} disabled={sending}
          onCompositionStart={() => { composingRef.current = true; }} onCompositionEnd={() => { composingRef.current = false; }}
          onChange={(event) => onDraftChange(event.target.value)}
          onKeyDown={(event) => {
            if (event.key !== 'Enter' || event.shiftKey || event.nativeEvent.isComposing || event.keyCode === 229 || composingRef.current) return;
            event.preventDefault();
            if (!event.repeat && !sending) onSend();
          }}
        />
        <div className="split-pane-composer-bar">
          <span className="split-pane-composer-hint">{running ? '该分支正在运行，新消息将自动排队' : '仅发送到当前对照会话'}</span>
          <ActionButton type="submit" size="xs" variant="primary" label="发送" loading={sending} loadingLabel="发送中" disabled={!draft.trim()} />
        </div>
      </form>
    </section>
  );
}

function WorktreeDiffView({
  primarySessionId, compareData, loading, error, diffTotals, expandedFiles, allFilesExpanded,
  onRetry, onToggleAll, onToggleFile
}: {
  primarySessionId: string | null; compareData: CompareResponse | null; loading: boolean; error: string;
  diffTotals: { count: number; additions: number; deletions: number };
  expandedFiles: Record<string, boolean>; allFilesExpanded: boolean;
  onRetry: () => void; onToggleAll: () => void; onToggleFile: (path: string) => void;
}) {
  if (!primarySessionId) return <section className="split-pane-diff" aria-label="双 Worktree 代码差异"><EmptyState borderless title="尚未选择主会话" description="先在左侧打开一条主会话，再与当前对照会话进行双 Worktree 代码对比。" /></section>;
  if (loading && !compareData) return <section className="split-pane-diff" aria-label="双 Worktree 代码差异"><EmptyState borderless title="正在计算双 Worktree 文件差异…" /></section>;
  if (!compareData) {
    return (
      <section className="split-pane-diff" aria-label="双 Worktree 代码差异">
        {error && <p className="split-pane-alert" role="alert">{error}</p>}
        <EmptyState borderless title="暂无差异数据" action={<ActionButton size="xs" variant="secondary" label="重新对比" onClick={onRetry} />} />
      </section>
    );
  }
  let filesBody = null;
  if (!compareData.diffAvailable) {
    filesBody = <EmptyState borderless title={compareData.sameWorkspace ? '当前共用同一工作区' : '暂不可进行跨目录差异对比'} description={compareData.diffNote} />;
  } else if (compareData.files.length === 0) {
    filesBody = <EmptyState borderless title="两个 Worktree 内容一致" description="未检测到存在差异的文本或源码文件。" />;
  } else {
    filesBody = (
      <div className="split-pane-diff-list">
        {compareData.files.map((file) => {
          const statusInfo = diffStatusMeta(file.status);
          return <DiffFileCard key={file.path} file={file} statusLabel={statusInfo.label} statusTone={statusInfo.tone} expanded={Boolean(expandedFiles[file.path])} onToggle={() => onToggleFile(file.path)} />;
        })}
      </div>
    );
  }
  return (
    <section className="split-pane-diff" aria-label="双 Worktree 代码差异">
      {error && <p className="split-pane-alert" role="alert">{error}</p>}
      <div className="split-pane-diff-summary">
        <div className="split-pane-diff-endpoints">
          <span className="split-pane-endpoint" title={compareData.left.workspace || ''}>
            <span className="split-pane-endpoint-tag">主</span>
            <span className="split-pane-endpoint-name">{compareData.left.title}</span>
            {compareData.left.worktreeBranch && <code className="split-pane-mono">{compareData.left.worktreeBranch}</code>}
          </span>
          <span className="split-pane-endpoint-arrow" aria-hidden="true">→</span>
          <span className="split-pane-endpoint" title={compareData.right.workspace || ''}>
            <span className="split-pane-endpoint-tag">对</span>
            <span className="split-pane-endpoint-name">{compareData.right.title}</span>
            {compareData.right.worktreeBranch && <code className="split-pane-mono">{compareData.right.worktreeBranch}</code>}
          </span>
        </div>
        <div className="split-pane-diff-stats">
          <div className="split-pane-stat-pills">
            {compareData.sharedForkOrigin && <StatusPill size="sm" tone="info">同源分叉</StatusPill>}
            {compareData.diffAvailable && (
              <>
                <span className="split-pane-stat-files">{diffTotals.count} 文件</span>
                <span className="split-pane-stat-add">+{diffTotals.additions}</span>
                <span className="split-pane-stat-del">−{diffTotals.deletions}</span>
              </>
            )}
          </div>
          {compareData.diffAvailable && diffTotals.count > 0 && (
            <ActionButton size="xs" variant="ghost" label={allFilesExpanded ? '全部折叠' : '全部展开'} onClick={onToggleAll} />
          )}
        </div>
        {compareData.diffNote && <p className="split-pane-diff-note">{compareData.diffNote}</p>}
      </div>
      {filesBody}
    </section>
  );
}

function DiffFileCard({
  file, statusLabel, statusTone, expanded, onToggle
}: {
  file: CompareFileDiff; statusLabel: string; statusTone: StatusPillTone; expanded: boolean; onToggle: () => void;
}) {
  const lines = useMemo(() => (expanded && file.patch ? file.patch.split('\n') : []), [expanded, file.patch]);
  const visibleLines = lines.slice(0, DIFF_LINE_PREVIEW_LIMIT);
  const omittedCount = Math.max(0, lines.length - visibleLines.length);
  return (
    <article className="split-pane-file-card">
      <div className="split-pane-file-head">
        <ActionButton size="xs" variant="ghost" className="split-pane-file-toggle" aria-expanded={expanded} label={`${expanded ? '折叠' : '展开'} ${file.path}`} onClick={onToggle}>
          <Icon name="chevron" className={`split-pane-file-chevron${expanded ? ' is-open' : ''}`} />
          <StatusPill size="sm" tone={statusTone}>{statusLabel}</StatusPill>
          <span className="split-pane-file-path" title={file.path}>{file.path}</span>
        </ActionButton>
        <span className="split-pane-file-counts">
          <span className="split-pane-stat-add">+{file.additions}</span>
          <span className="split-pane-stat-del">−{file.deletions}</span>
        </span>
      </div>
      {expanded && (
        <div className="split-pane-patch-body">
          {visibleLines.length === 0 ? <p className="split-pane-patch-empty">二进制文件或无可读文本差异</p> : (
            <pre className="split-pane-patch-pre">
              {visibleLines.map((line, index) => (
                <div key={`${file.path}-${index}`} className={`split-pane-patch-line is-${classifyPatchLine(line)}`}>{line || ' '}</div>
              ))}
            </pre>
          )}
          {omittedCount > 0 && <p className="split-pane-patch-empty">已省略其余 {omittedCount} 行差异</p>}
        </div>
      )}
    </article>
  );
}
