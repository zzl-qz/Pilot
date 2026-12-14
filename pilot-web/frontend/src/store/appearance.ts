import type { StoreContext, StoreSlice } from './context.js';
import type { createStoreRuntime } from './runtime.js';
import type { SafeStorage } from '../lib/safe-storage.js';
import { api } from '../api.js';
import { errorInfo } from '../lib/errors.js';
import { applyDocumentTheme } from '../lib/theme.js';
import {
  MAX_BACKGROUND_UPLOAD_BYTES,
  applyDocumentBackground,
  normalizeBackgroundConfig,
  writeCachedBackground,
} from '../lib/background.js';
import { extractRecommendedAccentFromBlob } from '../lib/background-accent.js';
import { writeNextStepSuggestionMode, type NextStepSuggestionMode } from '../lib/next-step-suggestion.js';
import { writePetEnabled } from '../lib/pet-companion.js';

export function applyTheme(mode: string, accent: string) {
  applyDocumentTheme(mode, accent);
}

export function createAppearanceActions(
  { set, get }: StoreContext,
  { localStore, storeRuntime }: { localStore: SafeStorage; storeRuntime: ReturnType<typeof createStoreRuntime> },
): StoreSlice<
  | 'setTheme'
  | 'setAccent'
  | 'loadBackground'
  | 'updateBackground'
  | 'uploadBackground'
  | 'resetBackground'
  | 'setShowTurnStats'
  | 'setShowChecksSummary'
  | 'setShowPet'
  | 'setShowHypotheses'
  | 'setThreadDensity'
  | 'cycleThreadDensity'
  | 'setNextStepSuggestionMode'
