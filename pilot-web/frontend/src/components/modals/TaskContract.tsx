import type * as S from '../../types/server.js';
import { useEffect, useState } from 'react';
import { TextArea } from '@astryxdesign/core/TextArea';
import { TextInput } from '@astryxdesign/core/TextInput';
import { useStore } from '../../store.js';
import { ActionButton } from '../ui/ActionButton.js';
import { StatusPill, type StatusPillTone } from '../ui/StatusPill.js';
import { verificationLabel, verificationHint, verificationTone, verificationNeedsRerun } from '../../lib/verification/run.js';
import { reverifyPrompt } from '../../lib/verification/products.js';
import { splitAttachmentMarkers } from '../../lib/attachments/attachments.js';

/** 任务契约状态 → 中文（与旧版 renderTaskContract 的映射一致）。 */
const TASK_STATUS_LABELS: Record<string, string> = {
  ACTIVE: '执行中', RUNNING: '执行中', WAITING_APPROVAL: '等待批准',
  PAUSED: '已暂停', INTERRUPTED: '已中断', CANCELLED: '已取消',
  AWAITING_REVIEW: '待验收', COMPLETED: '已验收', FAILED: '待处理',
  BLOCKED: '遇到阻塞', BUDGET_LIMITED: '已达预算',
  WAITING: '等待外部事件', NEED_INPUT: '需要输入',
  UNVERIFIED: '结果未验证', NO_PROGRESS: '暂无有效进展', REVIEW_UNAVAILABLE: '核验暂不可用',
  VERIFICATION_FAILED: '验证未通过', PARTIAL: '本轮部分交付'
};

const EXECUTION_MODES: Record<string, string> = { DIRECT: '普通执行', GOAL: '持续推进目标' };

function mapVerificationPillTone(tone: string): StatusPillTone {
  if (tone === 'ok') return 'ok';
  if (tone === 'stale') return 'warn';
  if (tone === 'error') return 'danger';
  return 'neutral';
}

const ABNORMAL_CONTRACT_STATUSES = new Set([
  'AWAITING_REVIEW', 'FAILED', 'BLOCKED', 'UNVERIFIED',
  'NO_PROGRESS', 'BUDGET_LIMITED', 'NEED_INPUT',
  'WAITING_APPROVAL', 'PAUSED', 'INTERRUPTED', 'WAITING',
  'REVIEW_UNAVAILABLE', 'VERIFICATION_FAILED', 'PARTIAL'
]);

type TaskContractLike = {
  status?: string | null;
  constraints?: readonly unknown[] | null;
  acceptance?: readonly unknown[] | null;
  corrections?: readonly unknown[] | null;
  execution?: {
    mode?: string | null;
    phase?: string | null;
    gap?: string | null;
    criteria?: readonly unknown[] | null;
  } | null;
};

/** 仅当存在显式目标/约束/验收、非普通完成态或异常校验状态时才展示顶部「任务目标」栏。 */
export function hasExplicitTaskContract(task: TaskContractLike | null | undefined): boolean {
  if (!task) return false;
  const status = String(task.status || '').toUpperCase();
  const execution = task.execution || null;
  const mode = String(execution?.mode || '').toUpperCase();
  const executionPhase = String(execution?.phase || '').toUpperCase();
  const isNormalCompleted = mode !== 'GOAL' && (!status || status === 'COMPLETED');
  return Boolean(
    mode === 'GOAL'
    || (task.constraints || []).length
    || (Array.isArray(task.acceptance) && task.acceptance.length)
    || (task.corrections || []).length
    || (execution?.criteria || []).length
    || (!isNormalCompleted && execution?.gap)
    || ABNORMAL_CONTRACT_STATUSES.has(status)
    || executionPhase === 'CHECKS_STALE'
    || executionPhase === 'CHECKS_FAILED'
  );
}

