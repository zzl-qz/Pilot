import { useCallback, useEffect, useMemo, useRef, useState, type FormEvent, type KeyboardEvent } from 'react';
import { api } from '../api.js';
import { QUICK_COMMANDS } from '../lib/commands.js';
import { errorInfo } from '../lib/errors.js';
import { saveIdea } from '../lib/idea-library.js';
import {
  buildPetQuickActions, petCommandSuggestions, type PetQuickAction
} from '../lib/pet-actions.js';
import { mergeCommands, toSkillCommands } from '../lib/skills.js';
import { useStore } from '../store.js';
import { ActionButton } from './ui/ActionButton.js';

type FeedbackTone = 'info' | 'ok' | 'warn' | 'error';

interface PetFeedback {
  tone: FeedbackTone;
  text: string;
}

type ScheduleJob = NonNullable<Awaited<ReturnType<typeof api.schedules>>>[number];

function newIdeaId(): string {
  if (typeof crypto !== 'undefined' && typeof crypto.randomUUID === 'function') {
    return crypto.randomUUID();
  }
  return `idea-${Date.now()}-${Math.random().toString(36).slice(2, 8)}`;
}

function formatScheduleTime(value: string): string {
  const date = new Date(value);
  if (Number.isNaN(date.getTime())) return value || '待定';
  return date.toLocaleString('zh-CN', { month: 'numeric', day: 'numeric', hour: '2-digit', minute: '2-digit' });
}

function scheduleLabel(job: ScheduleJob): string {
  if (job.state === 'PAUSED') return '已暂停';
  if (job.state === 'WAITING') return `等待中 · ${formatScheduleTime(job.runAt)}`;
  return `下次 · ${formatScheduleTime(job.runAt)}`;
}

function usePetScheduleSummary(connected: boolean) {
  const [jobs, setJobs] = useState<ScheduleJob[]>([]);
  const [error, setError] = useState('');
  const refresh = useCallback(async () => {
    if (!connected) {
      setJobs([]);
      setError('');
      return;
    }
    try {
      const rows = await api.schedules();
      setJobs(Array.isArray(rows) ? rows : []);
      setError('');
    } catch (failure) {
      setError(errorInfo(failure).message || '读取定时任务失败');
    }
  }, [connected]);
  useEffect(() => {
    void refresh();
    const timer = window.setInterval(() => { void refresh(); }, 60000);
    return () => window.clearInterval(timer);
  }, [refresh]);
  return { jobs, error, refresh };
}

function usePetInboxSummary(connected: boolean): { count: number; error: string } {
  const [count, setCount] = useState(0);
  const [error, setError] = useState('');
  useEffect(() => {
    if (!connected) {
      setCount(0);
      setError('');
      return;
    }
    let alive = true;
    const load = async () => {
      try {
        const data = await api.results();
        if (!alive) return;
        setCount((data?.items || []).filter((item) => !item.read && !item.handled).length);
        setError('');
      } catch (failure) {
        if (alive) setError(errorInfo(failure).message || '读取结果失败');
      }
    };
    void load();
    const timer = window.setInterval(() => { void load(); }, 60000);
    return () => {
      alive = false;
      window.clearInterval(timer);
    };
  }, [connected]);
  return { count, error };
}

function usePetWorkbenchState() {
  const skills = useStore((state) => state.skills);
  const connected = useStore((state) => state.ui.connection.status === 'ok');
  const changedFiles = useStore((state) => state.changedFiles?.length ?? 0);
  const outcome = useStore((state) => state.lastOutcome || '');
  const planDone = useStore((state) => (state.planItems || []).filter((item) => item.status === 'completed').length);
  const planTotal = useStore((state) => state.planItems?.length ?? 0);
  const [text, setText] = useState('');
  const [busy, setBusy] = useState(false);
  const [feedback, setFeedback] = useState<PetFeedback | null>(null);
  const [suggestionIndex, setSuggestionIndex] = useState(0);
  const inputRef = useRef<HTMLInputElement>(null);
  const commands = useMemo(
    () => mergeCommands(QUICK_COMMANDS, toSkillCommands(skills || [])),
    [skills]
  );
  const suggestions = useMemo(() => petCommandSuggestions(text, commands), [text, commands]);
  const inbox = usePetInboxSummary(connected);
  const schedule = usePetScheduleSummary(connected);
  const quickActions = useMemo(
    () => buildPetQuickActions({ connected, changedFiles, outcome, planDone, planTotal }),
    [connected, changedFiles, outcome, planDone, planTotal]
  );
  return {
    text, setText, busy, setBusy, feedback, setFeedback, suggestionIndex, setSuggestionIndex,
    inputRef, commands, suggestions, inbox, schedule, quickActions, connected
  };
}

