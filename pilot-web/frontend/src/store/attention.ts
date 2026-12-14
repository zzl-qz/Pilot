import type { StoreState } from '../types/store.js';
import type { EventEnvelope } from '../types/events.js';
import type { PendingQuestion } from '../types/thread.js';
import type { GlobalPendingApproval, GlobalPendingQuestion, RunAttentionPayload } from '../types/api.js';
import { resolveTheme } from '../lib/theme.js';
import { classifyApprovalRisk, faviconHref, isWindowBackgrounded, tabTitleWithCount } from '../lib/attention.js';
import {
  buildApprovalFloatingAlert,
  buildQuestionFloatingAlert,
  buildRunFloatingAlert,
  dispatchAttentionAlert,
} from '../lib/alert-dispatcher.js';
import { parseAsk } from '../lib/tool-meta.js';
import { dismissDesktopAlert, setDesktopWindowAttention } from './shared.js';

export function computeUrgentCount(state: StoreState): number {
  const ids = new Set<string>();
  for (const id of Object.keys(state.pendingApprovals || {})) ids.add(`a:${id}`);
  for (const id of Object.keys(state.pendingQuestions || {})) ids.add(`q:${id}`);
  for (const item of state.globalPendingApprovals || []) ids.add(`a:${item.callId}`);
  for (const item of state.globalPendingQuestions || []) ids.add(`q:${item.callId}`);
  return ids.size;
}

export function resolvedThemeFor(state: StoreState): 'light' | 'dark' {
  return resolveTheme(state.ui.themeMode) === 'dark' ? 'dark' : 'light';
}

export function syncTabSignal(state: StoreState, kind: string, title: string): number {
  const urgentCount = computeUrgentCount(state);
  const effectiveKind = urgentCount > 0 ? 'attention' : kind;
  document.title = tabTitleWithCount(title || state.sessionTitle || '新任务', effectiveKind, urgentCount);
  const link = document.querySelector<HTMLLinkElement>('link[rel="icon"]');
  if (link) { link.href = faviconHref(effectiveKind); }
  return urgentCount;
}

type AlertPayload = Omit<
  Parameters<typeof dispatchAttentionAlert>[0],
  'prefs' | 'backgrounded' | 'notifyEnabled' | 'theme' | 'urgentCount' | 'desktop' | 'onSelectSession' | 'focusWindow'
>;

