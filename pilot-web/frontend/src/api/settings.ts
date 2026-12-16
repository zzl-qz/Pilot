import type {
  ApiResults,
  CostBudgetUpdateRequest,
  ModelProfileSaveRequest,
  ScheduleInput,
  SkillStateRequest,
  Update,
  WebSearchSettingsUpdate,
  WebSearchTestRequest,
} from "../types/api.js";
import type { BackgroundConfig } from "../lib/background.js";
import type { AutonomySettingsPayload } from "../types/coordination.js";
import type * as S from "../types/server.js";
import {
  apiFetch,
  apiJson,
  jsonBody,
  MODEL_SCAN_TIMEOUT_MS,
  readApiError,
  sessionBase,
  type BrowserCdpDiscoverPayload,
  type BrowserCdpLaunchPayload,
  type BrowserCdpProbePayload,
  type BrowserEgoProbePayload,
  type BrowserSettingsPayload,
} from "./client.js";

export const settingsApi = {
  settings: (signal?: AbortSignal) => apiJson<ApiResults['settings']>('/api/settings', { signal }), // 后端是 PUT：之前发 POST 会 405，权限与模型保存点了没反应
  appearanceSettings: (signal?: AbortSignal) =>
    apiJson<BackgroundConfig>('/api/settings/appearance', { signal }),
  saveAppearanceSettings: (
    body: Partial<
      Pick<
        BackgroundConfig,
        'mode' | 'presetId' | 'scope' | 'opacity' | 'blur' | 'recommendedAccent'
      >
    >,
  ) => apiJson<BackgroundConfig>('/api/settings/appearance', jsonBody('PUT', body)),
  uploadAppearanceBackground: (file: File, recommendedAccent?: string) => {
    const body = new FormData();
    body.append('file', file, file.name || 'background.png');
    if (recommendedAccent) body.append('recommendedAccent', recommendedAccent);
    return apiJson<BackgroundConfig>(
      '/api/settings/appearance/background',
      { method: 'POST', body },
      30000,
    );
  },
  deleteAppearanceBackground: () =>
    apiJson<BackgroundConfig>('/api/settings/appearance/background', { method: 'DELETE' }),
  savePermissionMode: (mode: string) =>
    apiJson<ApiResults['savePermissionMode']>(
      '/api/settings/permission-mode',
      jsonBody('PUT', { mode }),
    ),
  saveCompletionChecks: (enabled: boolean) =>
    apiJson<ApiResults['saveCompletionChecks']>(
      '/api/settings/completion-checks',
      jsonBody('PUT', { enabled }),
    ),
  savePlanApproval: (enabled: boolean) =>
    apiJson<ApiResults['savePlanApproval']>(
      '/api/settings/plan-approval',
      jsonBody('PUT', { enabled }),
    ),
  saveSandboxEnabled: (enabled: boolean) =>
    apiJson<ApiResults['saveSandboxEnabled']>(
      '/api/settings/sandbox',
      jsonBody('PUT', { enabled }),
    ),
  saveSandboxMode: (mode: string) =>
    apiJson<ApiResults['saveSandboxMode']>(
      '/api/settings/sandbox',
      jsonBody('PUT', { mode }),
    ),
  saveBudgetSettings: (body: CostBudgetUpdateRequest) =>
    apiJson<ApiResults['saveBudgetSettings']>(
      '/api/settings/budget',
      jsonBody('PUT', body),
    ),
  autonomySettings: (signal?: AbortSignal) =>
    apiJson<AutonomySettingsPayload>('/api/settings/autonomy', { signal }),
  saveAutonomySettings: (body: AutonomySettingsPayload) =>
    apiJson<AutonomySettingsPayload>('/api/settings/autonomy', jsonBody('PUT', body)),
  /** 工作区 .pilot/settings.json 的 allow/deny/ask 规则；每次请求都重新读盘，改完立即生效。 */ permissionRules:
    (workspace: string, signal?: AbortSignal) =>
      apiJson<ApiResults['permissionRules']>(
        `/api/permission-rules?workspace=${encodeURIComponent(workspace)}`,
        { signal },
      ),
  savePermissionRules: (body: {
    workspace: string;
    allow: string[];
    deny: string[];
    ask: string[];
  }) => apiJson<ApiResults['savePermissionRules']>('/api/permission-rules', jsonBody('PUT', body)),
  appendAllowPermissionRule: (body: { workspace: string; rule: string }) =>
    apiJson<ApiResults['savePermissionRules']>(
      '/api/permission-rules/allow',
      jsonBody('POST', body),
    ),
  saveModel: (body: Update<S.SettingsControllerModelRequest>) =>
    apiJson<ApiResults['saveModel']>('/api/settings/model', jsonBody('PUT', body)),
  clearModelKey: () =>
    apiJson<ApiResults['clearModelKey']>('/api/settings/model/api-key', { method: 'DELETE' }),
  modelProfiles: (signal?: AbortSignal) =>
    apiJson<ApiResults['modelProfiles']>('/api/settings/model/profiles', { signal }),
  createModelProfile: (body: ModelProfileSaveRequest) =>
    apiJson<ApiResults['createModelProfile']>(
      '/api/settings/model/profiles',
      jsonBody('POST', body),
    ),
  updateModelProfile: (id: string, body: ModelProfileSaveRequest) =>
    apiJson<ApiResults['updateModelProfile']>(
      `/api/settings/model/profiles/${encodeURIComponent(id)}`,
      jsonBody('PUT', body),
    ),
  deleteModelProfile: (id: string) =>
    apiJson<ApiResults['deleteModelProfile']>(
      `/api/settings/model/profiles/${encodeURIComponent(id)}`,
      { method: 'DELETE' },
    ),
  activateModelProfile: (id: string) =>
    apiJson<ApiResults['activateModelProfile']>(
      `/api/settings/model/profiles/${encodeURIComponent(id)}/activate`,
      { method: 'POST' },
    ),
  setFallbackModelProfile: (profileId: string) =>
    apiJson<ApiResults['setFallbackModelProfile']>(
      '/api/settings/model/profiles/fallback',
      jsonBody('PUT', { profileId }),
    ),
  modelRuntime: () => apiJson<ApiResults['modelRuntime']>('/api/settings/model/runtime'),
  saveModelRuntime: (body: Update<S.ModelRuntimeControllerUpdate>) =>
    apiJson<ApiResults['saveModelRuntime']>('/api/settings/model/runtime', jsonBody('PUT', body)),
  probeModels: (body: Update<S.SettingsControllerModelsRequest>) =>
    apiJson<ApiResults['probeModels']>('/api/settings/model/models', jsonBody('POST', body)),
  scanLocalModels: () =>
    apiJson<ApiResults['scanLocalModels']>(
      '/api/settings/model/scan-local',
      { method: 'POST' },
      MODEL_SCAN_TIMEOUT_MS,
    ),
  webSearchSettings: (signal?: AbortSignal) =>
    apiJson<ApiResults['webSearchSettings']>('/api/settings/web-search', { signal }),
  saveWebSearchSettings: (body: WebSearchSettingsUpdate) =>
    apiJson<ApiResults['saveWebSearchSettings']>('/api/settings/web-search', jsonBody('PUT', body)),
  clearWebSearchApiKey: (provider?: string) =>
    apiJson<ApiResults['clearWebSearchApiKey']>(
      `/api/settings/web-search/api-key${provider ? `?provider=${encodeURIComponent(provider)}` : ''}`,
      { method: 'DELETE' },
    ),
  testWebSearch: (body: WebSearchTestRequest) =>
    apiJson<ApiResults['testWebSearch']>(
      '/api/settings/web-search/test',
      jsonBody('POST', body),
      35000,
    ),
  restartLocalWebSearch: () =>
    apiJson<ApiResults['restartLocalWebSearch']>(
      '/api/settings/web-search/restart-local',
      { method: 'POST' },
      70000,
    ),
  browserSettings: (signal?: AbortSignal) =>
    apiJson<BrowserSettingsPayload>('/api/settings/browser', { signal }),
  prepareBrowserRuntime: () =>
    apiJson<BrowserSettingsPayload>('/api/settings/browser/prepare', { method: 'POST' }),
  saveBrowserSettings: (body: {
    cdpEndpoint?: string;
    persistentProfile?: boolean;
    cdpAllowHosts?: string;
    engineMode?: 'builtin' | 'cdp' | 'ego';
    trustedDomains?: string;
  }) => apiJson<BrowserSettingsPayload>('/api/settings/browser', jsonBody('PUT', body)),
  probeBrowserCdp: (body: { cdpEndpoint: string }) =>
    apiJson<BrowserCdpProbePayload>('/api/settings/browser/probe-cdp', jsonBody('POST', body)),
  probeBrowserEgo: () =>
    apiJson<BrowserEgoProbePayload>('/api/settings/browser/probe-ego', { method: 'POST' }),
  discoverBrowserCdp: () =>
    apiJson<BrowserCdpDiscoverPayload>('/api/settings/browser/discover-cdp', { method: 'POST' }),
  launchBrowserCdp: (body: { port?: number } = {}) =>
    apiJson<BrowserCdpLaunchPayload>(
      '/api/settings/browser/launch-cdp',
      jsonBody('POST', body),
      35000,
    ),
  skills: (sessionId?: string) =>
    apiJson<ApiResults['skills']>(
      `/api/skills${sessionId ? `?sessionId=${encodeURIComponent(sessionId)}` : ''}`,
    ),
  skillDetail: (name: string, sessionId?: string, signal?: AbortSignal) => {
    const params = new URLSearchParams({ name });
    if (sessionId) params.set('sessionId', sessionId);
    return apiJson<ApiResults['skillDetail']>(`/api/skills/detail?${params.toString()}`, {
      signal,
    });
  },
  skillSetState: (body: SkillStateRequest) =>
    apiJson<ApiResults['skillSetState']>('/api/skills/state', jsonBody('PUT', body)),
  skillUninstall: (name: string, source: 'project' | 'user', sessionId?: string) => {
    const params = new URLSearchParams({ name, source });
    if (sessionId) params.set('sessionId', sessionId);
    return apiJson<ApiResults['skillUninstall']>(`/api/skills?${params.toString()}`, {
      method: 'DELETE',
    });
  },
  agentProfiles: (sessionId?: string) =>
    apiJson<ApiResults['agentProfiles']>(
      `/api/agents${sessionId ? `?sessionId=${encodeURIComponent(sessionId)}` : ''}`,
    ),
  saveAgentProfile: (name: string, content: string) =>
    apiJson<S.AgentProfilesControllerProfilePayload>(
      `/api/agents/${encodeURIComponent(name)}`,
      jsonBody('PUT', { content }),
    ),
  deleteAgentProfile: (name: string) =>
    apiJson<null>(`/api/agents/${encodeURIComponent(name)}`, { method: 'DELETE' }),
  skillsPreview: (body: Update<S.SkillsControllerPreviewRequest>) =>
    apiJson<ApiResults['skillsPreview']>('/api/skills/preview', jsonBody('POST', body), 150000),
  skillsInstall: (body: Update<S.SkillsControllerInstallRequest>) =>
    apiJson<ApiResults['skillsInstall']>('/api/skills/install', jsonBody('POST', body)),
  memoryOverview: (workspace?: string) =>
    apiJson<ApiResults['memoryOverview']>(
      `/api/memory${workspace ? `?workspace=${encodeURIComponent(workspace)}` : ''}`,
    ),
  memoryDraftCount: (workspace?: string) =>
    apiJson<ApiResults['memoryDraftCount']>(
      `/api/memory/drafts/count${workspace ? `?workspace=${encodeURIComponent(workspace)}` : ''}`,
    ),
  memoryApproveDraft: (
    id: string,
    body: {
      workspace?: string;
      scope: 'project' | 'user';
      type?: string;
      title?: string;
      note?: string;
      why?: string;
    },
  ) =>
    apiJson<ApiResults['memoryApproveDraft']>(
      `/api/memory/drafts/${encodeURIComponent(id)}/approve`,
      jsonBody('POST', body),
    ),
  memoryDiscardDraft: (id: string, workspace?: string) =>
    apiJson<ApiResults['memoryDiscardDraft']>(
      `/api/memory/drafts/${encodeURIComponent(id)}${
        workspace ? `?workspace=${encodeURIComponent(workspace)}` : ''
      }`,
      { method: 'DELETE' },
    ),
  memoryCreateEntry: (body: {
    workspace?: string;
    scope: 'project' | 'user';
    type: string;
    title?: string;
    note: string;
    why?: string;
  }) => apiJson<ApiResults['memoryCreateEntry']>('/api/memory/entries', jsonBody('POST', body)),
  memoryUpdateEntry: (
    slug: string,
    body: {
      workspace?: string;
      scope: 'project' | 'user';
      type: string;
      title?: string;
      note: string;
      why?: string;
    },
  ) =>
    apiJson<ApiResults['memoryUpdateEntry']>(
      `/api/memory/entries/${encodeURIComponent(slug)}`,
      jsonBody('PUT', body),
    ),
  memoryDeleteEntry: (slug: string, scope: 'project' | 'user', workspace?: string) =>
    apiJson<ApiResults['memoryDeleteEntry']>(
      `/api/memory/entries/${encodeURIComponent(slug)}?scope=${encodeURIComponent(scope)}${
        workspace ? `&workspace=${encodeURIComponent(workspace)}` : ''
      }`,
      { method: 'DELETE' },
    ),
  usage: (days: number) => apiJson<ApiResults['usage']>(`/api/usage?days=${days}`),
  diagnostics: (id: string) => apiJson<ApiResults['diagnostics']>(`${sessionBase(id)}/diagnostics`),
  exportDiagnostics: async (sessionId?: string | null, signal?: AbortSignal) => {
    const url = `/api/diagnostics/export${
      sessionId ? `?sessionId=${encodeURIComponent(sessionId)}` : ''
    }`;
    const response = await apiFetch(url, { signal }, 60000);
    if (!response.ok) {
      throw await readApiError(response, `导出诊断包失败（HTTP ${response.status}）`);
    }
    const disposition = response.headers?.get?.('content-disposition') || '';
    const match = disposition.match(/filename\*?=(?:UTF-8'')?["']?([^"';]+)["']?/i);
    let rawName = '';
    if (match?.[1]) {
      try {
        rawName = decodeURIComponent(match[1].trim());
      } catch {
        rawName = match[1].trim();
      }
    }
    const filename =
      rawName.replace(/[\\/]/g, '_') ||
      `pilot-diagnostics-${new Date().toISOString().replace(/[:.]/g, '-')}.json`;
    return { blob: await response.blob(), filename };
  },
  validation: (id: string) => apiJson<ApiResults['validation']>(`${sessionBase(id)}/validation`),
  recovery: () => apiJson<ApiResults['recovery']>('/api/recovery'),
  maintenanceStatus: () => apiJson<ApiResults['maintenanceStatus']>('/api/maintenance/status'),
  pluginCompat: (sessionId?: string) =>
    apiJson<ApiResults['pluginCompat']>(
      `/api/maintenance/plugin-compat${
        sessionId ? `?session=${encodeURIComponent(sessionId)}` : ''
      }`,
    ),
  backupNow: () =>
    apiJson<ApiResults['backupNow']>('/api/maintenance/backup', { method: 'POST' }, 120000),
  verifyBackup: () =>
    apiJson<ApiResults['verifyBackup']>(
      '/api/maintenance/backup/verify',
      { method: 'POST' },
      120000,
    ),
  purgeNow: () =>
    apiJson<ApiResults['purgeNow']>('/api/maintenance/purge', { method: 'POST' }, 120000),
  results: () => apiJson<ApiResults['results']>('/api/results'),
  result: (id: string) => apiJson<ApiResults['result']>(`/api/results/${encodeURIComponent(id)}`),
  resultReceipt: (
    id: string,
    body: {
      action: string;
      revision?: string;
    },
  ) =>
    apiJson<ApiResults['resultReceipt']>(
      `/api/results/${encodeURIComponent(id)}/receipt`,
      jsonBody('POST', body),
    ),
  sessionResearch: (id: string) =>
    apiJson<ApiResults['sessionResearch']>(`/api/results/research/${encodeURIComponent(id)}`),
  scheduleHandoffPreview: (id: string) =>
    apiJson<ApiResults['scheduleHandoffPreview']>(
      `/api/schedules/${encodeURIComponent(id)}/handoff`,
    ),
  scheduleHandoff: (id: string, body: { revision: string }) =>
    apiJson<ApiResults['scheduleHandoff']>(
      `/api/schedules/${encodeURIComponent(id)}/handoff`,
      jsonBody('POST', body),
    ),
  schedules: () => apiJson<ApiResults['schedules']>('/api/schedules'),
  createSchedule: (body: ScheduleInput) =>
    apiJson<ApiResults['createSchedule']>('/api/schedules', jsonBody('POST', body)),
  controlSchedule: (
    id: string,
    body: {
      action: string;
      runAt?: string;
    },
  ) =>
    apiJson<ApiResults['controlSchedule']>(
      `/api/schedules/${encodeURIComponent(id)}/control`,
      jsonBody('POST', body),
    ),
  metrics: () => apiJson<ApiResults['metrics']>('/api/metrics'),
  regenerate: (id: string, requestId: string) =>
    apiJson<ApiResults['regenerate']>(`${sessionBase(id)}/regenerate`, {
      method: 'POST',
      headers: { 'X-Pilot-Request-Id': requestId },
    }),
  deleteSession: (id: string) =>
    apiJson<ApiResults['deleteSession']>(sessionBase(id), { method: 'DELETE' }),
  browserFocus: (id: string) => apiFetch(`${sessionBase(id)}/browser/focus`, { method: 'POST' }),
  browserToggle: (id: string, paused: boolean) =>
    apiFetch(`${sessionBase(id)}/browser/${paused ? 'resume' : 'pause'}`, { method: 'POST' }),
  instructions: (id: string) =>
    apiJson<ApiResults['instructions']>(`${sessionBase(id)}/instructions`),
  saveInstructions: (id: string, content: string) =>
    apiJson<ApiResults['instructions']>(
      `${sessionBase(id)}/instructions`,
      jsonBody('PUT', { content }),
    ),
  workspaceInstructions: (workspace: string) =>
    apiJson<ApiResults['instructions']>(
      `/api/workspaces/instructions?workspace=${encodeURIComponent(workspace)}`,
    ),
  saveWorkspaceInstructions: (workspace: string, content: string) =>
    apiJson<ApiResults['instructions']>(
      `/api/workspaces/instructions?workspace=${encodeURIComponent(workspace)}`,
      jsonBody('PUT', { content }),
    ),
};
