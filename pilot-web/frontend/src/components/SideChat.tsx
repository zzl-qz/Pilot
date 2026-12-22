import type { SideTranscript } from '../types/content.js';
import type { EventEnvelope } from '../types/events.js';
import { errorInfo } from '../lib/errors.js';
import { isRunEnd, RUN_END_EVENTS } from '../lib/events.js';
import React, { useCallback, useEffect, useRef, useState } from 'react';
import { useStore } from '../store.js';
import { api } from '../api.js';
import { submissions } from '../lib/submissions.js';
import { SubmissionNotice } from './SubmissionNotice.jsx';
import { Icon } from './Icon.jsx';
import { ActionButton } from './ui/ActionButton.js';
import { EmptyState } from './ui/EmptyState.js';
import { IconActionButton } from './ui/IconActionButton.js';
import { PanelHeader } from './ui/PanelHeader.js';
import {
  lastEventSequence, quoteMarkdown, reduceSideChat, sideChatsFor, simplifyTranscript
} from '../lib/side-chat.js';
import './side-chat.css';
import { MarkdownBody } from './MarkdownBody.jsx';
export { SelectionQuote } from './SelectionQuote.jsx';

/**
 * 侧边对话：从当前任务分叉出来的临时对话（对齐 Codex 的 /side）。
 *
 * <p>打开这一页就等于开一条侧边对话，不用先点「新建」；
 * 切到别的任务时这里只显示属于那条任务的侧边对话，关掉即丢弃。
 */
export function SideChatPanel({ active = true }: { active?: boolean } = {}) {
  const sideChats = useStore((state) => state.sideChats);
  const sessionId = useStore((state) => state.sessionId);
  const workspace = useStore((state) => state.workspace);
  const parentTitle = useStore((state) => state.sessionTitle);
  const [creating, setCreating] = useState(false);
  const openedFor = useRef('');

  const { items, activeId } = sideChatsFor(sideChats, { sessionId, workspace });

  const create = useCallback(async ({ force = false } = {}) => {
    setCreating(true);
    try {
      return await useStore.getState().createSideChat({ force });
    } finally {
      setCreating(false);
    }
  }, []);

  /*
   * 进这一页就现开一条：Codex 的 /side 是「问一句」，不该先让用户点新建。
   * 只在这一页刚打开时尝试一次——用户手动关掉后留在空态，反复重建会很吵。
   */
  useEffect(() => {
    if (!active) return;
    const owner = JSON.stringify([sessionId, workspace]);
    if (openedFor.current === owner || !sessionId) return;
    openedFor.current = owner;
    if (!items.length) void create();
  }, [active, sessionId, workspace, items.length, create]);

  return (
    <div id="panel-side-chat" className="panel side-chat-panel">
      <PanelHeader
        compact
        headingAs="div"
        className="side-chat-scope"
        title={
          <span className="side-chat-scope-text" title={workspace || ''}>
            {sessionId ? `从「${parentTitle || '当前任务'}」分叉` : '还没有可以分叉的任务'}
          </span>
        }
        actions={
          <>
            <ActionButton
              size="xs"
              variant="secondary"
              className="side-chat-new"
              label="＋ 新开"
              title="在当前任务旁再开一条侧边对话"
              disabled={creating || !sessionId}
              onClick={() => void create({ force: true })}
            />
            <IconActionButton
              size="xs"
              variant="ghost"
              className="side-chat-discard"
              title="丢弃侧边对话"
              label="丢弃侧边对话"
              aria-label="丢弃侧边对话"
              icon={<Icon name="trash" />}
              disabled={!activeId}
              onClick={() => activeId && useStore.getState().closeSideChat(activeId)}
            />
          </>
        }
      />
      {items.length > 1 && (
        <div className="side-chat-tabs" role="tablist" aria-label="侧边对话">
          {items.map((item) => (
            <div key={item.id} className={`side-chat-tab${item.id === activeId ? ' is-on' : ''}`} role="presentation">
              <ActionButton
                size="xs"
                variant="ghost"
                role="tab"
                aria-selected={item.id === activeId}
                className="side-chat-select"
                label={item.title || '侧边对话'}
                title={item.workspace ? `${item.title}\n${item.workspace}` : item.title}
                onClick={() => useStore.getState().selectSideChat(item.id)}
              />
              <IconActionButton
                size="xs"
                variant="ghost"
                className="side-chat-close"
                label={`关闭 ${item.title}`}
                title="丢弃这条侧边对话"
                icon={<Icon name="close" />}
                onClick={() => useStore.getState().closeSideChat(item.id)}
              />
            </div>
          ))}
        </div>
      )}
      <div className="side-chat-content">
        {activeId
          ? <SimpleSideChat key={activeId} sessionId={activeId} />
          : (
            <div className="side-chat-empty">
              <EmptyState
                borderless
                title={sessionId ? '尚未开启侧边对话' : '请先开始主任务'}
                description={sessionId
                  ? '这条任务还没有侧边对话。可以在这里问一句，主线照常跑。'
                  : '先发一条消息开始任务，再开侧边对话。'}
                action={sessionId ? (
                  <ActionButton size="sm" variant="secondary" disabled={creating} label={creating ? '正在打开…' : '开一条侧边对话'} onClick={() => void create()} />
                ) : undefined}
              />
            </div>
          )}
      </div>
    </div>
  );
}