export function PetDoroWorkbench() {
  const state = usePetWorkbenchState();
  const { text, setText, busy, setBusy, feedback, setFeedback, suggestions, inputRef } = state;
  const showFeedback = (tone: FeedbackTone, notice: string) => setFeedback({ tone, text: notice });
  const activeJobs = useMemo(
    () => state.schedule.jobs
      .filter((job) => ['SCHEDULED', 'WAITING', 'PAUSED'].includes(job.state))
      .sort((left, right) => {
        const leftAt = new Date(left.runAt).getTime();
        const rightAt = new Date(right.runAt).getTime();
        return (Number.isNaN(leftAt) ? Number.MAX_SAFE_INTEGER : leftAt)
          - (Number.isNaN(rightAt) ? Number.MAX_SAFE_INTEGER : rightAt);
      }),
    [state.schedule.jobs]
  );
  const nextJob = activeJobs[0];

  const runPrompt = async (raw: string) => {
    const prompt = raw.trim();
    if (!prompt || busy) return;
    if (!state.connected) {
      showFeedback('error', '当前未连接工作台，暂时不能执行任务。');
      return;
    }
    setBusy(true);
    showFeedback('info', '已交给当前会话…');
    try {
      const accepted = await useStore.getState().submitInput(prompt);
      if (accepted === false) {
        showFeedback('warn', '没有提交：请检查模型配置或当前输入。');
        return;
      }
      setText('');
      showFeedback('ok', '已发送到当前会话。');
    } catch (failure) {
      showFeedback('error', `提交失败：${errorInfo(failure).message || '请稍后重试'}`);
    } finally {
      setBusy(false);
    }
  };

  const fillComposer = (raw: string) => {
    const prompt = raw.trim();
    const bridge = useStore.getState().composerApi;
    if (!prompt || !bridge) {
      showFeedback('warn', '主输入框还没准备好，请稍后再试。');
      return;
    }
    const existing = bridge.getText();
    if (existing.trim()) bridge.appendText(`\n${prompt}`);
    else bridge.setText(prompt);
    bridge.focus();
    setText('');
    showFeedback('ok', '已填入主输入框，确认后发送。');
  };

  const saveToIdeas = async (raw: string): Promise<void> => {
    const content = raw.trim();
    if (!content) {
      useStore.getState().setUi({ ideasOpen: true, ideaSeed: null });
      return;
    }
    if (busy) return;
    setBusy(true);
    try {
      await saveIdea({ id: newIdeaId(), text: content, files: [], createdAt: new Date().toISOString() });
      setText('');
      showFeedback('ok', '已保存到想法库。');
    } catch (failure) {
      showFeedback('error', `保存失败：${errorInfo(failure).message || '请检查本机存储空间'}`);
    } finally {
      setBusy(false);
    }
  };

  const openSchedules = (raw: string): void => {
    const draft = raw.trim();
    useStore.getState().setUi({ schedulesOpen: true, scheduleDraft: draft || null });
    if (draft) setText('');
  };

  const openResults = (): void => {
    useStore.getState().setUi({ resultsOpen: true, resultTarget: null });
  };

  const openMemory = (): void => {
    useStore.getState().setUi({ settingsOpen: true, settingsSection: 'memory' });
  };

  const saveToMemory = async (raw: string): Promise<void> => {
    const content = raw.trim();
    if (!content) {
      openMemory();
      return;
    }
    if (busy) return;
    setBusy(true);
    try {
      const title = content.split(/\r?\n/)[0].slice(0, 80);
      await api.memoryCreateEntry({ scope: 'project', type: 'project', title, note: content });
      setText('');
      showFeedback('ok', '已写入项目记忆。');
    } catch (failure) {
      showFeedback('error', `写入记忆失败：${errorInfo(failure).message || '请稍后重试'}`);
    } finally {
      setBusy(false);
    }
  };

  const controlSchedule = async (job: ScheduleJob, action: 'pause' | 'resume' | 'run_now' | 'cancel'): Promise<void> => {
    if (busy) return;
    setBusy(true);
    showFeedback('info', '正在更新定时任务…');
    try {
      await api.controlSchedule(job.id, { action });
      await state.schedule.refresh();
      const verbs = { pause: '已暂停', resume: '已恢复', run_now: '已触发立即执行', cancel: '已取消' } as const;
      showFeedback('ok', `定时任务${verbs[action]}：${job.name}`);
    } catch (failure) {
      showFeedback('error', `定时任务操作失败：${errorInfo(failure).message || '请稍后重试'}`);
    } finally {
      setBusy(false);
    }
  };

  const cancelSchedule = (job: ScheduleJob): void => {
    useStore.getState().askConfirm({
      title: `取消定时任务“${job.name}”？`,
      message: '已启动的步骤会在安全边界停止，执行记录会保留。',
      confirmText: '确认取消',
      onConfirm: () => { void controlSchedule(job, 'cancel'); }
    });
  };

  const pickSuggestion = (commandName: string): void => {
    setText(`${commandName} `);
    setFeedback(null);
    requestAnimationFrame(() => inputRef.current?.focus());
  };

  const onInputKeyDown = (event: KeyboardEvent<HTMLInputElement>): void => {
    if (event.key === 'Escape') {
      setText('');
      setFeedback(null);
      return;
    }
    if (!suggestions.length) return;
    if (event.key === 'ArrowDown' || event.key === 'ArrowUp') {
      event.preventDefault();
      const delta = event.key === 'ArrowDown' ? 1 : -1;
      state.setSuggestionIndex((current) => (current + delta + suggestions.length) % suggestions.length);
      return;
    }
    if (event.key === 'Enter' || event.key === 'Tab') {
      event.preventDefault();
      const active = suggestions[state.suggestionIndex % suggestions.length] || suggestions[0];
      if (active) pickSuggestion(active.name);
    }
  };

  const onSubmit = (event: FormEvent<HTMLFormElement>): void => {
    event.preventDefault();
    if (suggestions.length) {
      const active = suggestions[state.suggestionIndex % suggestions.length] || suggestions[0];
      if (active) pickSuggestion(active.name);
      return;
    }
    void runPrompt(text);
  };

  return (
    <div className="pet-workbench">
      {state.quickActions.length > 0 && (
        <div className="pet-quick-actions" aria-label="Doro 快捷任务">
          {state.quickActions.map((action) => (
            <ActionButton key={action.id} size="xs" variant="ghost" className="pet-quick-action"
              label={action.label} title={action.hint} disabled={busy}
              onClick={() => void runPrompt(action.prompt)} />
          ))}
        </div>
      )}
      {nextJob && (
        <div className="pet-schedule-card" aria-label="最近的定时任务">
          <p className="pet-schedule-line">
            <span className="pet-schedule-name" title={nextJob.name}>{nextJob.name}</span>
            <span className="pet-schedule-when">{scheduleLabel(nextJob)}</span>
          </p>
          <div className="pet-command-actions">
            <ActionButton size="xs" variant="ghost"
              label={nextJob.state === 'PAUSED' ? '恢复' : '暂停'} disabled={busy}
              onClick={() => void controlSchedule(nextJob, nextJob.state === 'PAUSED' ? 'resume' : 'pause')} />
            <ActionButton size="xs" variant="ghost" label="立即执行"
              disabled={busy || !['SCHEDULED', 'PAUSED'].includes(nextJob.state)}
              onClick={() => void controlSchedule(nextJob, 'run_now')} />
            <ActionButton size="xs" variant="ghost" label="取消" disabled={busy}
              onClick={() => cancelSchedule(nextJob)} />
          </div>
        </div>
      )}
      <form className="pet-command" onSubmit={onSubmit}>
        <div className="pet-command-field">
          <input ref={inputRef} className="pet-command-input" value={text}
            aria-label="给 Doro 的任务或斜杠命令" placeholder="一句话任务，或 / 选技能"
            disabled={busy} autoComplete="off" spellCheck={false}
            onChange={(event) => {
              setText(event.target.value);
              state.setSuggestionIndex(0);
              if (feedback) setFeedback(null);
            }}
            onKeyDown={onInputKeyDown} />
          {suggestions.length > 0 && (
            <div className="pet-command-menu" role="listbox" aria-label="指令建议">
              {suggestions.map((command, index) => (
                <ActionButton key={command.name} size="xs" variant="ghost"
                  className={`pet-command-option${index === state.suggestionIndex % suggestions.length ? ' is-active' : ''}`}
                  label={`${command.name} · ${command.label}`} title={command.hint}
                  onMouseDown={(event) => event.preventDefault()}
                  onClick={() => pickSuggestion(command.name)} />
              ))}
            </div>
          )}
        </div>
        <div className="pet-command-actions">
          <ActionButton size="xs" variant="primary" label={busy ? '处理中…' : '执行'}
            disabled={busy || !text.trim()} onClick={() => void runPrompt(text)} />
          <ActionButton size="xs" variant="secondary" label="填入输入框"
            disabled={busy || !text.trim()} onClick={() => fillComposer(text)} />
          <ActionButton size="xs" variant="ghost" label="记想法"
            title="把输入内容存入本机想法库" disabled={busy} onClick={() => void saveToIdeas(text)} />
          <ActionButton size="xs" variant="ghost" label="记住"
            title={text.trim() ? '把输入内容写入项目记忆' : '打开记忆设置'} disabled={busy}
            onClick={() => void saveToMemory(text)} />
          <ActionButton size="xs" variant="ghost"
            label={activeJobs.length > 0 ? `定时 ${activeJobs.length}` : '定时'}
            title={state.schedule.error || '带着当前内容打开定时任务'} disabled={busy}
            onClick={() => openSchedules(text)} />
        </div>
      </form>
      <div className="pet-workbench-links">
        <ActionButton size="xs" variant="ghost" label="技能"
          title="输入斜杠选择技能或模式" onClick={() => pickSuggestion('/')} />
        <ActionButton size="xs" variant="ghost"
          label={state.inbox.count > 0 ? `结果 ${state.inbox.count}` : '结果'}
          title={state.inbox.error || '打开任务收件箱'} onClick={openResults} />
        <ActionButton size="xs" variant="ghost" label="记忆" title="打开项目与个人记忆"
          onClick={openMemory} />
      </div>
      {feedback && (
        <p className={`pet-feedback is-${feedback.tone}`}
          role={feedback.tone === 'error' ? 'alert' : 'status'}>{feedback.text}</p>
      )}
    </div>
  );
}

export type { PetQuickAction };
