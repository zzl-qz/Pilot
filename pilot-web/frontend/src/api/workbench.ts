import type { ApiResults, ScheduleDraft, ScheduleInput, Update } from "../types/api.js";
import type * as S from "../types/server.js";
import { voiceFilename, type VoiceDictationContext } from "../lib/voice-input.js";
import { apiFetch, apiJson, jsonBody, readApiError, sessionBase, workbenchBase } from "./client.js";

export const workbenchApi = {
  /* 文件工作台：所有端点都指向会话工作区里的真实文件，没有第二套可编辑源。 */ workbenchFiles: (
    session: string,
    signal?: AbortSignal,
  ) => apiJson<ApiResults['workbenchFiles']>(`${workbenchBase(session)}`, { signal }),
  attachmentPreviewText: (session: string, file: string, signal?: AbortSignal) =>
    apiJson<{ text: string }>(
      `${sessionBase(session)}/attachments/${encodeURIComponent(file)}/preview-text`,
      { signal },
    ),
  workbenchFile: (session: string, id: string, signal?: AbortSignal) =>
    apiJson<ApiResults['workbenchFile']>(`${workbenchBase(session)}/${encodeURIComponent(id)}`, {
      signal,
    }),
  workbenchText: (session: string, id: string, signal?: AbortSignal) =>
    apiJson<{ text: string }>(`${workbenchBase(session)}/${encodeURIComponent(id)}/text`, {
      signal,
    }),
  workbenchPreview: (session: string, id: string, signal?: AbortSignal) =>
    apiJson<ApiResults['workbenchPreview']>(
      `${workbenchBase(session)}/${encodeURIComponent(id)}/preview`,
      { signal },
      60000,
    ),
  /** 预览图需要走带鉴权的 fetch，转成 object URL 供 img 使用，调用方负责 revoke。 */ workbenchPreviewImage:
    async (session: string, id: string, page: number, signal?: AbortSignal) => {
      const response = await apiFetch(
        `${workbenchBase(session)}/${encodeURIComponent(id)}/preview/${page}`,
        { signal },
        60000,
      );
      if (!response.ok) throw await readApiError(response, `预览失败（${response.status}）`);
      return URL.createObjectURL(await response.blob());
    },
  workbenchDownload: async (session: string, id: string, signal?: AbortSignal) => {
    const response = await apiFetch(
      `${workbenchBase(session)}/${encodeURIComponent(id)}/download`,
      { signal },
      60000,
    );
    if (!response.ok) throw await readApiError(response, `下载失败（${response.status}）`);
    return response.blob();
  },
  workbenchOpen: (session: string, id: string) =>
    apiJson<ApiResults['workbenchOpen']>(
      `${workbenchBase(session)}/${encodeURIComponent(id)}/open`,
      { method: 'POST' },
      60000,
    ),
  workbenchPublish: (
    session: string,
    id: string,
    body: {
      title?: string;
      summary?: string;
    },
  ) =>
    apiJson<Record<string, unknown>>(
      `${workbenchBase(session)}/${encodeURIComponent(id)}/publish`,
      jsonBody('POST', body),
    ),
  workbenchVersions: (session: string, id: string, signal?: AbortSignal) =>
    apiJson<ApiResults['workbenchVersions']>(
      `${workbenchBase(session)}/${encodeURIComponent(id)}/versions`,
      { signal },
    ),
  workbenchSnapshot: (session: string, id: string, label: string) =>
    apiJson<ApiResults['workbenchVersion']>(
      `${workbenchBase(session)}/${encodeURIComponent(id)}/versions`,
      jsonBody('POST', { label }),
    ),
  workbenchRevert: (session: string, id: string, version: number) =>
    apiJson<ApiResults['workbenchVersion']>(
      `${workbenchBase(session)}/${encodeURIComponent(id)}/revert`,
      jsonBody('POST', { version }),
    ),
  workbenchAnnotations: (session: string, id: string, signal?: AbortSignal) =>
    apiJson<ApiResults['workbenchAnnotations']>(
      `${workbenchBase(session)}/${encodeURIComponent(id)}/annotations`,
      { signal },
    ),
  workbenchAnnotate: (
    session: string,
    id: string,
    body: {
      page: number;
      anchor?: string;
      text: string;
    },
  ) =>
    apiJson<ApiResults['workbenchAnnotation']>(
      `${workbenchBase(session)}/${encodeURIComponent(id)}/annotations`,
      jsonBody('POST', body),
    ),
  workbenchChangeRequest: (session: string, id: string, annotationId: string) =>
    apiJson<ApiResults['workbenchChangeRequest']>(
      `${workbenchBase(session)}/${encodeURIComponent(id)}/annotations/${encodeURIComponent(annotationId)}/request`,
      { method: 'POST' },
    ),
  workbenchPdfOperations: (session: string, id: string, operations: Record<string, unknown>) =>
    apiJson<ApiResults['workbenchFile']>(
      `${workbenchBase(session)}/${encodeURIComponent(id)}/pdf-operations`,
      jsonBody('POST', operations),
      60000,
    ),
  workProducts: (session: string, signal?: AbortSignal) =>
    apiJson<ApiResults['workProducts']>(`${sessionBase(session)}/products`, { signal }),
  productPreview: (session: string, id: string, signal?: AbortSignal) =>
    apiJson<ApiResults['productPreview']>(
      `${sessionBase(session)}/products/${encodeURIComponent(id)}/preview`,
      { signal },
    ),
  generateWalkthrough: (session: string) =>
    apiJson<ApiResults['generateWalkthrough']>(`${sessionBase(session)}/products/walkthrough`, {
      method: 'POST',
    }),
  artifactComments: (session: string, id: string, signal?: AbortSignal) =>
    apiJson<ApiResults['artifactComments']>(
      `${sessionBase(session)}/products/${encodeURIComponent(id)}/comments`,
      { signal },
    ),
  addArtifactComment: (
    session: string,
    id: string,
    body: {
      anchor?: string;
      quote?: string;
      body: string;
    },
  ) =>
    apiJson<ApiResults['artifactComment']>(
      `${sessionBase(session)}/products/${encodeURIComponent(id)}/comments`,
      jsonBody('POST', body),
    ),
  deleteArtifactComment: (session: string, id: string, commentId: string) =>
    apiJson<null>(
      `${sessionBase(session)}/products/${encodeURIComponent(id)}/comments/${encodeURIComponent(commentId)}`,
      { method: 'DELETE' },
    ),
  submitArtifactComments: (session: string, id: string) =>
    apiJson<ApiResults['submitArtifactComments']>(
      `${sessionBase(session)}/products/${encodeURIComponent(id)}/comments/submit`,
      { method: 'POST' },
    ),
  skillDrafts: (session: string, signal?: AbortSignal) =>
    apiJson<ApiResults['skillDrafts']>(`${sessionBase(session)}/skill-drafts`, { signal }),
  decideSkill: (session: string, id: string, action: string, version: number) =>
    apiJson<ApiResults['decideSkill']>(
      `${sessionBase(session)}/skill-drafts/${encodeURIComponent(id)}/${action}`,
      jsonBody('POST', { version }),
    ),
  downloadProduct: async (session: string, id: string, signal?: AbortSignal) => {
    const response = await apiFetch(
      `${sessionBase(session)}/products/${encodeURIComponent(id)}/download`,
      { signal },
    );
    if (!response.ok) throw await readApiError(response, `下载失败（${response.status}）`);
    return response.blob();
  },
  recurring: () => apiJson<ApiResults['recurring']>('/api/automation/series'),
  createRecurring: (body: { task: ScheduleInput; cron: string; misfire: string }) =>
    apiJson<ApiResults['createRecurring']>('/api/automation/series', jsonBody('POST', body)),
  controlRecurring: (
    id: string,
    body: {
      action: string;
      version: number;
    },
  ) =>
    apiJson<ApiResults['controlRecurring']>(
      `/api/automation/series/${encodeURIComponent(id)}`,
      jsonBody('POST', body),
    ),
  scheduleTimes: (body: { localTime: string; timezone: string; cron?: string }) =>
    apiJson<ApiResults['scheduleTimes']>('/api/automation/times', jsonBody('POST', body)),
  templates: () => apiJson<ApiResults['templates']>('/api/automation/templates'),
  saveTemplate: (body: {
    id?: string | null;
    version: number;
    name: string;
    task: ScheduleDraft;
  }) => apiJson<ApiResults['saveTemplate']>('/api/automation/templates', jsonBody('POST', body)),
  deleteTemplate: (id: string, version: number) =>
    apiJson<ApiResults['deleteTemplate']>(
      `/api/automation/templates/${encodeURIComponent(id)}?version=${version}`,
      { method: 'DELETE' },
    ),
  searchMessages: ({
    q = '',
    sessionId = '',
    saved = false,
    offset = 0,
    role = '',
    projectId = '',
  }: {
    q?: string;
    sessionId?: string;
    saved?: boolean;
    offset?: number;
    role?: '' | 'user' | 'assistant';
    projectId?: string;
  }) => {
    const params = new URLSearchParams({
      q,
      sessionId,
      saved: String(saved),
      offset: String(offset),
    });
    if (role) params.set('role', role);
    if (projectId) params.set('projectId', projectId);
    return apiJson<ApiResults['searchMessages']>('/api/library/search?' + params);
  },
  bookmarks: (session: string) =>
    apiJson<ApiResults['bookmarks']>(`/api/library/${encodeURIComponent(session)}/bookmarks`),
  saveBookmark: (session: string, sequence: number) =>
    apiJson<ApiResults['saveBookmark']>(
      `/api/library/${encodeURIComponent(session)}/bookmarks/${sequence}`,
      { method: 'PUT' },
    ),
  deleteBookmark: (session: string, sequence: number) =>
    apiJson<ApiResults['deleteBookmark']>(
      `/api/library/${encodeURIComponent(session)}/bookmarks/${sequence}`,
      { method: 'DELETE' },
    ),
  saveBlockBookmark: (session: string, blockId: string) =>
    apiJson<ApiResults['saveBookmark']>(
      `/api/library/${encodeURIComponent(session)}/bookmarks/blocks/${encodeURIComponent(blockId)}`,
      { method: 'PUT' },
    ),
  deleteBlockBookmark: (session: string, blockId: string) =>
    apiJson<ApiResults['deleteBookmark']>(
      `/api/library/${encodeURIComponent(session)}/bookmarks/blocks/${encodeURIComponent(blockId)}`,
      { method: 'DELETE' },
    ),
  deliverySettings: () => apiJson<ApiResults['deliverySettings']>('/api/deliveries/settings'),
  saveDeliverySettings: (
    body: Pick<S.DeliveryServiceSettings, 'version' | 'desktop' | 'webhookUrl'>,
  ) =>
    apiJson<ApiResults['saveDeliverySettings']>('/api/deliveries/settings', jsonBody('PUT', body)),
  deliveries: () => apiJson<ApiResults['deliveries']>('/api/deliveries'),
  claimDelivery: () =>
    apiJson<ApiResults['claimDelivery']>('/api/deliveries/claim', { method: 'POST' }),
  deliveryReceipt: (
    id: string,
    body: {
      lease: string;
      success: boolean;
      error?: string;
    },
  ) =>
    apiJson<ApiResults['deliveryReceipt']>(
      `/api/deliveries/${encodeURIComponent(id)}/receipt`,
      jsonBody('POST', body),
    ),
  retryDelivery: (id: string, version: number) =>
    apiJson<ApiResults['retryDelivery']>(
      `/api/deliveries/${encodeURIComponent(id)}/retry`,
      jsonBody('POST', { version }),
    ),
  voiceSettings: () => apiJson<ApiResults['voiceSettings']>('/api/voice/settings'),
  saveVoiceSettings: (body: Update<S.VoiceServiceUpdate>) =>
    apiJson<ApiResults['saveVoiceSettings']>('/api/voice/settings', jsonBody('PUT', body)),
  transcribeVoice: (blob: Blob, signal?: AbortSignal, context?: VoiceDictationContext) => {
    const body = new FormData();
    body.append('file', blob, voiceFilename(blob.type));
    if (context?.terms?.length) body.append('terms', JSON.stringify(context.terms));
    if (context?.recentContext?.trim()) body.append('recentContext', context.recentContext.trim());
    if (context?.cursorText?.trim()) body.append('cursorText', context.cursorText.trim());
    return apiJson<
      ApiResults['transcribeVoice'] & {
        rawText?: string;
        contextApplied?: string;
      }
    >('/api/voice/transcriptions', { method: 'POST', body, signal }, 75000);
  },
  correctVoiceText: (
    payload: {
      text: string;
      terms?: string[];
      cursorText?: string;
      recentContext?: string;
    },
    signal?: AbortSignal,
  ) =>
    apiJson<{
      text: string;
      rawText?: string;
      changed?: string;
    }>('/api/voice/correct', { ...jsonBody('POST', payload), signal }, 10000),
};