function SimpleSideChat({ sessionId }: { sessionId: string }) {
  const quote = useStore((state) => state.sideQuote);
  const [thread, setThread] = useState<SideTranscript>({ messages: [], live: '' });
  const draft = useStore((state) => state.sideDrafts?.[sessionId] || '');
  const setDraft = useCallback((value: string | ((current: string) => string)) => useStore.getState().setSideDraft(sessionId, value), [sessionId]);
  const alive = useRef(true);
  const pending = useRef(false);
  useEffect(() => { alive.current = true; return () => { alive.current = false; }; }, []);
  const [sending, setSending] = useState(false);
  const [busy, setBusy] = useState(false);
  const [loading, setLoading] = useState(true);
  const runRef = useRef('');
  const stopRequested = useRef(false);
  const stopping = useRef(false);
  const [error, setError] = useState('');
  const listRef = useRef<HTMLDivElement>(null);
  const stickRef = useRef(true);

  useEffect(() => {
    let cancelled = false;
    let source: EventSource | null = null;
    setThread({ messages: [], live: '' });
    setError('');
    stickRef.current = true;
    Promise.all([api.history(sessionId, { limit: 80 }), api.activeRun(sessionId)]).then(([data, active]) => {
      if (cancelled) return;
      const events = data?.events || [];
      let sequence = lastEventSequence(events);
      let eventEpoch = 0;
      runRef.current = active?.runId || '';
      setBusy(!!runRef.current);
      setLoading(false);
      setThread({ messages: simplifyTranscript(events), live: '' });
      source = new EventSource(`/api/sessions/${encodeURIComponent(sessionId)}/events?after=${lastEventSequence(events)}`);
      const onEvent = (message: MessageEvent<string>) => {
        let event: EventEnvelope;
        try {
          event = JSON.parse(message.data) as EventEnvelope;
        } catch {
          return;
        }
        if (cancelled || event.sessionId !== sessionId) return;
        const ephemeral = event.type === 'assistant.block.preview';
        if (!ephemeral && event.sequence && event.sequence <= sequence) return;
        if (!ephemeral) sequence = Math.max(sequence, Number(event.sequence) || 0);
        setThread((current) => reduceSideChat(current, event));
        if (event.type === 'run.started') {
          eventEpoch += 1;
          setBusy(true);
          runRef.current = event.runId || '';
          if (stopRequested.current) void stop();
        }
        if (isRunEnd(event.type)) {
          eventEpoch += 1;
          setBusy(false);
          runRef.current = '';
          if (event.type === 'run.failed') setError(event.payload?.message || event.payload?.reason || '侧边任务失败，请重试。');
        }
      };
      for (const type of ['user.message', 'run.started', 'assistant.block', 'assistant.block.preview', ...RUN_END_EVENTS]) {
        source.addEventListener(type, onEvent);
      }
      let disconnected = false;
      const reconcileRun = async (preserveDisconnectNotice: boolean) => {
        const epochAtStart = eventEpoch;
        try {
          const activeRun = await api.activeRun(sessionId);
          if (cancelled || eventEpoch !== epochAtStart) return;
          if (activeRun?.runId) { runRef.current = activeRun.runId; setBusy(true); return; }
          runRef.current = '';
          setBusy(false);
          setThread((current) => ({ ...current, live: '' }));
          const latest = await api.history(sessionId, { limit: 80 });
          if (cancelled || eventEpoch !== epochAtStart || runRef.current) return;
          const latestEvents = latest?.events || [];
          sequence = Math.max(sequence, lastEventSequence(latestEvents));
          setThread({ messages: simplifyTranscript(latestEvents), live: '' });
        } catch (failure) {
          if (!cancelled && eventEpoch === epochAtStart && !preserveDisconnectNotice) {
            setError(errorInfo(failure).message || '核对侧边任务状态失败，连接恢复后会重试。');
          }
        }
      };
      source.onerror = () => {
        if (!cancelled) {
          disconnected = true;
          setError('侧边对话连接中断，正在重连…');
          void reconcileRun(true);
        }
      };
      source.onopen = () => {
        if (!cancelled) {
          setError((current) => current === '侧边对话连接中断，正在重连…' ? '' : current);
          if (disconnected) {
            disconnected = false;
            void reconcileRun(false);
          }
        }
      };
    }).catch((failure) => {
      if (!cancelled) {
        setLoading(false);
        const info = errorInfo(failure);
        setError(info.status === 404
          ? '这条侧边对话已经不在了（原来的任务被删除或清理过）。点上方「＋ 新开」重建一条。'
          : info.message || '读不到这条侧边对话，可以点上方「＋ 新开」重试。');
      }
    });
    return () => {
      cancelled = true;
      source?.close();
    };
  }, [sessionId]);

  useEffect(() => {
    if (!quote || quote.id !== sessionId) return;
    const taken = useStore.getState().takeSideQuote(sessionId);
    if (!taken) return;
    const quoted = quote?.quote !== false;
    const block = quoted ? quoteMarkdown(taken) : String(taken).trim();
    if (!block) return;
    setDraft((current) => {
      if (!current.trim()) return block;
      return quoted ? `${current.replace(/\s+$/, '')}\n\n${block}\n\n` : `${current.replace(/\s+$/, '')}\n${block}`;
    });
  }, [quote, sessionId, setDraft]);

  useEffect(() => {
    const node = listRef.current;
    if (node && stickRef.current) node.scrollTop = node.scrollHeight;
  }, [thread]);

  async function send(event: React.FormEvent) {
    event.preventDefault();
    const text = draft.trim();
    if (!text || pending.current || busy || loading) return;
    pending.current = true;
    runRef.current = '';
    stopRequested.current = false;
    setSending(true);
    setError('');
    setDraft('');
    setBusy(true);
    try {
      const result = await submissions.submit(sessionId, { content: text, attachments: [], imagePositions: [] }, () => alive.current);
      if (result.state !== 'accepted') throw Error(result.message || '发送已取消');
      if (alive.current) {
        runRef.current = result.response?.runId || runRef.current;
        if (stopRequested.current) await stop();
      }
    } catch (failure) {
      setDraft((current) => current ? `${text}\n\n${current}` : text);
      if (alive.current) { setError(errorInfo(failure).message || '发送失败'); setBusy(false); }
    } finally {
      pending.current = false;
      if (alive.current) setSending(false);
    }
  }

  async function stop() {
    stopRequested.current = true;
    if (!runRef.current || stopping.current) return;
    stopping.current = true;
    stopRequested.current = false;
    try { await api.cancelRun(runRef.current); }
    catch (failure) { if (alive.current) setError(errorInfo(failure).message || '停止失败，请重试。'); }
    finally { stopping.current = false; }
  }

  const rows = visibleSideMessages(thread);

  return (
    <div className="side-chat-simple">
      <div
        className="side-chat-log"
        ref={listRef}
        onScroll={(event) => {
          const node = event.currentTarget;
          stickRef.current = node.scrollHeight - node.scrollTop - node.clientHeight < 48;
        }}
      >
        {rows.map((item, index) => (
          item.role === 'user'
            ? <p key={`${item.role}-${index}`} className="side-chat-line is-user">{item.text}</p>
            : (
              <div key={`${item.role}-${index}`} className="side-chat-line is-assistant">
                <div className="bubble"><MarkdownBody text={item.text} /></div>
                {/* 侧边对话关掉即丢：值得留下的那句要能捞进想法，否则只能靠人再抄一遍。 */}
                {item.text?.trim() && (
                  <ActionButton
                    size="xs"
                    variant="ghost"
                    className="side-chat-keep"
                    label="存为想法"
                    onClick={() => {
                      useStore.getState().setUi({ ideasOpen: true, ideaSeed: { text: item.text } });
                    }}
                  />
                )}
              </div>
            )
        ))}
        {!rows.length && (
          <p className="side-chat-hint">
            直接问。它继承了当前任务的上下文，这里不显示主线的工具记录，也不会打断主任务。
          </p>
        )}
      </div>
      {error && <p className="side-chat-error" role="alert">{error}</p>}
      <SubmissionNotice sessionId={sessionId} />
      <form className="side-chat-compose" onSubmit={send}>
        <textarea
          rows={2}
          placeholder="问一句，Enter 发送"
          value={draft}
          aria-label="侧边对话输入"
          onChange={(event) => setDraft(event.target.value)}
          onKeyDown={(event) => {
            if (event.key === 'Enter' && !event.shiftKey && !event.nativeEvent.isComposing && event.keyCode !== 229) {
              event.preventDefault();
              if (!busy) event.currentTarget.form?.requestSubmit();
            }
          }}
        />
        {busy
          ? (
            <IconActionButton
              size="sm"
              variant="danger"
              className="side-chat-stop"
              label="停止"
              title="停止"
              icon={<span className="side-chat-stop-mark" aria-hidden="true" />}
              onClick={() => void stop()}
            />
          )
          : (
            <IconActionButton
              type="submit"
              size="sm"
              variant="primary"
              className="side-chat-send"
              label="发送"
              title="发送"
              disabled={loading || sending || !draft.trim()}
              icon={
                <svg width="14" height="14" viewBox="0 0 16 16" aria-hidden="true">
                  <path d="M8 12.5V3.5M4.8 6.4 8 3.2l3.2 3.2" fill="none" stroke="currentColor" strokeWidth="1.6" strokeLinecap="round" strokeLinejoin="round" />
                </svg>
              }
            />
          )}
      </form>
    </div>
  );
}

/** 流式预览接在最后一条回复后面，避免和已落库的正文分成两段。 */
function visibleSideMessages(thread: SideTranscript) {
  const messages = (thread.messages || []).slice();
  const live = thread.live || '';
  if (!live) return messages;
  const last = messages[messages.length - 1];
  if (last?.role === 'assistant') {
    messages[messages.length - 1] = { role: 'assistant', text: `${last.text}${live}` };
    return messages;
  }
  messages.push({ role: 'assistant', text: live });
  return messages;
}
