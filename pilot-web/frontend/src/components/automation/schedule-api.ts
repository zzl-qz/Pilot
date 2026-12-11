import { useEffect, useState } from 'react';
import { api, apiJson } from '../../api.js';
import type { ModelProfileView, ScheduleDraft } from '../../types/api.js';
import type {
  RecurringScheduleServiceSeries,
  RecurringScheduleServiceTemplate,
  ScheduledTask,
  ScheduleServiceCreate
} from '../../types/server.js';

export type ReasoningEffort = '' | 'low' | 'medium' | 'high' | 'max';

interface ScheduleModelOptions {
  modelProfileId?: string | null;
  reasoningEffort?: string | null;
}

export type ScheduledTaskWithModel = Omit<ScheduledTask, 'modelProfileId' | 'reasoningEffort'> & ScheduleModelOptions;
type ScheduleCreateWithModel = Omit<ScheduleServiceCreate, 'modelProfileId' | 'reasoningEffort'> & ScheduleModelOptions;
export type ScheduleDraftWithModel = Omit<ScheduleDraft, 'modelProfileId' | 'reasoningEffort'> & ScheduleModelOptions;

export type RecurringSeriesWithModel = Omit<RecurringScheduleServiceSeries, 'task' | 'modelProfileId' | 'reasoningEffort'> & ScheduleModelOptions & {
  task?: ScheduleCreateWithModel;
};

export type RecurringTemplateWithModel = Omit<RecurringScheduleServiceTemplate, 'task'> & {
  task: ScheduleCreateWithModel;
};

interface ScheduleUpdateBody {
  modelProfileId: string | null;
  reasoningEffort: string | null;
  runAt?: string | null;
}

interface RecurringUpdateBody {
  version: number;
  task: ScheduleDraftWithModel;
  cron: string;
  misfire: string;
  workspace?: string | null;
  modelProfileId?: string | null;
  reasoningEffort?: string | null;
}

export const REASONING_EFFORT_OPTIONS: readonly (readonly [ReasoningEffort, string])[] = [
  ['', '默认（跟随全局）'],
  ['low', '低（low）'],
  ['medium', '中（medium）'],
  ['high', '高（high）'],
  ['max', '最高（max）']
];

const EFFORT_LABELS: Record<string, string> = {
  low: 'low',
  medium: 'medium',
  high: 'high',
  max: 'max'
};

export function normalizeReasoningEffort(value?: string | null): ReasoningEffort {
  const key = (value ?? '').trim().toLowerCase();
  if (key === 'low' || key === 'medium' || key === 'high' || key === 'max') return key;
  return '';
}

export function modelProfileOptions(
  profiles: readonly ModelProfileView[],
  currentId?: string | null
): readonly (readonly [string, string])[] {
  const options: (readonly [string, string])[] = [['', '默认（跟随全局）']];
  for (const profile of profiles) {
    const activeSuffix = profile.active ? ' · 当前默认' : '';
    options.push([profile.id, `${profile.name}（${profile.model}${activeSuffix}）`]);
  }
  const trimmed = (currentId ?? '').trim();
  if (trimmed && !profiles.some(profile => profile.id === trimmed)) {
    options.push([trimmed, `${trimmed}（未匹配预设）`]);
  }
  return options;
}

export function formatModelSummary(
  modelProfileId: string | null | undefined,
  reasoningEffort: string | null | undefined,
  profiles: readonly ModelProfileView[]
): string | null {
  const parts: string[] = [];
  const profileKey = (modelProfileId ?? '').trim();
  if (profileKey) {
    const matched = profiles.find(profile => profile.id === profileKey);
    parts.push(matched ? `${matched.name} (${matched.model})` : profileKey);
  }
  const effortKey = (reasoningEffort ?? '').trim().toLowerCase();
  if (effortKey) {
    parts.push(`推理 ${EFFORT_LABELS[effortKey] || effortKey}`);
  }
  return parts.length > 0 ? parts.join(' · ') : null;
}

/** 读取模型预设列表；若接口不可用或处于离线/模拟环境则安全退化为空列表。 */
export function useModelProfiles(): ModelProfileView[] {
  const [profiles, setProfiles] = useState<ModelProfileView[]>([]);
  useEffect(() => {
    const controller = new AbortController();
    let active = true;
    api.modelProfiles(controller.signal)
      .then(view => {
        if (active && Array.isArray(view?.profiles)) {
          setProfiles(view.profiles);
        }
      })
      .catch(() => {
        if (active) setProfiles([]);
      });
    return () => {
      active = false;
      controller.abort();
    };
  }, []);
  return profiles;
}

export function updateScheduleOptions(id: string, body: ScheduleUpdateBody) {
  return apiJson<ScheduledTaskWithModel>(`/api/schedules/${encodeURIComponent(id)}`, {
    method: 'PUT',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(body)
  });
}

export function updateRecurringSeries(id: string, body: RecurringUpdateBody) {
  return apiJson<RecurringSeriesWithModel>(`/api/automation/series/${encodeURIComponent(id)}`, {
    method: 'PUT',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(body)
  });
}
