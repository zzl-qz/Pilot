import { useEffect } from 'react';
import { StatusDot } from '@astryxdesign/core/StatusDot';
import { useStore } from '../../store.js';
import { resumeBar } from '../../lib/queue.js';
import { latestRunResult } from '../../lib/events.js';
import { agentStatusDotVariant, agentStatusLabel, summarizeAgents } from '../../lib/agents.js';
import { ActionButton } from '../ui/index.js';

export function ResumeBar() {
  const running = useStore((state) => state.running);
  const lastOutcome = useStore((state) => state.lastOutcome);
  // 运行中直接短路，避免高频流式 delta 触发扫描与重渲染。
  const resumeState = useStore((state) => {
    if (state.running) return '';
    const latest = latestRunResult(state.thread?.rows);
    if (!latest?.resumable || latest.continued) return '';
    return latest.outcome || latest.errorCode || 'RESUMABLE';
  });
  const needInput = !running && lastOutcome === 'NEED_INPUT';
  const resumable = Boolean(resumeState);
  const bar = resumeBar({ running, needInput, resumable, outcome: resumeState === 'RESUMABLE' ? '' : resumeState });
  const barKey = bar ? bar.label : '';
  useEffect(() => {
    document.body.classList.toggle('has-resume-bar', Boolean(barKey));
    return () => document.body.classList.remove('has-resume-bar');
  }, [barKey]);
  if (!bar) return null;

  const onAction = () => {
    const state = useStore.getState();
    if (needInput) {
      const draftText = state.composerApi?.getText?.().trim() || '';
      const attachmentCount = state.composerApi?.attachmentIds?.().length ?? 0;
      if (!draftText && !attachmentCount) {
        state.composerApi?.focus();
        state.showNotice('请先在下方输入框补充信息，然后发送即可继续这一轮。');
        return;
      }
      // 有补充草稿或附件时走完整发送链路，避免 continueRun 丢弃用户输入。
      if (state.composerApi?.submit) {
        void state.composerApi.submit();
        return;
      }
    }
    void state.continueRun();
  };
  return (
    <div id="task-resume-controls" className="task-live-controls" role="status">
      <span>{bar.text}</span>
      <ActionButton id="task-resume" size="xs" variant="primary" label={bar.label} onClick={onAction} />
    </div>
  );
}

/** 子智能体 dock：运行中的子智能体一览。 */
export function AgentDock() {
  const agents = useStore((state) => state.agents);
  const open = useStore((state) => state.ui.agentsDockOpen);
  const list = Object.values(agents || {});
  if (!list.length) return null;

  const summary = summarizeAgents(list);
  // 已结束的子任务留在线程中；只有用户点顶部入口时才重开底部列表。
  if (!open && !summary.running) return null;

  const toggle = () => {
    useStore.getState().setUi({ agentsDockOpen: !open });
    if (open && !summary.running) document.getElementById('agents-chip')?.focus();
  };
  return (
    <div id="agents-dock" className="agents-dock">
      <ActionButton
        variant="ghost"
        size="sm"
        width="100%"
        className="agents-dock-head"
        label={`${summary.text}，${open ? '收起' : '展开'}`}
        aria-expanded={open}
        aria-controls="agents-dock-list"
        onClick={toggle}
      >
        <span>{summary.text}</span>
        <span className="queue-toggle">{open ? '收起' : '展开'}</span>
      </ActionButton>
      {open && (
        <ul id="agents-dock-list" className="agents-dock-list">
          {list.map((agent) => (
            <li key={agent.id}>
              <StatusDot variant={agentStatusDotVariant(agent.status || '')} label={agentStatusLabel(agent.status || '')} aria-hidden="true" />
              <span className="agent-name" title={agent.task}>{agent.name || agent.task || agent.id}</span>
              <span className="agent-state">{agentStatusLabel(agent.status)}</span>
            </li>
          ))}
        </ul>
      )}
    </div>
  );
}
