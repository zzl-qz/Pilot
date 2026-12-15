import { useEffect, useId, useRef, useState, type FormEvent } from 'react';
import { AlertDialog } from '@astryxdesign/core/AlertDialog';
import { Banner } from '@astryxdesign/core/Banner';
import { Field } from '@astryxdesign/core/Field';
import { TextArea } from '@astryxdesign/core/TextArea';
import { TextInput } from '@astryxdesign/core/TextInput';
import { api } from '../../api.js';
import { errorInfo } from '../../lib/errors.js';
import { formatDateTime } from '../../lib/date-format.js';
import { useStore } from '../../store.js';
import { ActionButton } from '../ui/ActionButton.js';
import { EmptyState } from '../ui/EmptyState.js';
import { SelectField } from '../ui/SelectField.js';
import { StatusPill } from '../ui/StatusPill.js';
import { AutomationDialog } from './AutomationDialog.jsx';
import { ScheduleModelFields } from './ScheduleModelFields.jsx';
import {
  formatModelSummary,
  normalizeReasoningEffort,
  updateRecurringSeries,
  useModelProfiles,
  type ReasoningEffort,
  type RecurringSeriesWithModel
} from './schedule-api.js';
import { useAutomationList } from './useAutomationList.js';

const labels: Record<string, string> = { ACTIVE: '已启用', PAUSED: '已暂停', CANCELLED: '已取消', ERROR: '需要处理' };

function nextTime(row: RecurringSeriesWithModel) {
  return formatDateTime(row.nextAt, { timeZone: row.timezone || 'UTC', fallback: '—' });
}

function seriesTone(state: string): 'warn' | 'ok' | 'neutral' {
  if (state === 'ERROR') return 'warn';
  if (state === 'ACTIVE') return 'ok';
  return 'neutral';
}

export default function RecurringPlans() {
  const open = useStore(s => s.ui.recurringOpen);
  return open ? <RecurringDialog /> : null;
}

