import { useEffect, useState } from 'react';
import { ideApi } from '../../lib/ide/ide-api.js';
import { useIdeStore } from '../../lib/ide/ide-store.js';
import { parseDebugSseEvent, type DebugConsoleEntry } from './ide-helpers.js';

type DebugSseStatus = 'idle' | 'connecting' | 'connected' | 'reconnecting' | 'closed';

interface PauseHint {
  path?: string;
  line?: number;
  frameId?: string | number;
  threadId?: string | number;
}

interface UseDebugEventStreamOptions {
  sessionId: string | null;
  activeDebugId: string | null;
  reconnectNonce: number;
  onPaused: (sid: string, debugId: string, hint: PauseHint) => Promise<void>;
  onOutput: (category: DebugConsoleEntry['category'], text: string) => void;
}

function normalizeStreamCategory(stream: string): DebugConsoleEntry['category'] {
  if (stream === 'stderr') return 'stderr';
  if (stream === 'console' || stream === 'logpoint') return 'console';
  return 'stdout';
}

const MAX_SSE_RECONNECTS = 5;
const SSE_EVENT_NAMES = [
  'paused',
  'stopped',
  'resumed',
  'continued',
  'output',
  'terminated',
  'exited',
  'state',
  'breakpoint',
  'breakpoint_verified'
] as const;

/** 订阅调试会话 SSE 事件流：支持命名事件与通用 message、退避重连、重连态校准与完整卸载清理。 */
export function useDebugEventStream({
  sessionId,
  activeDebugId,
  reconnectNonce,
  onPaused,
  onOutput
}: UseDebugEventStreamOptions): DebugSseStatus {
  const [sseStatus, setSseStatus] = useState<DebugSseStatus>('idle');

  useEffect(() => {
    if (!sessionId || !activeDebugId || typeof EventSource === 'undefined') {
      setSseStatus('idle');
      return;
    }

    let closed = false;
    let source: EventSource | null = null;
    let reconnectTimer: ReturnType<typeof setTimeout> | null = null;
    let attempts = 0;
    const seenOutputSeq = new Set<number>();

    const handleParsed = (eventName: string, rawData: string) => {
      if (closed) return;
      const parsed = parseDebugSseEvent(eventName, rawData);
      const ide = useIdeStore.getState();
      const currentSession = ide.debugSessions.find((item) => item.id === activeDebugId)
        ?? { id: activeDebugId, status: 'running' };

      if (parsed.kind === 'paused') {
        if (parsed.path && parsed.line) {
          ide.setPausedLocation({
            path: parsed.path,
            line: parsed.line,
            frameId: parsed.frameId ?? 0,
            threadId: parsed.threadId ?? 0
          });
        }
        ide.applyDebugSession({
          ...currentSession,
          status: 'paused',
          pausedPath: parsed.path ?? currentSession.pausedPath,
          pausedLine: parsed.line ?? currentSession.pausedLine,
          pausedFrameId: parsed.frameId ?? currentSession.pausedFrameId,
          threadId: parsed.threadId ?? currentSession.threadId
        });
        const suffix = parsed.path ? ` @ ${parsed.path}:${parsed.line}` : '';
        onOutput('system', `已暂停 (${parsed.reason || 'paused'})${suffix}`);
        void onPaused(sessionId, activeDebugId, {
          path: parsed.path,
          line: parsed.line,
          frameId: parsed.frameId,
          threadId: parsed.threadId
        });
        return;
      }

      if (parsed.kind === 'resumed') {
        ide.setPausedLocation(null);
        ide.applyDebugSession({
          ...currentSession,
          status: 'running',
          pausedPath: undefined,
          pausedLine: undefined
        });
        return;
      }

      if (parsed.kind === 'output') {
        if (parsed.text) onOutput(parsed.category ?? 'stdout', parsed.text);
        return;
      }

      if (parsed.kind === 'terminated') {
        ide.setPausedLocation(null);
        ide.setFrames([]);
        ide.applyDebugSession({
          ...currentSession,
          status: 'terminated',
          pausedPath: undefined,
          pausedLine: undefined
        });
        onOutput('system', parsed.text || '调试会话已结束');
        closed = true;
        source?.close();
        source = null;
        setSseStatus('closed');
        return;
      }

      if (parsed.kind === 'breakpoint' && parsed.path && parsed.line) {
        ide.updateBreakpoint(parsed.path, parsed.line, { verified: true });
        return;
      }

      if (parsed.kind === 'state' && parsed.sessionPatch) {
        ide.applyDebugSession({ ...currentSession, ...parsed.sessionPatch });
      }
    };

    const connect = () => {
      if (closed) return;
      setSseStatus(attempts === 0 ? 'connecting' : 'reconnecting');
      const es = new EventSource(ideApi.debugEventsUrl(sessionId, activeDebugId));
      source = es;

      es.onopen = () => {
        if (closed) return;
        attempts = 0;
        setSseStatus('connected');
        void ideApi.getDebugDetail(sessionId, activeDebugId)
          .then(({ session: fresh, recentOutput }) => {
            if (closed || !fresh.id) return;
            for (const entry of recentOutput) {
              if (entry.seq > 0 && seenOutputSeq.has(entry.seq)) continue;
              if (entry.seq > 0) seenOutputSeq.add(entry.seq);
              onOutput(normalizeStreamCategory(entry.stream), entry.text);
            }
            useIdeStore.getState().applyDebugSession(fresh);
            if (fresh.status === 'paused' || (fresh.pausedPath && fresh.pausedLine)) {
              void onPaused(sessionId, activeDebugId, {
                path: fresh.pausedPath,
                line: fresh.pausedLine,
                frameId: fresh.pausedFrameId,
                threadId: fresh.threadId
              });
            }
          })
          .catch((err) => { console.debug('[ide-debug-sync]', err); });
      };

      es.onmessage = (event) => handleParsed('message', String(event.data ?? ''));
      for (const name of SSE_EVENT_NAMES) {
        es.addEventListener(name, (event) => {
          const msg = event as MessageEvent;
          handleParsed(name, String(msg.data ?? ''));
        });
      }

      es.onerror = () => {
        if (closed) return;
        es.close();
        source = null;
        if (attempts >= MAX_SSE_RECONNECTS) {
          setSseStatus('closed');
          onOutput('stderr', '调试事件流连接已断开，可点击重连按钮恢复。');
          return;
        }
        attempts += 1;
        setSseStatus('reconnecting');
        const delay = Math.min(4000, 400 * (2 ** (attempts - 1)));
        reconnectTimer = setTimeout(connect, delay);
      };
    };

    connect();
    return () => {
      closed = true;
      if (reconnectTimer) clearTimeout(reconnectTimer);
      source?.close();
    };
  }, [sessionId, activeDebugId, reconnectNonce, onPaused, onOutput]);

  return sseStatus;
}