/** 任务契约：目标 / 约束 / 验收记录 / 执行评估，随事件更新，可手动补充约束。 */
export function TaskContract() {
  const task = useStore((state) => state.task);
  const dirty = useStore((state) => state.taskDirty);
  const busy = useStore((state) => state.taskBusy);
  const running = useStore((state) => state.running);
  return <TaskContractView task={task} dirty={dirty} busy={busy} running={running} />;
}

export function TaskContractView({
  task,
  dirty = false,
  busy = false,
  running = false
}: {
  task?: (Partial<S.TaskControlServiceTaskContract> & { goal?: string }) | null;
  dirty?: boolean;
  busy?: boolean;
  running?: boolean;
}) {
  const [constraints, setConstraints] = useState('');
  const [criteria, setCriteria] = useState('');
  const [open, setOpen] = useState(false);
  const [newCriterion, setNewCriterion] = useState('');

  useEffect(() => {
    setConstraints((task?.constraints || []).join('\n'));
    setCriteria((task?.acceptance || [])
      .map((item) => `${item.checked ? '[x]' : '[ ]'} ${item.text || ''}${item.evidence ? ` —— ${item.evidence}` : ''}`)
      .join('\n'));
  }, [task]);

  if (!task) return null;

  const goal = task.originalGoal || task.goal || '';
  const goalParts = splitAttachmentMarkers(goal);
  const displayGoal = goalParts.body || (goalParts.files.length
    ? `查看附件：${goalParts.files.map((file) => file.name).join('、')}`
    : goal);
  // 顶栏单行摘要去掉前导 /goal 标记、裸 Markdown 反引号与多余空白，避免标题栏重复或露出源码符号。
  const summaryGoal = displayGoal.replace(/^\/goal(?:[:：]|\s+)/i, '').replace(/`+/g, '').replace(/\s+/g, ' ').trim();
  const items = Array.isArray(task.acceptance) ? task.acceptance : [];
  const checked = items.filter((item) => item.checked).length;
  const status = String(task.status || '').toUpperCase();
  // 没有验收条件时 COMPLETED 只代表正常收尾，不能显示成「已验收」
  const lifecycle = status === 'COMPLETED' && !items.length
    ? '执行结束'
    : (TASK_STATUS_LABELS[status] || status || '已保存');
  const execution = task.execution || null;
  if (!hasExplicitTaskContract(task)) return null;
  const isGoalMode = String(execution?.mode || '').toUpperCase() === 'GOAL';
  const phaseTone = execution ? verificationTone(execution.phase) : 'muted';

  return (
    <details
      id="task-contract"
      className={`task-contract${isGoalMode ? ' is-goal-mode' : ''}`}
      open={open}
      onToggle={(event) => setOpen(event.currentTarget.open)}
    >
      <summary id="task-contract-summary">
        <span className={`task-contract-label${isGoalMode ? ' is-goal-badge' : ''}`}>
          {isGoalMode ? '目标推进' : '任务目标'}
        </span>
        <span className="task-contract-goal" title={displayGoal}>{summaryGoal || '未设定目标'}</span>
        <span className="task-contract-status">{lifecycle}{items.length ? ` · 验收 ${checked}/${items.length}` : ''}</span>
      </summary>
      <div className="task-contract-body">
        <p id="task-original-goal"><b>目标：</b>{displayGoal || '（未设定）'}</p>
        {execution && (
          <div id="task-execution" className="task-execution">
            <p className="task-help">
              {EXECUTION_MODES[execution.mode] || execution.mode}
              {' · '}
              {verificationLabel(execution.phase)}
              {execution.requests != null ? ` · 已调用模型 ${execution.requests} 次` : ''}
            </p>
            {execution.reason && <p className="task-help">{execution.reason}</p>}
            <div className="task-verification" data-tone={phaseTone} data-verification-phase={execution.phase}>
              <p>
                <StatusPill size="sm" tone={mapVerificationPillTone(phaseTone)} className="task-verification-badge">
                  {verificationLabel(execution.phase)}
                </StatusPill>
                {verificationHint(execution.phase)}
              </p>
              {verificationNeedsRerun(execution.phase) && (
                <ActionButton
                  size="sm"
                  variant="secondary"
                  label="重新验证"
                  disabled={running}
                  onClick={() => {
                    // 让会话按当前文件重新跑一次验证；不做「重放上次命令」，因为历史证据只存了结果摘要。
                    void useStore.getState().submitInput(reverifyPrompt(verificationHint(execution.phase)));
                  }}
                />
              )}
            </div>
            {(execution.criteria || []).length > 0 && (
              <ul className="task-criteria">
                {execution.criteria.map((criterion, index) => (
                  <li key={index}>
                    {`${criterion.required === false ? '[可选]' : '[必需]'} ${criterion.outcome}；验证：${criterion.verification}`}
                  </li>
                ))}
              </ul>
            )}
            {execution.gap && <p className="task-help">当前缺口：{execution.gap}</p>}
          </div>
        )}
        {(task.corrections || []).length > 0 && (
          <div id="task-corrections" className="task-corrections">
            <p className="task-help">已记录的引导</p>
            <ol>{(task.corrections || []).map((text, index) => <li key={index}>{text}</li>)}</ol>
          </div>
        )}
        <div className="task-contract-fields">
          <TextArea
            id="task-constraints"
            label="约束（每行一条）"
            width="100%"
            value={constraints}
            onChange={(value) => {
              setConstraints(value);
              useStore.setState((draft) => { draft.taskDirty = true; draft.taskDraftRevision++; });
            }}
            rows={3}
          />
          <TextArea
            id="task-acceptance"
            label="验收记录"
            description="每行一条，用 [x] 标记完成，可接「—— 证据」。"
            width="100%"
            value={criteria}
            onChange={(value) => {
              setCriteria(value);
              useStore.setState((draft) => { draft.taskDirty = true; draft.taskDraftRevision++; });
            }}
            rows={4}
          />
        </div>
        <div className="task-contract-actions">
          <TextInput
            id="task-add-criterion"
            label="追加验收标准"
            isLabelHidden
            placeholder="追加验收标准…"
            value={newCriterion}
            onChange={setNewCriterion}
            onEnter={() => {
              if (newCriterion.trim()) {
                setCriteria((current) => `${current}\n[ ] ${newCriterion.trim()}`.trim());
                setNewCriterion('');
                useStore.setState((draft) => { draft.taskDirty = true; draft.taskDraftRevision++; });
              }
            }}
          />
          <ActionButton
            id="task-contract-save"
            label="保存要求与验收记录"
            loading={busy}
            loadingLabel="保存中"
            variant="primary"
            disabled={!dirty}
            onClick={() => useStore.getState().saveTask(
              constraints.split('\n').map((line) => line.trim()).filter(Boolean),
              parseAcceptanceLines(criteria, items)
            )}
          />
        </div>
      </div>
    </details>
  );
}

/**
 * 文本框 → 接口的 acceptance。
 * 后端字段是 {checked,text,evidence}，之前发的是 {done,text}：Jackson 不认 done，
 * 勾选的验收项在保存后会全部变回未勾选，证据也丢了。
 */
export function parseAcceptanceLines(text: string, previous: S.TaskControlServiceAcceptance[] = []) {
  const evidence = new Map((previous || []).map((item) => [item.text, item.evidence]));
  return String(text || '')
    .split('\n')
    .map((line) => line.trim())
    .filter(Boolean)
    .map((line) => {
      const itemChecked = /^\[[xX]\]/.test(line);
      const body = line.replace(/^\[[ xX]\]\s*/, '');
      const [main, ...rest] = body.split('——');
      const name = main.trim();
      const evidenceText = rest.join('——').trim() || evidence.get(name) || '';
      return { checked: itemChecked, text: name, evidence: evidenceText };
    });
}
