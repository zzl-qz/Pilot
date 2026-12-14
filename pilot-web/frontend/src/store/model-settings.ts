import type { StoreContext, StoreSlice } from './context.js';
import type { StoreState } from '../types/store.js';
import type { ApiResults } from '../types/api.js';
import { humanizeError } from '../lib/errors.js';
import { api } from '../api.js';
import { normalizePermission, permissionLabel } from '../lib/permission.js';
import { describeModelSaved } from '../lib/model-settings.js';

interface SettingsSequenceTracker {
  nextLoadSequence: (key: string) => number;
  isLoadSequenceCurrent: (key: string, seq: number) => boolean;
}

let fallbackSettingsSequence = 0;
function applySettings(draft: StoreState, data: ApiResults['settings'] | null) {
  draft.settingsData = data;
  if (data?.permissionMode) draft.permissionMode = normalizePermission(data.permissionMode);
  if (typeof data?.completionChecks === 'boolean') draft.completionChecks = data.completionChecks;
  if (typeof data?.planApprovalBeforeEdit === 'boolean') draft.planApprovalBeforeEdit = data.planApprovalBeforeEdit;
  if (typeof data?.sandboxEnabled === 'boolean') draft.sandboxEnabled = data.sandboxEnabled;
  if (typeof data?.sandboxMode === 'string' && data.sandboxMode) draft.sandboxMode = data.sandboxMode;
  if (typeof data?.sandboxStatus === 'string') draft.sandboxStatus = data.sandboxStatus;
  draft.modelOptions = Array.isArray(data?.modelOptions) ? data.modelOptions : [];
}

