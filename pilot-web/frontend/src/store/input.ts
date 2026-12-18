import type { StoreContext, StoreSlice } from './context.js';
import { attachmentBatchError, requireAttachmentLimits } from '../lib/attachments/attachments.js';
import type { InputMessage, WorkspaceConflictInfo } from '../types/api.js';
import { humanizeError } from '../lib/errors.js';
import { EFFORT_LABELS, isModelConfigured } from '../lib/model-settings.js';
import { submissions } from '../lib/submissions.js';
import { api, apiFetch } from '../api.js';
import { appendUserRow } from '../thread-reducer.js';
import { rememberInput } from '../lib/input-history.js';
import { dropDraft, readDraft } from '../lib/drafts.js';
import { DEFAULT_SKILL_CONTENT, resolveSkillCommand, toSkillCommands } from '../lib/skills.js';
import { hasAnyLeadingComposableMode, hasLeadingComposableMode, parseSlashCommand } from '../lib/commands.js';
import { sameUserInput } from '../thread-utils.js';
import { DRAFT_STORAGE } from '../lib/drafts.js';

export function createInputActions({ set, get }: StoreContext): StoreSlice<'registerComposer' | 'modelReady' | 'submitInput' | 'composerApi'> {
  return {
    /* ---------- 输入 / 运行控制 ---------- */
    registerComposer(apiBridge) {
      // state 被 immer 冻结，必须走 set 更新，不能直接赋值
      set((draft) => { draft.composerApi = apiBridge; });
    },
    composerApi: null,

    modelReady() {
      const state = get();
      if (state.modelSave.busy) {
        state.showNotice('模型配置保存中，请稍候再发送；当前草稿已保留。');
        return false;
      }
      const settings = state.settingsData;
      // 仅当设置已返回显式模型配置字段且尚未配置完成时才拦截，避免阻塞尚未拉回设置的冷启动或测试桩。
      if (settings && (settings.model !== undefined || settings.modelApiKeySet !== undefined) && !isModelConfigured(settings)) {
        state.showNotice('请先配置对话模型后再发送，当前输入已保留。', {
          label: '去模型设置',
          onAction: () => get().setUi({ settingsOpen: true, settingsSection: 'model' })
        });
        return false;
      }
      return true;
    },

    async submitInput(text, attachments, imagePositions, options) {
      const trimmed = String(text || '').trim();
      const hasAttachments = Boolean(attachments?.length);
      if (!trimmed && !hasAttachments) {
        return false;
      }
      // 技能指令遮蔽同名内置指令：先检查是否命中用户/项目技能
      const skillCall = resolveSkillCommand(text, toSkillCommands(get().skills || []));
      const slashCall = skillCall ? null : parseSlashCommand(trimmed);

      if (slashCall?.command === '/compact') {
        if (hasAttachments) {
          get().showNotice('压缩上下文不支持附带附件，请先移除附件后再执行 /compact。');
          return false;
        }
        if (!get().sessionId) {
          get().showNotice('当前尚无会话内容可压缩');
          return true;
        }
        if (get().compactingContext) {
          get().showNotice('上下文正在压缩中，请稍候。');
          return true;
        }
        const compacted = await get().compactContext(slashCall.args || undefined);
        if (compacted) {
          get().showNotice(slashCall.args ? '已按保留重点完成上下文压缩' : '已完成上下文压缩');
        }
        return true;
      }
      if (slashCall?.command === '/schedule' && !slashCall.args && !hasAttachments) {
        get().setUi({ schedulesOpen: true, scheduleDraft: null });
        return true;
      }
      if (slashCall?.command === '/plan' && !slashCall.args && !hasAttachments) {
        get().setUi({ executionMode: 'plan' });
        get().showNotice('已切换至只读规划模式，可继续描述要规划的任务');
        return true;
      }
      let messageEffort: string | undefined;
      let messageTask: string | undefined;
      if (slashCall?.command === '/effort') {
        const [level] = slashCall.args.split(/\s+/, 1);
        const requested = level.toLowerCase();
        if (!['default', 'auto', 'none'].includes(requested) && !Object.hasOwn(EFFORT_LABELS, requested)) {
          get().showNotice(`请输入 /effort auto 或选择档位 ${Object.keys(EFFORT_LABELS).join('、')}，后面可加任务正文。`);
          return false;
        }
        messageEffort = requested === 'none' ? 'off' : requested;
        if (requested === 'auto' || requested === 'default') messageEffort = '';
        const task = slashCall.args.slice(level.length).trim();
        if (!task) {
          if (hasAttachments) {
            get().showNotice('请在推理档位后补充任务正文，或移除附件后再设置档位。');
            return false;
          }
          get().setUi({ reasoningEffort: messageEffort });
          get().showNotice(messageEffort ? `已请求推理力度 ${messageEffort}，可用档位取决于模型与端点。` : '已恢复跟随模型设置');
          return true;
        }
        messageTask = task;
      }
      if (slashCall?.command === '/btw' && !hasAttachments) {
        if (!slashCall.args) {
          void get().createSideChat();
          get().showNotice('已打开旁路只读问答，不会打断当前主任务');
          return true;
        }
        const activeSessionId = get().sessionId;
        if (activeSessionId) {
          try {
            // 走 apiFetch：令牌轮换后的 403 会自动刷新并重放，否则旁路问答会直接报错中断。
            const resp = await apiFetch(`/api/sessions/${encodeURIComponent(activeSessionId)}/btw`, {
              method: 'POST',
              headers: { 'Content-Type': 'application/json' },
              body: JSON.stringify({ content: slashCall.args, reasoningEffort: get().ui.reasoningEffort || undefined })
            });
            if (!resp.ok) {
              const errData = await resp.json().catch(() => ({}));
              throw new Error(errData?.message || `HTTP ${resp.status}`);
            }
            const data = await resp.json() as { sideSessionId?: string };
            if (data.sideSessionId) {
              set((draft) => {
                if (!draft.sideChats.items.some((item) => item.id === data.sideSessionId)) {
                  draft.sideChats.items.push({
                    id: data.sideSessionId!,
                    parentId: activeSessionId,
                    title: '旁路追问',
                    workspace: draft.workspace || null,
                    projectId: draft.currentProjectId || null
                  });
                }
                draft.sideChats.activeId = data.sideSessionId!;
                draft.ui.inspectorOpen = true;
                draft.ui.inspectorTab = 'chat';
              });
              get().showNotice('已在旁路只读通道开始回答，不影响当前主任务');
              return true;
            }
          } catch (error) {
            get().showNotice('旁路追问失败：' + humanizeError(error).message);
            return false;
          }
        }
      }

      if (!get().modelReady()) return false;
      const ownerEpoch = get().sessionEpoch;
      let attachmentBudget = get().settingsData?.attachmentLimits;
      if (attachments?.length) {
        try {
          const settings = get().settingsData || await api.settings();
          attachmentBudget = requireAttachmentLimits(settings?.attachmentLimits);
          const error = attachmentBatchError(attachments, attachmentBudget);
          if (error) throw new Error(error);
        } catch (error) {
          get().showNotice('无法发送附件：' + humanizeError(error).message);
          return false;
        }
      }
      if (get().sessionEpoch !== ownerEpoch) return false;
      // 草稿态：第一条消息触发创建会话，标题由服务端统一生成。
      let sessionId = get().sessionId;
      if (!sessionId) {
        try {
          sessionId = await get().ensureSession();
        } catch (error) {
          get().showNotice('创建对话失败：' + humanizeError(error).message);
          return false;
        }
        if (!sessionId || get().sessionEpoch !== ownerEpoch) {
          return false;
        }
      }
      // 创建会话是异步的，期间可能开始切换模型；发送前再次确认配置已保存。
      if (!get().modelReady()) return false;
      // /技能名 参数 → 服务端期望 content=参数 + skill=技能名；内置模式命令走对应路由
      let payloadContent: string;
      let mode = options?.mode ?? (get().ui.executionMode === 'plan' ? 'plan' : 'act');
      if (skillCall) {
        if (skillCall.skill.toLowerCase() === 'ego-browser') {
          mode = options?.mode ?? 'act';
        }
        payloadContent = skillCall.args || DEFAULT_SKILL_CONTENT;
      } else if (slashCall?.command === '/plan') {
        get().setUi({ executionMode: 'plan' });
        mode = options?.mode ?? 'plan';
        payloadContent = slashCall.args;
      } else if (slashCall?.command === '/schedule' && slashCall.args) {
        payloadContent = `请帮我创建或规划以下定时任务，并在确认时间表达式、工作区与执行要求后完成配置：${slashCall.args}`;
      } else if (slashCall?.command === '/grill-me') {
        mode = options?.mode ?? 'plan';
        payloadContent = text;
      } else if (slashCall?.command === '/goal' || slashCall?.command === '/browser'
        || slashCall?.command === '/ego-browser' || slashCall?.command === '/boost'
        || slashCall?.command === '/swarm' || slashCall?.command === '/teamwork') {
        mode = options?.mode ?? 'act';
        payloadContent = text;
      } else {
        payloadContent = messageTask ?? text;
        if (!options?.mode && hasAnyLeadingComposableMode(payloadContent)) {
          mode = 'act';
        }
      }
      const body: InputMessage = { content: payloadContent, attachments: attachments || [], imagePositions: imagePositions || [], mode };
      const uiEffort = messageEffort ?? get().ui.reasoningEffort;
      if (uiEffort) {
        body.reasoningEffort = uiEffort;
      }
      if (slashCall?.command === '/boost' || hasLeadingComposableMode(payloadContent, '/boost')) {
        body.boost = true;
      }
      if (skillCall) {
        body.skill = skillCall.skill;
      }
      if (options?.conflictPolicy) {
        body.conflictPolicy = options.conflictPolicy;
      }
      const requestBudget = attachmentBudget?.maxRequestBytes;
      if (requestBudget && new TextEncoder().encode(JSON.stringify(body)).length > requestBudget) {
        get().showNotice('消息正文和附件合计超过请求预算，请减少内容后重试。');
        return false;
      }
      const pendingKey = `pending:${Date.now()}:${Math.random()}`;
      const queueInstead = get().running || options?.conflictPolicy === 'queue';
      const optimisticQueueIndex = queueInstead ? get().queueEntries.length : -1;
      const remembered = rememberInput(DRAFT_STORAGE, sessionId, text);
      // 0ms 乐观渲染：不等 /api/submissions/token 和 /messages 往返就先反馈到界面，失败时回滚
      if (!queueInstead) {
        set((draft) => {
          draft.pendingInputs.push(payloadContent);
          appendUserRow(draft, payloadContent, null, { attachments, imagePositions, pendingKey });
          draft.ui.bottomSignal += 1;
          if (remembered) {
            draft.inputHistory = remembered;
            draft.inputHistoryIndex = -1;
            draft.inputHistoryDraft = '';
          }
        });
      } else {
        set((draft) => {
          draft.queue.push(payloadContent);
          draft.queueEntries.push({
            content: payloadContent,
            text: payloadContent,
            attachments: (attachments || []).map((item) => ({
              name: item.name,
              mimeType: item.mimeType,
              size: item.size,
              dataBase64: item.dataBase64,
              url: item.url,
              path: item.path
            })),
            imagePositions: imagePositions || [],
            mode,
            skill: skillCall?.skill || ''
          });
          if (remembered) {
            draft.inputHistory = remembered;
            draft.inputHistoryIndex = -1;
            draft.inputHistoryDraft = '';
          }
        });
      }
      const rollbackOptimistic = () => {
        if (get().sessionId !== sessionId || get().sessionEpoch !== ownerEpoch) return;
        set((draft) => {
          if (!queueInstead) {
            const index = draft.thread.rows.findIndex(row => row.key === pendingKey && (!('sequence' in row) || row.sequence == null));
            if (index >= 0) {
              draft.thread.rows.splice(index, 1);
              const pending = draft.pendingInputs.findIndex(item => sameUserInput(item, payloadContent));
              if (pending >= 0) draft.pendingInputs.splice(pending, 1);
            }
          } else if (optimisticQueueIndex >= 0 && draft.queueEntries.length > optimisticQueueIndex
              && (draft.queueEntries[optimisticQueueIndex]?.content === payloadContent)) {
            draft.queueEntries.splice(optimisticQueueIndex, 1);
            draft.queue.splice(optimisticQueueIndex, 1);
          }
        });
      };
      const result = await submissions.submit(sessionId, body, () => {
        return get().sessionEpoch === ownerEpoch && get().sessionId === sessionId && get().modelReady();
      });
      if (result.state === 'accepted') {
        if (result.response?.workspace && get().sessionId === sessionId && get().sessionEpoch === ownerEpoch) {
          const nextWorkspace = result.response.workspace;
          const branch = result.response.worktreeBranch || '';
          set((draft) => {
            draft.workspace = nextWorkspace;
            const listed = draft.sessions.find((item) => item.id === sessionId);
            if (listed) listed.workspace = nextWorkspace;
          });
          get().showNotice(branch ? `已切到独立分支 ${branch} 并行运行` : '已切到独立 worktree 并行运行');
        } else if (options?.conflictPolicy === 'queue' && !result.response?.runId && get().sessionId === sessionId) {
          get().showNotice('已加入等待队列，待当前工作区空闲后自动开始');
        }
        // 接收结果已确定；列表与队列刷新走后台对账，不阻塞发送返回。
        void get().loadSessions().catch(() => get().showNotice('消息已接收，会话列表刷新失败，请稍后刷新。'));
        if ((queueInstead || !result.response?.runId) && get().sessionId === sessionId && get().sessionEpoch === ownerEpoch) {
          void get().loadQueue().catch(() => get().showNotice('消息已接收，队列刷新失败，请稍后刷新。'));
        }
        if (get().sessionId === sessionId && get().sessionEpoch === ownerEpoch && readDraft(DRAFT_STORAGE, sessionId) === text) {
          dropDraft(DRAFT_STORAGE, sessionId);
        }
        return true;
      }
      if (result.state === 'rejected' || result.state === 'blocked') {
        rollbackOptimistic();
        if (result.state === 'rejected' && result.payload && result.payload.code === 'WORKSPACE_BUSY'
            && get().sessionId === sessionId && get().sessionEpoch === ownerEpoch) {
          const conflict = parseWorkspaceConflict(result.payload, result.message || '工作区正被其他会话写入');
          get().setUi({ workspaceConflict: { conflict, text, attachments, imagePositions } });
          return false;
        }
      }
      if (result.message) get().showNotice(result.state === 'rejected' ? '发送失败：' + result.message : result.message);
      return false;
    },


  };
}

function parseWorkspaceConflict(payload: Record<string, unknown>, fallbackMessage: string): WorkspaceConflictInfo {
  return {
    code: String(payload.code || 'WORKSPACE_BUSY'),
    occupantSessionId: String(payload.occupantSessionId || ''),
    occupantSessionTitle: String(payload.occupantSessionTitle || ''),
    occupantRunId: String(payload.occupantRunId || ''),
    workspace: String(payload.workspace || ''),
    gitRepository: payload.gitRepository === true,
    operation: payload.operation === true,
    message: typeof payload.message === 'string' && payload.message.trim() ? payload.message : fallbackMessage
  };
}
