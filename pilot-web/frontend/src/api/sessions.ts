import type {
  ApiResults,
  InputMessage,
  SessionSnapshotPayload,
  SubmissionResult,
  Update,
  WorkbenchSnapshotPayload,
} from "../types/api.js";
import type * as S from "../types/server.js";
import { apiFetch, apiJson, jsonBody, sessionBase } from "./client.js";

export const sessionsApi = {
  health: () => apiFetch('/api/health'),
  workbenchBootstrap: () => apiJson<WorkbenchSnapshotPayload>('/api/workbench/snapshot'),
  openBrowserWindow: () =>
    apiJson<ApiResults['openBrowserWindow']>(
      '/api/desktop/browser-window',
      { method: 'POST' },
      70000,
    ),
  sessions: () => apiJson<ApiResults['sessions']>('/api/sessions'),
  session: (id: string) => apiJson<ApiResults['session']>(sessionBase(id)),
  sessionSnapshot: (id: string) => apiJson<SessionSnapshotPayload>(`${sessionBase(id)}/snapshot`),
  createSession: (body: {
    title?: string;
    workspace?: string;
    projectId?: string;
    replaceBlank?: boolean;
  }) => apiJson<ApiResults['createSession']>('/api/sessions', jsonBody('POST', body || {})),
  /** 从当前对话分叉一条临时侧边对话（对齐 Codex 的 /side）。 */ createSideChat: (id: string) =>
    apiJson<ApiResults['createSideChat']>(`${sessionBase(id)}/side`, { method: 'POST' }),
  renameSession: (id: string, title: string) =>
    apiJson<ApiResults['renameSession']>(sessionBase(id), jsonBody('PATCH', { title })),
  diagnosticsEnvironment: () =>
    apiJson<ApiResults['diagnosticsEnvironment']>('/api/diagnostics/environment'),
  sessionPreferences: (
    id: string,
    body: {
      pinned?: boolean;
      unread?: boolean;
    },
  ) =>
    apiJson<ApiResults['sessionPreferences']>(
      `${sessionBase(id)}/preferences`,
      jsonBody('PATCH', body),
    ),
  sessionSandboxMode: (id: string) =>
    apiJson<ApiResults['sessionSandboxMode']>(`${sessionBase(id)}/sandbox-mode`),
  saveSessionSandboxMode: (id: string, mode: string | null) =>
    apiJson<ApiResults['saveSessionSandboxMode']>(
      `${sessionBase(id)}/sandbox-mode`,
      jsonBody('PUT', { mode }),
    ),
  sessionPermissionMode: (id: string) =>
    apiJson<ApiResults['sessionPermissionMode']>(`${sessionBase(id)}/permission-mode`),
  saveSessionPermissionMode: (id: string, mode: string | null) =>
    apiJson<ApiResults['saveSessionPermissionMode']>(
      `${sessionBase(id)}/permission-mode`,
      jsonBody('PUT', { mode }),
    ),
  archiveSession: (id: string, archived: boolean = true) =>
    apiJson<ApiResults['archiveSession']>(
      `${sessionBase(id)}/archive`,
      jsonBody('PATCH', { archived }),
    ),
  switchWorkspace: (id: string, workspace: string) =>
    apiJson<ApiResults['switchWorkspace']>(
      `${sessionBase(id)}/workspace`,
      jsonBody('PATCH', { workspace }),
    ),
  submissionToken: () =>
    apiJson<{ requestId: string }>('/api/submissions/token', { cache: 'no-store' }),
  submissionResult: (requestId: string) =>
    apiJson<SubmissionResult>('/api/submissions/result', {
      headers: { 'X-Pilot-Request-Id': requestId },
      cache: 'no-store',
    }),
  acknowledgeSubmission: (requestId: string) =>
    apiJson('/api/submissions/ack', jsonBody('POST', { requestId })),
  sendMessage: (id: string, body: InputMessage, requestId: string) =>
    apiJson<S.SessionControllerMessageResponse>(
      `${sessionBase(id)}/messages`,
      jsonBody('POST', body, { 'X-Pilot-Request-Id': requestId }),
      120000,
    ),
  resend: (
    id: string,
    body: {
      sequence: number;
      content: string;
      rollbackCode?: boolean;
      attachments?: import('../types/api.js').InputMessage['attachments'];
      imagePositions?: number[];
      mode?: import('../types/api.js').ExecutionMode;
      skill?: string;
      reasoningEffort?: string;
      boost?: boolean;
    },
    requestId: string,
  ) =>
    apiJson<ApiResults['resend']>(
      `${sessionBase(id)}/resend`,
      jsonBody('POST', body, { 'X-Pilot-Request-Id': requestId }),
    ),
  steer: (
    id: string,
    body: {
      content: string;
      runId?: string | null;
    },
    requestId: string,
  ) =>
    apiJson<ApiResults['steer']>(
      `${sessionBase(id)}/steer`,
      jsonBody('POST', body, { 'X-Pilot-Request-Id': requestId }),
    ),
  continueRun: (id: string, requestId: string) =>
    apiJson<ApiResults['continueRun']>(`${sessionBase(id)}/continue`, {
      method: 'POST',
      headers: { 'X-Pilot-Request-Id': requestId },
    }),
  pauseRun: (runId: string) =>
    apiJson<ApiResults['pauseRun']>(`/api/runs/${encodeURIComponent(runId)}/pause`, {
      method: 'POST',
    }),
  cancelRun: (runId: string) =>
    apiJson<ApiResults['cancelRun']>(`/api/runs/${encodeURIComponent(runId)}/cancel`, {
      method: 'POST',
    }),
  activeRun: (id: string) => apiJson<ApiResults['activeRun']>(`${sessionBase(id)}/runs/active`),
  approval: (
    callId: string,
    approved: boolean,
    reason?: string,
    trustScope?: 'once' | 'session_domain' | 'always_domain' | 'always_hook',
  ) => {
    const payload: {
      approved: boolean;
      reason?: string;
      trustScope?: 'once' | 'session_domain' | 'always_domain' | 'always_hook';
    } = { approved };
    if (reason && reason.trim()) payload.reason = reason.trim();
    if (trustScope) payload.trustScope = trustScope;
    return apiJson<ApiResults['approval']>(
      `/api/approvals/${encodeURIComponent(callId)}`,
      jsonBody('POST', payload),
    );
  },
  answerQuestion: (id: string, callId: string, choice: string) =>
    apiJson<ApiResults['answerQuestion']>(
      `${sessionBase(id)}/questions/${encodeURIComponent(callId)}`,
      jsonBody('POST', { choice }),
    ),
  pendingInteractions: () =>
    apiJson<ApiResults['pendingInteractions']>('/api/interactions/pending'),
  history: (
    id: string,
    {
      limit,
      before,
      after,
      around,
      compactTools,
      alignTurns,
      minTurns,
      includeRunChanges,
    }: {
      limit?: number;
      before?: number;
      after?: number;
      around?: number;
      compactTools?: boolean;
      alignTurns?: boolean;
      minTurns?: number;
      includeRunChanges?: boolean;
    } = {},
  ) => {
    const params = new URLSearchParams();
    if (limit) params.set('limit', String(limit));
    if (before != null) params.set('before', String(before));
    if (after != null) params.set('after', String(after));
    if (around != null) params.set('around', String(around));
    if (compactTools) params.set('compactTools', 'true');
    if (alignTurns) params.set('alignTurns', 'true');
    if (minTurns && minTurns > 0) params.set('minTurns', String(minTurns));
    if (includeRunChanges) params.set('includeRunChanges', 'true');
    return apiJson<ApiResults['history']>(`${sessionBase(id)}/history?${params}`);
  },
  event: (id: string, sequence: number, revision: number) =>
    apiJson<{
      event: import('../types/events.js').EventEnvelope;
      historyRevision: number;
    }>(`${sessionBase(id)}/events/${sequence}?revision=${revision}`),
  checkpoints: (id: string, sequence: number) =>
    apiJson<ApiResults['checkpoints']>(`${sessionBase(id)}/checkpoints?sequence=${sequence}`), // 回退必须带 mode（code / conversation / both），分支带上 revision 做乐观锁
  restoreCheckpoint: (
    id: string,
    body: {
      sequence: number;
      mode: string;
      revision?: number;
      operationId?: string;
      force?: boolean;
    },
  ) =>
    apiJson<ApiResults['restoreCheckpoint']>(
      `${sessionBase(id)}/checkpoints/restore`,
      jsonBody('POST', body || {}),
    ),
  undoRestoreCheckpoint: (
    id: string,
    body?: {
      token?: string;
      force?: boolean;
      operationId?: string;
    },
  ) =>
    apiJson<ApiResults['undoRestoreCheckpoint']>(
      `${sessionBase(id)}/checkpoints/undo-restore`,
      jsonBody('POST', body || {}),
    ),
  forkCheckpoint: (
    id: string,
    body: {
      sequence: number;
      revision?: number;
    },
  ) =>
    apiJson<ApiResults['forkCheckpoint']>(
      `${sessionBase(id)}/checkpoints/fork`,
      jsonBody('POST', body || {}),
    ),
  summarizeCheckpoint: (
    id: string,
    body: {
      sequence: number;
      revision?: number;
      focus?: string;
    },
  ) =>
    apiJson<ApiResults['summarizeCheckpoint']>(
      `${sessionBase(id)}/checkpoints/summarize`,
      jsonBody('POST', body || {}),
    ),
  nextStepSuggestion: (
    id: string,
    options: {
      force?: boolean;
      signal?: AbortSignal;
    } = {},
  ) =>
    apiJson<ApiResults['nextStepSuggestion']>(`${sessionBase(id)}/next-step-suggestion`, {
      ...jsonBody('POST', { force: Boolean(options.force) }),
      signal: options.signal,
    }),
  task: (id: string) => apiJson<ApiResults['task']>(`${sessionBase(id)}/task`),
  saveTask: (id: string, body: Update<S.TaskControlServiceRequirements>) =>
    apiJson<ApiResults['saveTask']>(`${sessionBase(id)}/task`, jsonBody('PUT', body)),
  queue: (id: string) => apiJson<ApiResults['queue']>(`${sessionBase(id)}/queue`),
  holdQueue: (id: string, held: boolean) =>
    apiJson<ApiResults['holdQueue']>(`${sessionBase(id)}/queue/hold`, jsonBody('POST', { held })),
  updateQueueItem: (
    id: string,
    index: number,
    body: {
      content: string;
      revision?: string | null;
      constraints?: string[];
      acceptance?: string[];
    },
  ) =>
    apiJson<ApiResults['updateQueueItem']>(
      `${sessionBase(id)}/queue/${index}`,
      jsonBody('PUT', body),
    ),
  deleteQueueItem: (id: string, index: number, revision?: string | null) =>
    apiJson<ApiResults['deleteQueueItem']>(
      `${sessionBase(id)}/queue/${index}?revision=${encodeURIComponent(revision || '')}`,
      { method: 'DELETE' },
    ),
  moveQueueItem: (id: string, from: number, to: number, revision?: string | null) =>
    apiJson<ApiResults['moveQueueItem']>(
      `${sessionBase(id)}/queue/${from}/move?to=${to}&revision=${encodeURIComponent(revision || '')}`,
      { method: 'POST' },
    ),
  steerQueueItem: (
    id: string,
    index: number,
    body: {
      runId?: string | null;
      revision?: string | null;
    },
  ) =>
    apiJson<ApiResults['steerQueueItem']>(
      `${sessionBase(id)}/queue/${index}/steer`,
      jsonBody('POST', body),
    ),
  plan: (id: string) => apiJson<ApiResults['plan']>(`${sessionBase(id)}/plan`),
  context: (id: string) => apiJson<ApiResults['context']>(`${sessionBase(id)}/context`),
  compactContext: (id: string, focus?: string) =>
    apiJson<ApiResults['compactContext']>(
      `${sessionBase(id)}/context/compact`,
      focus?.trim() ? jsonBody('POST', { focus: focus.trim() }) : { method: 'POST' },
    ),
  subagents: (id: string) => apiJson<ApiResults['subagents']>(`${sessionBase(id)}/subagents`),
  subagentDetail: (id: string, agentId: string) =>
    apiJson<ApiResults['subagentDetail']>(
      `${sessionBase(id)}/subagents/${encodeURIComponent(agentId)}`,
    ),
  subagentCancel: (id: string, agentId: string, discardWorktree = false) =>
    apiJson<ApiResults['subagentCancel']>(
      `${sessionBase(id)}/subagents/${encodeURIComponent(agentId)}/cancel?discardWorktree=${discardWorktree ? 'true' : 'false'}`,
      { method: 'POST' },
    ),
  subagentMerge: (
    id: string,
    agentId: string,
    options: {
      expectedRevision: string;
      allowConflicts?: boolean;
      deleteBranch?: boolean;
    },
  ) =>
    apiJson<ApiResults['subagentMerge']>(
      `${sessionBase(id)}/subagents/${encodeURIComponent(agentId)}/merge`,
      jsonBody('POST', options),
    ),
  subagentDiscard: (id: string, agentId: string) =>
    apiJson<ApiResults['subagentDiscard']>(
      `${sessionBase(id)}/subagents/${encodeURIComponent(agentId)}/discard`,
      { method: 'POST' },
    ),
  subagentSteer: (id: string, agentId: string, message: string) =>
    apiJson<ApiResults['subagentSteer']>(
      `${sessionBase(id)}/subagents/${encodeURIComponent(agentId)}/message`,
      jsonBody('POST', { message }),
    ),
  swarmBoard: (id: string) =>
    apiJson<ApiResults['swarmBoard']>(`${sessionBase(id)}/subagents/swarm`),
  swarmPost: (id: string, content: string, topic = 'update') =>
    apiJson<ApiResults['swarmPost']>(
      `${sessionBase(id)}/subagents/swarm/messages`,
      jsonBody('POST', { content, topic }),
    ),
  diff: (id: string) => apiJson<ApiResults['diff']>(`${sessionBase(id)}/diff`),
  /** 单文件补丁：整份 diff 被截断时按需再取一次。 */ fileDiff: (id: string, path: string) =>
    apiJson<ApiResults['fileDiff']>(
      `${sessionBase(id)}/diff/file?path=${encodeURIComponent(path)}`,
    ),
  restoreChanges: (
    id: string,
    body: {
      paths?: string[];
      all?: boolean;
    },
  ) =>
    apiJson<ApiResults['restoreChanges']>(
      `${sessionBase(id)}/diff/restore`,
      jsonBody('POST', body || {}),
    ),
  gitLog: (id: string, limit = 15, signal?: AbortSignal) =>
    apiJson<ApiResults['gitLog']>(`${sessionBase(id)}/git/log?limit=${limit}`, { signal }),
  gitBranches: (id: string) =>
    apiJson<ApiResults['gitBranches']>(`${sessionBase(id)}/git/branches`),
  gitSwitch: (id: string, branch: string) =>
    apiJson<ApiResults['gitOperation']>(
      `${sessionBase(id)}/git/switch`,
      jsonBody('POST', { branch }),
    ),
  gitStashes: (id: string) => apiJson<ApiResults['gitStashes']>(`${sessionBase(id)}/git/stash`),
  gitStashPush: (id: string, message: string) =>
    apiJson<ApiResults['gitOperation']>(
      `${sessionBase(id)}/git/stash/push`,
      jsonBody('POST', { message }),
    ),
  gitStashPop: (id: string, reference: string) =>
    apiJson<ApiResults['gitOperation']>(
      `${sessionBase(id)}/git/stash/pop`,
      jsonBody('POST', { reference }),
    ),
  discardUnstaged: (id: string, path: string) =>
    apiJson<ApiResults['gitOperation']>(
      `${sessionBase(id)}/diff/discard-unstaged`,
      jsonBody('POST', { path }),
    ),
  stageHunk: (id: string, path: string, hunkPatch: string) =>
    apiJson<ApiResults['gitOperation']>(
      `${sessionBase(id)}/diff/stage-hunk`,
      jsonBody('POST', { path, hunkPatch }),
    ),
  unstageHunk: (id: string, path: string, hunkPatch: string) =>
    apiJson<ApiResults['gitOperation']>(
      `${sessionBase(id)}/diff/unstage-hunk`,
      jsonBody('POST', { path, hunkPatch }),
    ),
  discardHunk: (id: string, path: string, hunkPatch: string) =>
    apiJson<ApiResults['gitOperation']>(
      `${sessionBase(id)}/diff/discard-hunk`,
      jsonBody('POST', { path, hunkPatch }),
    ),
  gitDraftMessage: (
    id: string,
    body: {
      paths: string[];
      all?: boolean;
    },
  ) =>
    apiJson<ApiResults['gitDraftMessage']>(
      `${sessionBase(id)}/git/commit-message`,
      jsonBody('POST', body),
    ),
  gitCommit: (
    id: string,
    body: {
      paths: string[];
      all?: boolean;
      message: string;
    },
  ) => apiJson<ApiResults['gitCommit']>(`${sessionBase(id)}/git/commit`, jsonBody('POST', body)),
};