> {
  return {
    setTheme(mode) {
      localStore.setItem('pilot.theme', mode);
      set((draft) => { draft.ui.themeMode = mode; });
      applyTheme(mode, get().ui.accent);
      void globalThis.window?.pilotDesktop?.syncTheme?.(mode)?.catch?.(() => {});
    },
    setAccent(accent) {
      localStore.setItem('pilot.accent', accent);
      set((draft) => { draft.ui.accent = accent; });
      applyTheme(get().ui.themeMode, accent);
    },
    async loadBackground() {
      if (typeof api.appearanceSettings !== 'function') return null;
      const seq = storeRuntime.nextLoadSequence('background');
      try {
        const data = await api.appearanceSettings();
        if (!storeRuntime.isLoadSequenceCurrent('background', seq)) return null;
        const resolved = normalizeBackgroundConfig(data);
        set((draft) => { draft.ui.background = resolved; });
        writeCachedBackground(localStore, resolved);
        applyDocumentBackground(resolved);
        return resolved;
      } catch (loadError) {
        console.debug('[appearance] 读取背景配置失败，保持当前配置', loadError);
        return null;
      }
    },
    async updateBackground(patch, options) {
      const previous = get().ui.background;
      const optimistic = normalizeBackgroundConfig({ ...previous, ...patch });
      set((draft) => { draft.ui.background = optimistic; });
      applyDocumentBackground(optimistic);
      if (options?.persist === false || typeof api.saveAppearanceSettings !== 'function') {
        if (options?.persist === false) writeCachedBackground(localStore, optimistic);
        return true;
      }
      const seq = storeRuntime.nextLoadSequence('background');
      try {
        const saved = await api.saveAppearanceSettings(patch);
        if (!storeRuntime.isLoadSequenceCurrent('background', seq)) return true;
        const resolved = saved && typeof saved === 'object' ? normalizeBackgroundConfig(saved) : optimistic;
        set((draft) => { draft.ui.background = resolved; });
        writeCachedBackground(localStore, resolved);
        applyDocumentBackground(resolved);
        return true;
      } catch (saveError) {
        if (storeRuntime.isLoadSequenceCurrent('background', seq)) {
          set((draft) => { draft.ui.background = previous; });
          applyDocumentBackground(previous);
        }
        get().showNotice(`保存背景设置失败：${errorInfo(saveError).message || '请稍后重试'}`);
        return false;
      }
    },
    async uploadBackground(file) {
      if (!file || file.size <= 0) return { ok: false, error: '请选择有效的图片文件' };
      if (file.size > MAX_BACKGROUND_UPLOAD_BYTES) {
        return { ok: false, error: '图片大小超过 10 MB 上限，请换一张较小的图片' };
      }
      const allowedMimes = new Set(['image/png', 'image/jpeg', 'image/webp', 'image/gif']);
      const normalizedType = (file.type || '').toLowerCase();
      const validType = normalizedType ? allowedMimes.has(normalizedType) : /\.(png|jpe?g|webp|gif)$/i.test(file.name || '');
      if (!validType) return { ok: false, error: '仅支持 PNG、JPEG、WebP 或 GIF 格式的图片' };
      const seq = storeRuntime.nextLoadSequence('background');
      try {
        const recommendedAccent = await extractRecommendedAccentFromBlob(file);
        const saved = await api.uploadAppearanceBackground(file, recommendedAccent || undefined);
        const resolved = normalizeBackgroundConfig(saved);
        if (storeRuntime.isLoadSequenceCurrent('background', seq)) {
          set((draft) => { draft.ui.background = resolved; });
          writeCachedBackground(localStore, resolved);
          applyDocumentBackground(resolved);
        }
        return { ok: true, config: resolved };
      } catch (uploadError) {
        const message = errorInfo(uploadError).message || '上传背景图片失败';
        get().showNotice(`上传背景失败：${message}`);
        return { ok: false, error: message };
      }
    },
    async resetBackground() {
      const previous = get().ui.background;
      const seq = storeRuntime.nextLoadSequence('background');
      try {
        const saved = typeof api.deleteAppearanceBackground === 'function'
          ? await api.deleteAppearanceBackground()
          : null;
        const resolved = normalizeBackgroundConfig(saved);
        if (storeRuntime.isLoadSequenceCurrent('background', seq)) {
          set((draft) => { draft.ui.background = resolved; });
          writeCachedBackground(localStore, resolved);
          applyDocumentBackground(resolved);
        }
        return true;
      } catch (resetError) {
        if (storeRuntime.isLoadSequenceCurrent('background', seq)) {
          set((draft) => { draft.ui.background = previous; });
          applyDocumentBackground(previous);
        }
        get().showNotice(`恢复默认背景失败：${errorInfo(resetError).message || '请稍后重试'}`);
        return false;
      }
    },
    setShowTurnStats(show) {
      localStore.setItem('pilot.showTurnStats', show ? '1' : '0');
      set((draft) => { draft.ui.showTurnStats = show; });
    },
    setShowChecksSummary(show) {
      localStore.setItem('pilot.showChecksSummary', show ? '1' : '0');
      set((draft) => { draft.ui.showChecksSummary = show; });
    },
    setShowPet(show) {
      writePetEnabled(show, localStore);
      set((draft) => { draft.ui.showPet = show; });
    },
    setShowHypotheses(show) {
      localStore.setItem('pilot.showHypotheses', show ? '1' : '0');
      set((draft) => { draft.ui.showHypotheses = show; });
    },
    setThreadDensity(density) {
      const next = density === 'thinking' || density === 'verbose' ? density : 'normal';
      localStore.setItem('pilot.threadDensity', next);
      set((draft) => { draft.ui.threadDensity = next; });
    },
    cycleThreadDensity() {
      const current = get().ui.threadDensity || 'normal';
      let next: 'normal' | 'thinking' | 'verbose' = 'normal';
      if (current === 'normal') next = 'thinking';
      else if (current === 'thinking') next = 'verbose';
      get().setThreadDensity(next);
      return next;
    },
    setNextStepSuggestionMode(mode: NextStepSuggestionMode) {
      const normalized = mode === 'on' || mode === 'off' ? mode : 'auto';
      writeNextStepSuggestionMode(normalized, localStore);
      set((draft) => { draft.ui.nextStepSuggestionMode = normalized; });
    },
  };
}