export function createAttentionHandlers(getState: () => StoreState) {
  function alertEnv(state: StoreState) {
    const desktop = globalThis.window?.pilotDesktop;
    const backgrounded = isWindowBackgrounded(globalThis.document, state.desktopFocused);
    const theme = resolvedThemeFor(state);
    const onSelectSession = (targetSessionId: string) => {
      if (targetSessionId && getState().sessionId !== targetSessionId) {
        void getState().activate(targetSessionId);
      }
    };
    const focusWindow = () => {
      void desktop?.focusMainWindow?.()?.catch?.((error) => {
        console.debug('[attention] 聚焦桌面主窗口失败:', error);
      });
      try {
        globalThis.window?.focus?.();
      } catch (error) {
        console.debug('[attention] 浏览器标签聚焦受策略限制:', error);
      }
    };
    return { desktop, backgrounded, theme, onSelectSession, focusWindow };
  }

  function createAlertSender(state: StoreState, urgentCount: number) {
    const env = alertEnv(state);
    const dispatchAlert = (payload: AlertPayload) => {
      void dispatchAttentionAlert({
        ...payload,
        prefs: state.alertPrefs,
        backgrounded: env.backgrounded,
        notifyEnabled: state.notifyEnabled,
        theme: env.theme,
        urgentCount,
        desktop: env.desktop,
        onSelectSession: env.onSelectSession,
        focusWindow: env.focusWindow,
      });
    };
    return { ...env, dispatchAlert };
  }

  function handleRunAttention(payload: RunAttentionPayload) {
    const state = getState();
    let kind: 'error' | 'done' | 'attention' = 'attention';
    if (payload.kind === 'error') kind = 'error';
    else if (payload.kind === 'done') kind = 'done';
    const sid = String(payload.sessionId || '');
    const title = payload.title || (sid === state.sessionId ? state.sessionTitle : '') || '对话';
    const urgentCount = computeUrgentCount(state);
    const { backgrounded, theme, dispatchAlert } = createAlertSender(state, urgentCount);
    const floatingAlert = kind === 'done' || kind === 'error'
      ? buildRunFloatingAlert(kind, sid, title, payload.summary || '', theme)
      : null;
    dispatchAlert({
      eventKey: `run:${payload.runId || sid || 'global'}:${kind}`,
      kind,
      sessionId: sid,
      title,
      body: payload.summary || ({ done: '本轮任务已完成', error: '本轮运行失败', attention: '需要你确认' }[kind]),
      floatingAlert,
    });
    if (sid && sid !== state.sessionId) {
      if (kind === 'done' && !backgrounded) {
        state.showNotice(`「${title}」已完成`, {
          label: '查看结果',
          onAction: () => { void getState().activate(sid); },
        });
      }
      void state.loadSessions();
    }
  }

  function applyAttention(
    kind: string,
    title: string,
    applied: EventEnvelope[] = [],
    beforeQuestions: Record<string, PendingQuestion> = {},
  ) {
    const state = getState();
    const urgentCount = syncTabSignal(state, kind, title);
    const { theme, dispatchAlert } = createAlertSender(state, urgentCount);

    let dispatchedFromEvents = false;
    for (const item of applied) {
      if (item.type === 'approval.resolved' && item.payload?.callId) {
        dismissDesktopAlert(`approval:${item.payload.callId}`);
      } else if (item.type === 'tool.completed' && item.payload?.callId && beforeQuestions[item.payload.callId]) {
        dismissDesktopAlert(`question:${item.payload.callId}`);
      } else if (item.type === 'approval.required' && item.payload?.callId) {
        dispatchedFromEvents = true;
        const callId = item.payload.callId;
        const entry = state.pendingApprovals[callId];
        const toolName = String(item.payload.name || entry?.name || '');
        const argsSummary = String(item.payload.argsSummary || entry?.args || '');
        const structuredArgs = (item.payload.args || entry?.structuredArgs || null) as Record<string, unknown> | null;
        const risk = classifyApprovalRisk(toolName, argsSummary, structuredArgs);
        const floating: GlobalPendingApproval = {
          callId,
          sessionId: item.sessionId || state.sessionId || '',
          sessionTitle: title || state.sessionTitle || '对话',
          toolName,
          argsSummary,
          structuredArgs,
          requestedAt: new Date(entry?.requestedAt || Date.now()).toISOString(),
          expiresAt: entry?.expiresAt ? new Date(entry.expiresAt).toISOString() : null,
        };
        dispatchAlert({
          eventKey: `approval:${callId}`,
          kind: 'approval',
          sessionId: floating.sessionId,
          title: `${floating.sessionTitle} · 等待批准`,
          body: risk.summary || argsSummary || toolName,
          floatingAlert: buildApprovalFloatingAlert(floating, theme),
        });
      } else if (item.type === 'tool.started' && item.payload?.name === 'ask_user' && item.payload?.callId) {
        dispatchedFromEvents = true;
        const callId = item.payload.callId;
        const entry = state.pendingQuestions?.[callId];
        const ask = parseAsk(item.payload.summary);
        if (entry || ask) {
          const floating: GlobalPendingQuestion = {
            callId,
            sessionId: item.sessionId || state.sessionId || '',
            sessionTitle: title || state.sessionTitle || '对话',
            question: entry?.question || ask?.question || '请做出选择',
            options: entry?.options || ask?.options || [],
            requestedAt: new Date(entry?.requestedAt || Date.now()).toISOString(),
            expiresAt: entry?.expiresAt ? new Date(entry.expiresAt).toISOString() : null,
          };
          dispatchAlert({
            eventKey: `question:${callId}`,
            kind: 'question',
            sessionId: floating.sessionId,
            title: `${floating.sessionTitle} · 需要选择`,
            body: floating.question,
            floatingAlert: buildQuestionFloatingAlert(floating, theme),
          });
        }
      }
    }

    if (kind === 'done' || kind === 'error') {
      const runEnd = applied.find((item) => item.type === 'run.completed' || item.type === 'run.failed' || item.type === 'run.ended');
      const latestResult = [...state.thread.rows].reverse().find((row) => row.type === 'result');
      const sid = runEnd?.sessionId || state.sessionId || '';
      const sessionName = title || state.sessionTitle || '对话';
      const summary = (latestResult?.type === 'result' ? latestResult.detail || latestResult.title : '')
        || (kind === 'done' ? '本轮任务已完成' : '本轮运行失败');
      dispatchAlert({
        eventKey: `run:${runEnd?.runId || sid || 'active'}:${kind}`,
        kind,
        sessionId: sid,
        title: sessionName,
        body: summary,
        floatingAlert: buildRunFloatingAlert(kind, sid, sessionName, summary, theme),
      });
    } else if (kind === 'attention' && !dispatchedFromEvents) {
      const sid = state.sessionId || 'active';
      dispatchAlert({
        eventKey: `attention:${sid}:${title || ''}`,
        kind: 'attention',
        sessionId: state.sessionId || '',
        title: title || '新任务',
        body: '任务需要确认',
      });
    } else if ((kind === 'idle' || kind === 'running') && urgentCount === 0 && state.alertPrefs.taskbarAttention) {
      setDesktopWindowAttention({ urgentCount: 0, kind, bounce: false });
    }
  }

  return { createAlertSender, handleRunAttention, applyAttention };
}