export function createModelSettingsActions({ set, get }: StoreContext, tracker?: SettingsSequenceTracker): StoreSlice<'loadSettings' | 'savePermissionMode' | 'saveCompletionChecks' | 'savePlanApproval' | 'saveSandboxEnabled' | 'saveSandboxMode' | 'beginSessionModeLoad' | 'finishSessionModeLoad' | 'loadSessionSandboxMode' | 'saveSessionSandboxMode' | 'loadSessionPermissionMode' | 'saveSessionPermissionMode' | 'saveBudgetSettings' | 'clearModelKey' | 'resetModelFeedback' | 'saveModel' | 'probeModels'> {
  const nextSettingsSeq = () => tracker ? tracker.nextLoadSequence('settings') : ++fallbackSettingsSequence;
  const isSettingsCurrent = (seq: number) => tracker ? tracker.isLoadSequenceCurrent('settings', seq) : seq === fallbackSettingsSequence;
  /** 会话级模式的两个请求并行在途，按会话计数，最后一个回来才算就绪。 */
  let sessionModePending = new Map<string, number>();
  async function saveBooleanSetting(
    field: 'completionChecks' | 'planApprovalBeforeEdit',
    enabled: boolean,
    request: (next: boolean) => Promise<ApiResults['settings'] | null>,
    messages: { unconfirmed: string; enabled: string; disabled: string; failure: string }
  ) {
    const next = Boolean(enabled);
    nextSettingsSeq();
    try {
      const data = await request(next);
      const saved = data?.[field];
      if (typeof saved !== 'boolean') {
        throw new Error(messages.unconfirmed);
      }
      nextSettingsSeq();
      set((draft) => {
        draft[field] = saved;
        if (draft.settingsData) draft.settingsData[field] = saved;
      });
      get().showNotice(saved ? messages.enabled : messages.disabled);
      return true;
    } catch (error) {
      get().showNotice(messages.failure + humanizeError(error).message);
      return false;
    }
  }
  return {
    /* ---------- 设置 ---------- */
    async loadSettings() {
      const sequence = nextSettingsSeq();
      try {
        const data = await api.settings();
        if (!isSettingsCurrent(sequence) || get().modelSave.busy) return;
        set((draft) => {
          applySettings(draft, data);
        });
      } catch (settingsError) {
        console.debug('[settings-load]', settingsError);
      }
    },
    async savePermissionMode(mode) {
      const next = normalizePermission(mode);
      nextSettingsSeq();
      try {
        const data = await api.savePermissionMode(next);
        nextSettingsSeq();
        set((draft) => {
          draft.permissionMode = normalizePermission(data?.permissionMode || next);
          // 「能力」页签里的权限档位跟着变，别让面板显示旧值
          if (draft.capabilities) {
            draft.capabilities.permissionMode = draft.permissionMode;
          }
          // 配置页里当前选中的卡片也要跟着变（原来只改了 store，卡片仍高亮旧值）
          if (draft.settingsData) {
            draft.settingsData.permissionMode = draft.permissionMode;
          }
        });
        get().showNotice('权限模式已切换为「' + permissionLabel(next) + '」');
      } catch (error) {
        get().showNotice('保存权限模式失败：' + humanizeError(error).message);
      }
    },
    saveCompletionChecks(enabled) {
      return saveBooleanSetting('completionChecks', enabled, api.saveCompletionChecks, {
        unconfirmed: '无法确认严格收尾门禁状态，请刷新设置核对',
        enabled: '严格收尾门禁已开启，对后续对话立即生效',
        disabled: '严格收尾门禁已关闭，恢复默认对话模式',
        failure: '保存严格收尾门禁失败：'
      });
    },
    savePlanApproval(enabled) {
      return saveBooleanSetting('planApprovalBeforeEdit', enabled, api.savePlanApproval, {
        unconfirmed: '无法确认编码前计划审批状态，请刷新设置核对',
        enabled: '编码前计划审批已开启，修改代码前将先提交方案审批',
        disabled: '编码前计划审批已关闭，恢复默认智能直行模式',
        failure: '保存编码前计划审批失败：'
      });
    },
    async saveSandboxMode(mode) {
      const next = String(mode || '').trim().toUpperCase();
      if (!next) return false;
      nextSettingsSeq();
      try {
        const data = await api.saveSandboxMode(next);
        if (typeof data?.sandboxMode !== 'string' || !data.sandboxMode) {
          throw new Error('无法确认命令沙箱模式，请刷新设置核对');
        }
        const saved = data.sandboxMode;
        nextSettingsSeq();
        set((draft) => {
          draft.sandboxMode = saved;
          if (typeof data.sandboxEnabled === 'boolean') draft.sandboxEnabled = data.sandboxEnabled;
          if (typeof data.sandboxStatus === 'string') draft.sandboxStatus = data.sandboxStatus;
          if (draft.settingsData) {
            draft.settingsData.sandboxMode = saved;
            if (typeof data.sandboxEnabled === 'boolean') draft.settingsData.sandboxEnabled = data.sandboxEnabled;
            if (typeof data.sandboxStatus === 'string') draft.settingsData.sandboxStatus = data.sandboxStatus;
          }
        });
        get().showNotice(saved === 'DANGER_FULL_ACCESS'
          ? '命令沙箱已设为「完全访问」，后续命令直接在本机执行'
          : '命令沙箱模式已更新，后续命令按新模式执行');
        return true;
      } catch (error) {
        get().showNotice('保存命令沙箱模式失败：' + humanizeError(error).message);
        return false;
      }
    },
    async saveSandboxEnabled(enabled) {
      const next = Boolean(enabled);
      nextSettingsSeq();
      try {
        const data = await api.saveSandboxEnabled(next);
        if (typeof data?.sandboxEnabled !== 'boolean') {
          throw new Error('无法确认命令沙箱开关状态，请刷新设置核对');
        }
        const saved = data.sandboxEnabled;
        nextSettingsSeq();
        set((draft) => {
          draft.sandboxEnabled = saved;
          if (typeof data.sandboxMode === 'string' && data.sandboxMode) draft.sandboxMode = data.sandboxMode;
          if (typeof data.sandboxStatus === 'string') draft.sandboxStatus = data.sandboxStatus;
          if (draft.settingsData) {
            draft.settingsData.sandboxEnabled = saved;
            if (typeof data.sandboxMode === 'string' && data.sandboxMode) draft.settingsData.sandboxMode = data.sandboxMode;
            if (typeof data.sandboxStatus === 'string') draft.settingsData.sandboxStatus = data.sandboxStatus;
          }
        });
        get().showNotice(saved ? '命令沙箱已开启，后续命令将在受限沙箱中执行' : '命令沙箱已关闭，后续命令直接在本机执行');
        return true;
      } catch (error) {
        get().showNotice('保存命令沙箱开关失败：' + humanizeError(error).message);
        return false;
      }
    },
    beginSessionModeLoad(sessionId: string) {
      sessionModePending.set(sessionId, (sessionModePending.get(sessionId) ?? 0) + 1);
      // 换了会话就必须重新等一轮：上一会话的「已就绪」不能替新会话作证。
      if (get().sessionSettingsSessionId === sessionId && get().sessionSettingsLoading) return;
      set((draft) => {
        draft.sessionSettingsSessionId = sessionId;
        draft.sessionSettingsLoading = true;
      });
    },
    finishSessionModeLoad(sessionId: string) {
      const remaining = Math.max(0, (sessionModePending.get(sessionId) ?? 1) - 1);
      if (remaining) sessionModePending.set(sessionId, remaining);
      else sessionModePending.delete(sessionId);
      if (remaining) return;
      // 已经被切走：现在的 loading 属于新会话，不能替它揭开。
      if (get().sessionId !== sessionId || get().sessionSettingsSessionId !== sessionId) return;
      set((draft) => {
        draft.sessionSettingsLoading = false;
      });
    },
    async loadSessionSandboxMode() {
      const sessionId = get().sessionId;
      if (!sessionId) return;
      const epoch = get().sessionEpoch;
      get().beginSessionModeLoad(sessionId);
      try {
        const data = await api.sessionSandboxMode(sessionId);
        if (!data) return;
        // 慢请求可能在用户切走之后才回来，落到新会话上就是越权档位。
        if (get().sessionId !== sessionId || get().sessionEpoch !== epoch) return;
        set((draft) => {
          draft.sessionSandboxMode = data.sandboxMode;
          draft.sessionSandboxSource = data.source;
        });
      } catch (error) {
        console.debug('[session-sandbox]', error);
      } finally {
        get().finishSessionModeLoad(sessionId);
      }
    },
    async saveSessionSandboxMode(mode) {
      const sessionId = get().sessionId;
      if (!sessionId) {
        get().showNotice('先打开一个对话，再设置会话级沙箱模式');
        return false;
      }
      const epoch = get().sessionEpoch;
      const next = mode == null ? null : String(mode).trim().toUpperCase();
      try {
        const data = await api.saveSessionSandboxMode(sessionId, next);
        if (!data) throw new Error('无法确认会话沙箱模式，请刷新设置核对');
        if (get().sessionId !== sessionId || get().sessionEpoch !== epoch) return true;
        set((draft) => {
          draft.sessionSandboxMode = data.sandboxMode;
          draft.sessionSandboxSource = data.source;
        });
        get().showNotice(next == null ? '已清除当前会话的沙箱模式覆盖' : '当前会话的沙箱模式已更新');
        return true;
      } catch (error) {
        get().showNotice('保存会话沙箱模式失败：' + humanizeError(error).message);
        return false;
      }
    },
    async loadSessionPermissionMode() {
      const sessionId = get().sessionId;
      if (!sessionId) return;
      const epoch = get().sessionEpoch;
      get().beginSessionModeLoad(sessionId);
      try {
        const data = await api.sessionPermissionMode(sessionId);
        if (!data) return;
        if (get().sessionId !== sessionId || get().sessionEpoch !== epoch) return;
        set((draft) => {
          draft.sessionPermissionMode = data.permissionMode;
          draft.sessionPermissionSource = data.source;
        });
      } catch (error) {
        console.debug('[session-permission]', error);
      } finally {
        get().finishSessionModeLoad(sessionId);
      }
    },
    async saveSessionPermissionMode(mode) {
      const sessionId = get().sessionId;
      if (!sessionId) {
        get().showNotice('先打开一个对话，再设置会话级权限模式');
        return false;
      }
      const epoch = get().sessionEpoch;
      const next = mode == null ? null : String(mode).trim().toUpperCase();
      try {
        const data = await api.saveSessionPermissionMode(sessionId, next);
        if (!data) throw new Error('无法确认会话权限模式，请刷新设置核对');
        if (get().sessionId !== sessionId || get().sessionEpoch !== epoch) return true;
        set((draft) => {
          draft.sessionPermissionMode = data.permissionMode;
          draft.sessionPermissionSource = data.source;
        });
        return true;
      } catch (error) {
        get().showNotice('保存会话权限模式失败：' + humanizeError(error).message);
        return false;
      }
    },
    async saveBudgetSettings(body) {
      nextSettingsSeq();
      try {
        const data = await api.saveBudgetSettings(body);
        nextSettingsSeq();
        set((draft) => {
          if (data) {
            applySettings(draft, data);
          }
          if (draft.settingsData) {
            if (draft.settingsData.runCostCapUsd == null) {
              draft.settingsData.runCostCapUsd = body.runCostCapUsd;
            }
            if (draft.settingsData.dailyCostCapUsd == null) {
              draft.settingsData.dailyCostCapUsd = body.dailyCostCapUsd;
            }
            if (!data) {
              draft.settingsData.runCostCapUsd = body.runCostCapUsd;
              draft.settingsData.dailyCostCapUsd = body.dailyCostCapUsd;
            }
          }
        });
        get().showNotice('费用预算上限已保存');
        return true;
      } catch (error) {
        get().showNotice('保存预算上限失败：' + humanizeError(error).message);
        return false;
      }
    },
    /** 清除已保存的 API Key（后端独立接口，和「留空表示不改」区分开）。 */
    async clearModelKey() {
      return get().saveModel({}, { clearKey: true });
    },
    resetModelFeedback() {
      if (!get().modelSave.busy) set((draft) => { draft.modelSave = { busy: false, message: '', error: false }; });
    },
    async saveModel(body, { clearKey = false } = {}) {
      // 两个入口共用写入锁：慢请求期间关闭、重开表单也不能重复提交。
      if (get().modelSave.busy) return false;
      nextSettingsSeq();
      set((draft) => { draft.modelSave = { busy: true, message: clearKey ? '正在清除 API Key…' : '正在保存模型配置…', error: false }; });
      try {
        const result = clearKey ? await api.clearModelKey() : await api.saveModel(body);
        if (typeof result?.model !== 'string' || typeof result?.modelEndpoint !== 'string') {
          throw new Error('无法确认保存结果，请重新加载工作台核对配置');
        }
        const message = describeModelSaved(result, {
          clearKey: clearKey || Boolean(body?.clearApiKey),
          keyChanged: Boolean(String(body?.apiKey || '').trim())
        });
        // PUT / DELETE 已返回完整设置，无需等额外 GET 才显示新配置。
        nextSettingsSeq();
        set((draft) => {
          applySettings(draft, result);
          if (draft.capabilities) draft.capabilities.model = result.model;
          draft.modelSave = { busy: false, message, error: false };
        });
        get().showNotice(message);
        return true;
      } catch (error) {
        const message = (clearKey ? '清除失败：' : '保存失败：') + humanizeError(error, { context: 'model', fallback: '无法连接服务，请检查网络后重试' }).message;
        set((draft) => { draft.modelSave = { busy: false, message, error: true }; });
        get().showNotice(message);
        return false;
      }
    },
    async probeModels(body) {
      return api.probeModels(body);
    },
  };
}