function RecurringDialog() {
  const plans = useAutomationList<RecurringSeriesWithModel>(api.recurring, 10000);
  const profiles = useModelProfiles();
  const [busy, setBusy] = useState(false);
  const [failure, setFailure] = useState<{ id: string; message: string } | null>(null);
  const [confirm, setConfirm] = useState<RecurringSeriesWithModel | null>(null);
  const [editingId, setEditingId] = useState<string | null>(null);
  const [editName, setEditName] = useState('');
  const [editContent, setEditContent] = useState('');
  const [editCron, setEditCron] = useState('');
  const [editMisfire, setEditMisfire] = useState('ONCE');
  const [editProfileId, setEditProfileId] = useState('');
  const [editEffort, setEditEffort] = useState<ReasoningEffort>('');
  const misfireFieldId = useId();
  const alive = useRef(true);
  const pending = useRef(false);
  const close = () => useStore.getState().setUi({ recurringOpen: false });

  useEffect(() => {
    alive.current = true;
    return () => { alive.current = false; };
  }, []);

  function openSchedule(target?: string) {
    useStore.getState().setUi({
      recurringOpen: false, schedulesOpen: true, scheduleDraft: target ? null : '',
      scheduleRepeat: !target, scheduleTarget: target ?? null
    });
  }

  function toggleEdit(row: RecurringSeriesWithModel) {
    setFailure(null);
    if (editingId === row.id) {
      setEditingId(null);
      return;
    }
    setEditingId(row.id);
    setEditName(row.task?.name || row.name || '');
    setEditContent(row.task?.content || '');
    setEditCron(row.cron || '');
    setEditMisfire(row.misfire === 'SKIP' ? 'SKIP' : 'ONCE');
    setEditProfileId(row.modelProfileId ?? row.task?.modelProfileId ?? '');
    setEditEffort(normalizeReasoningEffort(row.reasoningEffort ?? row.task?.reasoningEffort));
  }

  async function runExclusive(rowId: string, work: () => Promise<void>) {
    if (pending.current) return;
    pending.current = true;
    setBusy(true);
    setFailure(null);
    try {
      await work();
    } catch (err) {
      if (alive.current) setFailure({ id: rowId, message: errorInfo(err).message || '操作失败，请重试' });
    } finally {
      pending.current = false;
      if (alive.current) setBusy(false);
    }
  }

  function control(row: RecurringSeriesWithModel, action: string) {
    void runExclusive(row.id, async () => {
      const updated = await api.controlRecurring(row.id, { version: row.version, action });
      if (!alive.current) return;
      if (updated) plans.setRows(rows => rows?.map(item => item.id === row.id ? updated : item) ?? [updated]);
      if (action === 'cancel') document.getElementById(`recurring-plan-${row.id}`)?.focus({ preventScroll: true });
      await plans.refresh();
    });
  }

  function saveEdit(event: FormEvent, row: RecurringSeriesWithModel) {
    event.preventDefault();
    void runExclusive(row.id, async () => {
      const trimmedName = editName.trim();
      const trimmedContent = editContent.trim();
      const trimmedCron = editCron.trim();
      if (!trimmedName || !trimmedContent) throw new Error('请填写计划名称与任务目标');
      if (!trimmedCron) throw new Error('请填写 cron 表达式');
      const baseTask = row.task;
      const updated = await updateRecurringSeries(row.id, {
        version: row.version,
        cron: trimmedCron,
        misfire: editMisfire,
        modelProfileId: editProfileId.trim() || null,
        reasoningEffort: editEffort || null,
        task: {
          name: trimmedName,
          sourceSessionId: baseTask?.sourceSessionId ?? null,
          content: trimmedContent,
          runAt: null,
          timezone: baseTask?.timezone || row.timezone || 'UTC',
          requirements: {
            constraints: baseTask?.requirements?.constraints ?? [],
            acceptance: baseTask?.requirements?.acceptance ?? []
          },
          skill: baseTask?.skill ?? null,
          fullAccess: baseTask?.fullAccess !== false,
          isolated: baseTask?.isolated !== false,
          requireResearch: baseTask?.requireResearch ?? baseTask?.requirements?.automation?.requireResearch ?? false,
          modelProfileId: editProfileId.trim() || null,
          reasoningEffort: editEffort || null
        }
      });
      if (!alive.current) return;
      if (updated) plans.setRows(rows => rows?.map(item => item.id === row.id ? updated : item) ?? [updated]);
      setEditingId(null);
      await plans.refresh();
    });
  }

  return (
    <AutomationDialog titleId="recurring-title" title="周期计划"
      description="每轮独立执行，结果进入任务收件箱。" onClose={close}>
      <div className="automation-toolbar">
        <h2 id="recurring-list-title">计划列表</h2>
        <div className="automation-actions">
          <ActionButton label="刷新周期计划" variant="ghost" disabled={busy || plans.loading} onClick={() => { void plans.refresh(); }} />
          <ActionButton label="新建周期计划" variant="primary" disabled={busy} onClick={() => openSchedule()} />
        </div>
      </div>
      <p className="automation-meta automation-section-note">暂停或取消只影响未来轮次。立即运行会派生单次任务，不打乱原定时计划。</p>
      {plans.loading && <p className="automation-meta" role="status">{plans.rows ? '正在刷新周期计划…' : '正在读取周期计划…'}</p>}
      {plans.error && <Banner className="automation-message" status="error" role="alert" title={`读取周期计划失败：${plans.error}`}
        description={plans.rows ? '当前显示上次成功读取的计划。' : undefined}
        endContent={<ActionButton variant="secondary" size="sm" label="重新加载" disabled={busy || plans.loading} onClick={() => { void plans.refresh(); }} />} />}
      <section aria-labelledby="recurring-list-title" aria-busy={plans.loading}>
        {plans.rows?.length === 0 && !plans.loading && !plans.error && (
          <EmptyState
            borderless
            title="暂无周期计划"
            description="可以将重复的检查与维护安排为每天、工作日或自定义周期。"
          />
        )}
        {plans.rows?.map(row => {
          const boundModel = formatModelSummary(
            row.modelProfileId ?? row.task?.modelProfileId,
            row.reasoningEffort ?? row.task?.reasoningEffort,
            profiles
          );
          const isEditing = editingId === row.id;
          return (
            <article className="automation-record recurring-plan" key={row.id}>
              <div className="automation-record-content">
                <div className="automation-record-heading">
                  <h3 id={`recurring-plan-${row.id}`} tabIndex={-1}>{row.name}</h3>
                  <StatusPill size="sm" tone={seriesTone(row.state)}>
                    {labels[row.state] || row.state}
                  </StatusPill>
                </div>
                {row.message && <p className="automation-meta">{row.message}</p>}
                <dl className="recurring-facts">
                  <dt>{row.state === 'ACTIVE' ? '下次计划时间' : '原计划时间'}</dt>
                  <dd><time dateTime={row.nextAt}>{nextTime(row)}</time> · {row.timezone || 'UTC'}</dd>
                  <dt>周期与错过策略</dt>
                  <dd><code>{row.cron}</code> <span>· {row.misfire === 'SKIP' ? '跳过错过轮次' : '合并补执行一次'}</span> <span>· 已创建 {row.occurrences} 轮</span></dd>
                  <dt>模型与推理</dt>
                  <dd>{boundModel || '默认（跟随全局）'}</dd>
                  {row.sourceWorkspace && <><dt>来源工作区</dt><dd>{row.sourceWorkspace}</dd></>}
                </dl>
              </div>
              <div className="automation-actions">
                {row.state === 'ACTIVE' && <ActionButton variant="primary" label="立即运行" disabled={busy} onClick={() => { control(row, 'run_now'); }} />}
                {row.activeId && <ActionButton variant="secondary" label="查看最近轮次" disabled={busy} onClick={() => openSchedule(row.activeId)} />}
                {row.state !== 'CANCELLED' && <>
                  <ActionButton variant="secondary" label={isEditing ? '收起编辑' : '编辑配置'} disabled={busy} onClick={() => toggleEdit(row)} />
                  <ActionButton label={row.state === 'ACTIVE' ? '暂停周期' : '恢复周期'} variant="ghost" disabled={busy}
                    onClick={() => { control(row, row.state === 'ACTIVE' ? 'pause' : 'resume'); }} />
                  <ActionButton label="取消周期" variant="danger" disabled={busy} onClick={() => setConfirm(row)} />
                </>}
              </div>
              {isEditing && (
                <form className="recurring-edit-form" onSubmit={event => saveEdit(event, row)}>
                  <div className="schedule-model-grid">
                    <TextInput controlClassName="automation-input" label="计划名称" size="lg" width="100%" value={editName}
                      onChange={value => setEditName(value.slice(0, 120))} isDisabled={busy} />
                    <TextInput controlClassName="automation-input" label="cron 表达式" size="lg" width="100%" value={editCron}
                      onChange={setEditCron} isDisabled={busy} hasSpellCheck={false} />
                  </div>
                  <TextArea label="任务目标" size="lg" width="100%" rows={3} value={editContent}
                    onChange={setEditContent} maxLength={100000} isDisabled={busy} />
                  <ScheduleModelFields profiles={profiles} modelProfileId={editProfileId} reasoningEffort={editEffort}
                    onModelProfileChange={setEditProfileId} onReasoningEffortChange={setEditEffort} disabled={busy} />
                  <Field label="错过策略" inputID={`${misfireFieldId}-${row.id}`} isDisabled={busy} width="100%">
                    <SelectField id={`${misfireFieldId}-${row.id}`} size="lg" disabled={busy}
                      value={editMisfire} onChange={event => setEditMisfire(event.target.value)}>
                      <option value="ONCE">合并补执行一次</option>
                      <option value="SKIP">跳过，等下一次</option>
                    </SelectField>
                  </Field>
                  <div className="automation-actions">
                    <ActionButton variant="primary" label="保存修改" loadingLabel="保存中…" loading={busy} type="submit" />
                    <ActionButton variant="ghost" label="取消" disabled={busy} onClick={() => setEditingId(null)} />
                  </div>
                </form>
              )}
              {failure?.id === row.id && <Banner className="automation-record-feedback" status="error" role="alert" title={failure.message}
                endContent={<ActionButton variant="secondary" size="sm" label="刷新并核对计划" disabled={busy || plans.loading} onClick={() => { setFailure(null); void plans.refresh(); }} />} />}
            </article>
          );
        })}
      </section>
      {confirm && <AlertDialog className="automation-confirm" isOpen title={`取消“${confirm.name}”？`}
        description="取消后将停止创建新轮次。已启动的任务和历史结果会保留。"
        cancelLabel="返回" actionLabel="确认取消周期" onOpenChange={open => { if (!open) setConfirm(null); }}
        onAction={() => { setConfirm(null); control(confirm, 'cancel'); }} />}
    </AutomationDialog>
  );
}
