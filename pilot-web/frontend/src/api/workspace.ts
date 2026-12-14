import type { ActionResponse, ApiResults, BrowserRecordingReplay, Update } from "../types/api.js";
import type * as S from "../types/server.js";
import {
  apiJson,
  jsonBody,
  mcpServersBase,
  sessionBase,
  type BrowserTabsPayload,
} from "./client.js";

export const workspaceApi = {
  capabilities: (id: string) =>
    apiJson<ApiResults['capabilities']>(`${sessionBase(id)}/capabilities`),
  /** MCP：合并视图只读、写用户级配置、信任管理；无会话时回退全局用户级路由。 */ mcpServers: (
    id?: string | null,
  ) => apiJson<ApiResults['mcpServers']>(mcpServersBase(id)),
  mcpAddServer: (id: string | null | undefined, body: Update<S.McpConfigControllerAddRequest>) =>
    apiJson<ApiResults['mcpAddServer']>(mcpServersBase(id), jsonBody('POST', body)),
  mcpImportServers: (
    id: string | null | undefined,
    body: Update<S.McpConfigControllerImportRequest>,
  ) =>
    apiJson<ApiResults['mcpImportServers']>(`${mcpServersBase(id)}/import`, jsonBody('POST', body)),
  /** 测试连接：真正启动服务器并读工具清单；npx 首次拉包可能较慢，放宽超时。 */ mcpProbeServer: (
    id: string | null | undefined,
    name: string,
  ) =>
    apiJson<ApiResults['mcpProbeServer']>(
      `${mcpServersBase(id)}/${encodeURIComponent(name)}/probe`,
      jsonBody('POST', {}),
      120000,
    ),
  mcpDeleteServer: (id: string | null | undefined, name: string) =>
    apiJson<ApiResults['mcpDeleteServer']>(`${mcpServersBase(id)}/${encodeURIComponent(name)}`, {
      method: 'DELETE',
    }),
  mcpTrust: (id: string, body: Update<S.McpTrustControllerTrustRequest>) =>
    apiJson<ApiResults['mcpTrust']>(`${sessionBase(id)}/mcp/trust`, jsonBody('POST', body)),
  browserStatus: (id: string) =>
    apiJson<ApiResults['browserStatus']>(`${sessionBase(id)}/browser/status`),
  resumeBrowserHandoff: (
    id: string,
    body: {
      browserSessionId?: string;
      note?: string;
    } = {},
  ) =>
    apiJson<ApiResults['browserHandoffResume']>(
      `${sessionBase(id)}/browser/handoff/resume`,
      jsonBody('POST', body),
    ),
  cancelBrowserHandoff: (
    id: string,
    body: {
      browserSessionId?: string;
      reason?: string;
    } = {},
  ) =>
    apiJson<ApiResults['browserHandoffCancel']>(
      `${sessionBase(id)}/browser/handoff/cancel`,
      jsonBody('POST', body),
    ),
  selectBrowserLane: (id: string, browserSessionId: string) =>
    apiJson<ApiResults['browserLane']>(
      `${sessionBase(id)}/browser/lane`,
      jsonBody('POST', { browserSessionId }),
    ),
  stopBrowserControl: (id: string, browserSessionId?: string) =>
    apiJson<ApiResults['browserStopControl']>(
      `${sessionBase(id)}/browser/stop-control`,
      jsonBody('POST', browserSessionId ? { browserSessionId } : {}),
    ),
  browserEvidence: (id: string, runId = '', limit = 80) => {
    const params = new URLSearchParams();
    if (runId) params.set('runId', runId);
    params.set('limit', String(limit));
    return apiJson<ApiResults['browserEvidence']>(`${sessionBase(id)}/browser/evidence?${params}`);
  },
  browserEvidenceImageUrl: (id: string, evidenceId: string) =>
    `${sessionBase(id)}/browser/evidence/${encodeURIComponent(evidenceId)}/image`,
  browserEvidenceRecording: (id: string, evidenceId: string) =>
    apiJson<BrowserRecordingReplay>(
      `${sessionBase(id)}/browser/evidence/${encodeURIComponent(evidenceId)}/recording`,
    ),
  browserNavigate: (id: string, url: string, browserSessionId?: string, signal?: AbortSignal) =>
    apiJson<ActionResponse & { text?: string }>(`${sessionBase(id)}/browser/navigate`, {
      ...jsonBody('POST', browserSessionId ? { url, browserSessionId } : { url }),
      signal,
    }),
  browserBack: (id: string, browserSessionId?: string) =>
    apiJson<ActionResponse & { text?: string }>(
      `${sessionBase(id)}/browser/back`,
      jsonBody('POST', browserSessionId ? { browserSessionId } : {}),
    ),
  browserForward: (id: string, browserSessionId?: string) =>
    apiJson<ActionResponse & { text?: string }>(
      `${sessionBase(id)}/browser/forward`,
      jsonBody('POST', browserSessionId ? { browserSessionId } : {}),
    ),
  browserReload: (id: string, browserSessionId?: string) =>
    apiJson<ActionResponse & { text?: string }>(
      `${sessionBase(id)}/browser/reload`,
      jsonBody('POST', browserSessionId ? { browserSessionId } : {}),
    ),
  browserStop: (id: string, browserSessionId?: string) =>
    apiJson<ActionResponse & { text?: string }>(
      `${sessionBase(id)}/browser/stop`,
      jsonBody('POST', browserSessionId ? { browserSessionId } : {}),
    ),
  browserPointer: (
    id: string,
    body: {
      action: string;
      x: number;
      y: number;
      targetX?: number;
      targetY?: number;
      button?: 'left' | 'right' | 'middle';
      deltaX?: number;
      deltaY?: number;
      browserSessionId?: string;
    },
  ) =>
    apiJson<ActionResponse & { text?: string }>(
      `${sessionBase(id)}/browser/pointer`,
      jsonBody('POST', body),
    ),
  browserPick: (
    id: string,
    body: {
      x: number;
      y: number;
      browserSessionId?: string;
    },
  ) =>
    apiJson<ActionResponse & { text?: string }>(
      `${sessionBase(id)}/browser/pick`,
      jsonBody('POST', body),
    ),
  browserKeys: (
    id: string,
    body: {
      key?: string;
      text?: string;
      keys?: string[];
      browserSessionId?: string;
    },
  ) =>
    apiJson<ActionResponse & { text?: string }>(
      `${sessionBase(id)}/browser/keys`,
      jsonBody('POST', body),
    ),
  browserResize: (
    id: string,
    body: {
      width: number;
      height: number;
      browserSessionId?: string;
    },
  ) =>
    apiJson<ActionResponse & { text?: string }>(
      `${sessionBase(id)}/browser/resize`,
      jsonBody('POST', body),
    ),
  browserLogs: (
    id: string,
    body: {
      network?: boolean;
      level?: string;
      failedOnly?: boolean;
      includeBody?: boolean;
      filter?: string;
      clear?: boolean;
      browserSessionId?: string;
    },
  ) =>
    apiJson<
      ActionResponse & {
        text?: string;
        consoleErrors?: number;
        failedRequests?: number;
        blockedOrigins?: string[];
      }
    >(`${sessionBase(id)}/browser/logs`, jsonBody('POST', body)),
  browserTabs: (id: string, browserSessionId?: string) =>
    apiJson<BrowserTabsPayload>(
      `${sessionBase(id)}/browser/tabs${
        browserSessionId ? `?browserSessionId=${encodeURIComponent(browserSessionId)}` : ''
      }`,
    ),
  browserNewTab: (
    id: string,
    body: {
      url?: string;
      browserSessionId?: string;
    } = {},
  ) =>
    apiJson<
      BrowserTabsPayload & {
        tabId?: string;
        text?: string;
      }
    >(`${sessionBase(id)}/browser/tabs/new`, jsonBody('POST', body)),
  browserSwitchTab: (
    id: string,
    body: {
      tabId: string;
      browserSessionId?: string;
    },
  ) =>
    apiJson<BrowserTabsPayload & { text?: string }>(
      `${sessionBase(id)}/browser/tabs/switch`,
      jsonBody('POST', body),
    ),
  browserCloseTab: (
    id: string,
    body: {
      tabId: string;
      browserSessionId?: string;
    },
  ) =>
    apiJson<BrowserTabsPayload & { text?: string }>(
      `${sessionBase(id)}/browser/tabs/close`,
      jsonBody('POST', body),
    ),
  browserEmulate: (
    id: string,
    body: {
      colorScheme?: 'dark' | 'light' | 'no-preference';
      reducedMotion?: 'reduce' | 'no-preference';
      offline?: boolean;
      device?: string;
      browserSessionId?: string;
    },
  ) =>
    apiJson<ActionResponse & { text?: string }>(
      `${sessionBase(id)}/browser/emulate`,
      jsonBody('POST', body),
    ),
  runCommand: (
    id: string,
    body: {
      command: string;
      workdir?: string;
      timeoutSeconds?: number;
    },
  ) =>
    apiJson<ApiResults['stopCommand']>(`${sessionBase(id)}/commands/run`, jsonBody('POST', body)),
  commandInput: (id: string, taskId: string, text: string, endInput = false) =>
    apiJson<ApiResults['stopCommand']>(
      `${sessionBase(id)}/commands/${encodeURIComponent(taskId)}/input?text=${encodeURIComponent(text)}&endInput=${endInput ? 'true' : 'false'}`,
      { method: 'POST' },
    ),
  stopCommand: (id: string, taskId: string) =>
    apiJson<ApiResults['stopCommand']>(
      `${sessionBase(id)}/commands/${encodeURIComponent(taskId)}/stop`,
      { method: 'POST' },
    ),
  runChanges: (runId: string, summary = false) =>
    apiJson<ApiResults['runChanges']>(
      `/api/runs/${encodeURIComponent(runId)}/changes${summary ? '?summary=true' : ''}`,
    ),
  rollbackRun: (runId: string) =>
    apiJson<ApiResults['rollbackRun']>(`/api/runs/${encodeURIComponent(runId)}/rollback`, {
      method: 'POST',
    }),
  branch: (id: string, name: string) =>
    apiJson<ApiResults['branch']>(`${sessionBase(id)}/branch`, jsonBody('POST', { name })),
  files: (id: string, path?: string) =>
    apiJson<ApiResults['files']>(`${sessionBase(id)}/files?path=${encodeURIComponent(path || '')}`),
  workspaceTree: (root: string, path: string = '') =>
    apiJson<ApiResults['workspaceTree']>(
      `/api/workspaces/files?root=${encodeURIComponent(root)}&path=${encodeURIComponent(path)}`,
    ),
  workspaceFile: (root: string, path: string) =>
    apiJson<ApiResults['workspaceFile']>(
      `/api/workspaces/file?root=${encodeURIComponent(root)}&path=${encodeURIComponent(path)}`,
    ),
  filesFlat: (id: string) => apiJson<ApiResults['filesFlat']>(`${sessionBase(id)}/files/flat`),
  workspaceFiles: (path: string) =>
    apiJson<ApiResults['workspaceFiles']>(
      `/api/workspaces/files/flat?path=${encodeURIComponent(path)}`,
    ),
  file: (id: string, path: string) =>
    apiJson<ApiResults['file']>(`${sessionBase(id)}/file?path=${encodeURIComponent(path)}`),
  fileRawUrl: (
    sessionId: string | null,
    workspace: string,
    path: string,
    download = false,
    headBytes?: number,
  ) => {
    const dl = download ? '&download=true' : '';
    const head = headBytes && headBytes > 0 ? `&headBytes=${Math.trunc(headBytes)}` : '';
    return sessionId
      ? `${sessionBase(sessionId)}/file/raw?path=${encodeURIComponent(path)}${dl}${head}`
      : `/api/workspaces/file/raw?root=${encodeURIComponent(workspace)}&path=${encodeURIComponent(path)}${dl}${head}`;
  },
  openFileNative: (
    sessionId: string | null,
    workspace: string,
    path: string,
    mode: 'open' | 'reveal' | 'terminal' | 'ide' = 'open',
    line?: number | null,
  ) =>
    sessionId
      ? apiJson<{
          ok: boolean;
          message: string;
          alternative?: string;
        }>(
          `${sessionBase(sessionId)}/file/open`,
          jsonBody('POST', {
            path,
            mode,
            ...(line && line > 0 ? { line } : {}),
          }),
        )
      : apiJson<{
          ok: boolean;
          message: string;
          alternative?: string;
        }>(
          '/api/workspaces/file/open',
          jsonBody('POST', {
            root: workspace,
            path,
            mode,
            ...(line && line > 0 ? { line } : {}),
          }),
        ),
  saveFile: (
    sessionId: string | null,
    workspace: string,
    path: string,
    content: string,
    expectedHash?: string | null,
  ) =>
    sessionId
      ? apiJson<{
          path: string;
          size: number;
          sha256: string;
        }>(
          `${sessionBase(sessionId)}/file/save`,
          jsonBody('POST', { path, content, expectedHash: expectedHash || undefined }),
        )
      : apiJson<{
          path: string;
          size: number;
          sha256: string;
        }>(
          '/api/workspaces/file/save',
          jsonBody('POST', {
            root: workspace,
            path,
            content,
            expectedHash: expectedHash || undefined,
          }),
        ),
  projects: () => apiJson<ApiResults['projects']>('/api/projects'),
  createProject: (body: { name: string; folders?: string[]; agents?: string }) =>
    apiJson<ApiResults['createProject']>('/api/projects', jsonBody('POST', body)),
  renameProject: (id: string, body: { name: string }) =>
    apiJson<ApiResults['renameProject']>(
      `/api/projects/${encodeURIComponent(id)}`,
      jsonBody('PATCH', body),
    ),
  saveProjectFolders: (id: string, folders: string[]) =>
    apiJson<ApiResults['saveProjectFolders']>(
      `/api/projects/${encodeURIComponent(id)}/folders`,
      jsonBody('PUT', { folders }),
    ),
  saveProjectAgents: (id: string, text: string) =>
    apiJson<ApiResults['saveProjectAgents']>(
      `/api/projects/${encodeURIComponent(id)}/agents`,
      jsonBody('PUT', { text }),
    ),
  readProjectAgents: (id: string) =>
    apiJson<ApiResults['readProjectAgents']>(`/api/projects/${encodeURIComponent(id)}/agents`),
  deleteProject: (id: string) =>
    apiJson<ApiResults['deleteProject']>(`/api/projects/${encodeURIComponent(id)}`, {
      method: 'DELETE',
    }),
  worktrees: (body: {
    workspace: string;
    branch?: string;
    title?: string;
    projectId?: string | null;
    includeUncommitted?: boolean;
  }) => apiJson<ApiResults['worktrees']>('/api/worktrees', jsonBody('POST', body)),
  worktreeInfo: (path?: string) =>
    apiJson<ApiResults['worktreeInfo']>(`/api/worktrees?path=${encodeURIComponent(path || '')}`),
  worktreeList: (workspace?: string) =>
    apiJson<ApiResults['worktreeList']>(
      `/api/worktrees/list${workspace ? `?workspace=${encodeURIComponent(workspace)}` : ''}`,
    ),
  worktreeRemove: (path?: string, deleteBranch = false) =>
    apiJson<ApiResults['worktreeRemove']>(
      `/api/worktrees?path=${encodeURIComponent(path || '')}&deleteBranch=${deleteBranch}`,
      { method: 'DELETE' },
    ),
  worktreeHandoff: (
    sessionId: string,
    options?: {
      threeWay?: boolean;
      allowConflicts?: boolean;
      cleanup?: boolean;
      deleteBranch?: boolean;
    },
  ) => {
    const params = new URLSearchParams({ sessionId });
    if (options?.threeWay !== undefined) params.set('threeWay', String(options.threeWay));
    if (options?.allowConflicts !== undefined)
      params.set('allowConflicts', String(options.allowConflicts));
    if (options?.cleanup !== undefined) params.set('cleanup', String(options.cleanup));
    if (options?.deleteBranch !== undefined)
      params.set('deleteBranch', String(options.deleteBranch));
    return apiJson<ApiResults['worktreeHandoff']>(`/api/worktrees/handoff?${params.toString()}`, {
      method: 'POST',
    });
  },
  worktreePrune: (deleteBranch = true) =>
    apiJson<ApiResults['worktreePrune']>(`/api/worktrees/prune?deleteBranch=${deleteBranch}`, {
      method: 'POST',
    }),
  workspaceRoots: () => apiJson<ApiResults['workspaceRoots']>('/api/workspaces/roots'),
  /** 工作区看板：一次拿到该目录下所有会话在做什么；只读，改动仍走各会话自己的接受入口。 */ workspaceOverview:
    (path: string) =>
      apiJson<ApiResults['workspaceOverview']>(
        `/api/workspaces/overview?path=${encodeURIComponent(path)}`,
      ),
  workspaceBrowse: (path?: string) =>
    apiJson<ApiResults['workspaceBrowse']>(
      `/api/workspaces/browse?path=${encodeURIComponent(path || '')}`,
    ), // 会话间协调：所有动作都以 sessionId 作为发起方，越权与占用冲突由服务端拒绝并带原因
  coordinationBoard: (sessionId: string) =>
    apiJson<ApiResults['coordinationBoard']>(`${sessionBase(sessionId)}/coordination`),
  coordinationRequest: (
    sessionId: string,
    body: {
      toSessionId: string;
      reason: string;
      taskId?: string;
    },
  ) =>
    apiJson<ApiResults['coordinationRequest']>(
      `${sessionBase(sessionId)}/coordination/requests`,
      jsonBody('POST', body),
    ),
  coordinationResolveRequest: (
    sessionId: string,
    requestId: string,
    action: 'accept' | 'decline' | 'withdraw',
  ) =>
    apiJson<ApiResults['coordinationRequest']>(
      `${sessionBase(sessionId)}/coordination/requests/${encodeURIComponent(requestId)}/${action}`,
      { method: 'POST' },
    ),
  coordinationClaim: (
    sessionId: string,
    body: {
      path: string;
      kind?: 'FILE' | 'DIRECTORY';
      ttlSeconds?: number;
    },
  ) =>
    apiJson<ApiResults['coordinationClaim']>(
      `${sessionBase(sessionId)}/coordination/claims`,
      jsonBody('POST', body),
    ),
  coordinationReleaseClaim: (sessionId: string, claimId: string) =>
    apiJson<ApiResults['coordinationClaim']>(
      `${sessionBase(sessionId)}/coordination/claims/${encodeURIComponent(claimId)}`,
      { method: 'DELETE' },
    ),
  coordinationHandoff: (
    sessionId: string,
    body: {
      toSessionId: string;
      taskId: string;
      summary: string;
    },
  ) =>
    apiJson<ApiResults['coordinationHandoff']>(
      `${sessionBase(sessionId)}/coordination/handoffs`,
      jsonBody('POST', body),
    ),
  coordinationResolveHandoff: (
    sessionId: string,
    handoffId: string,
    action: 'accept' | 'decline',
  ) =>
    apiJson<ApiResults['coordinationHandoff']>(
      `${sessionBase(sessionId)}/coordination/handoffs/${encodeURIComponent(handoffId)}/${action}`,
      { method: 'POST' },
    ),
};
