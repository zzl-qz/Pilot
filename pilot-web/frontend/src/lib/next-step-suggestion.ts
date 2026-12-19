export type NextStepSuggestionMode = 'auto' | 'on' | 'off';

export const NEXT_STEP_SUGGESTION_KEY = 'pilot.nextStepSuggestion';

export interface SuggestionSettingsLike {
  model?: string | null;
  modelEndpoint?: string | null;
  modelProvider?: string | null;
}

interface StorageLike {
  getItem?(key: string): string | null;
  setItem?(key: string, value: string): void;
}

export function normalizeNextStepSuggestionMode(raw: unknown): NextStepSuggestionMode {
  const value = String(raw || '').trim().toLowerCase();
  if (value === 'on' || value === 'off') return value;
  return 'auto';
}

export function readNextStepSuggestionMode(storage?: StorageLike | null): NextStepSuggestionMode {
  if (!storage || typeof storage.getItem !== 'function') return 'auto';
  try {
    return normalizeNextStepSuggestionMode(storage.getItem(NEXT_STEP_SUGGESTION_KEY));
  } catch {
    return 'auto';
  }
}

export function writeNextStepSuggestionMode(mode: NextStepSuggestionMode, storage?: StorageLike | null): void {
  if (!storage || typeof storage.setItem !== 'function') return;
  try {
    storage.setItem(NEXT_STEP_SUGGESTION_KEY, mode);
  } catch {
    // 忽略受限存储模式下的写入失败
  }
}

function isLoopbackOrLocalHost(host: string): boolean {
  const clean = host.replace(/^\[|\]$/g, '').toLowerCase();
  return clean === 'localhost' || clean === '127.0.0.1' || clean === '::1' || clean === '0.0.0.0';
}

export function isGenericOrLocalModel(settings?: SuggestionSettingsLike | null): boolean {
  const endpoint = String(settings?.modelEndpoint || '').trim();
  const model = String(settings?.model || '').trim();
  if (endpoint) {
    try {
      const parsed = new URL(endpoint);
      if (parsed.protocol !== 'http:' && parsed.protocol !== 'https:') return true;
      return isLoopbackOrLocalHost(parsed.hostname);
    } catch {
      return true;
    }
  }
  const provider = String(settings?.modelProvider || '').trim().toLowerCase();
  if (provider && provider !== 'auto' && provider !== 'generic') return false;
  return !model;
}

export function shouldFetchNextStepSuggestion(
  mode: NextStepSuggestionMode | undefined,
  settings?: SuggestionSettingsLike | null
): boolean {
  const resolved = normalizeNextStepSuggestionMode(mode);
  if (resolved === 'off') return false;
  if (resolved === 'on') {
    return Boolean(String(settings?.model || '').trim() || String(settings?.modelEndpoint || '').trim());
  }
  return !isGenericOrLocalModel(settings);
}
