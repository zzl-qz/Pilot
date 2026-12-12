import { useEffect, useState } from 'react';
import { StatusDot } from '@astryxdesign/core/StatusDot';
import type { AgentView } from '../../types/thread.js';
import { useStore } from '../../store.js';
import { resumeBar } from '../../lib/queue.js';
import { latestRunResult } from '../../lib/events.js';
import { TOOL_STATUS_TITLES } from '../../lib/tool-meta.js';
import {
  agentActivityLine,
  agentBadges,
  agentElapsedMs,
  agentMeta,
  agentStatusDotVariant,
  agentStatusLabel,
  agentToolSummary,
  cleanAgentTask,
  manifestFacts,
  shortAgentId,
  splitSubagentResult,
  summarizeAgents
} from '../../lib/agents.js';
import { ActionButton } from '../ui/index.js';

export function ResumeBar() {
  const running = useStore((state) => state.running);
  const lastOutcome = useStore((state) => state.lastOutcome);
  const [resuming, setResuming] = useState(false);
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
    if (running) setResuming(false);
  }, [running]);
  useEffect(() => {
    document.body.classList.toggle('has-resume-bar', Boolean(barKey));
    return () => document.body.classList.remove('has-resume-bar');
  }, [barKey]);
  if (!bar) return null;

  const onAction = async () => {
    if (resuming) return;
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
        setResuming(true);
        try {
          await state.composerApi.submit();
        } finally {
          setResuming(false);
        }
        return;
      }
    }
    setResuming(true);
    try {
      await state.continueRun();
    } finally {
      setResuming(false);
    }
  };
  return (
    <div id="task-resume-controls" className="task-live-controls" role="status">
      <span>{bar.text}</span>
      <ActionButton
        id="task-resume"
        size="xs"
        variant="primary"
        label={resuming ? '正在继续…' : bar.label}
        disabled={resuming}
        aria-busy={resuming || undefined}
        onClick={() => void onAction()}
      />
    </div>
  );
}

const RECENT_TOOLS_LIMIT = 5;
const CHANGED_FILES_LIMIT = 8;
const CONCLUSION_PREVIEW_LIMIT = 600;

function toolDotVariant(status: string): 'error' | 'warning' | 'accent' | 'neutral' {
  if (status === 'error') return 'error';
  if (status === 'wait') return 'warning';
  if (status === 'run') return 'accent';
  return 'neutral';
}

function toolShortState(status: string): string {
  return (TOOL_STATUS_TITLES[status] || '状态未知').split('：')[0];
}

function collectChangedFiles(agent: AgentView, splitChanged: readonly string[]): string[] {
  const seen = new Set<string>();
  const files: string[] = [];
  for (const item of [...(agent.changedFiles || []), ...splitChanged]) {
    const clean = String(item || '').trim();
    if (!clean || seen.has(clean)) continue;
    seen.add(clean);
    files.push(clean);
  }
  return files;
}

function safeDetailId(agentId: string): string {
  return `agents-dock-detail-${String(agentId || '').replace(/[^a-zA-Z0-9_-]/g, '_')}`;
}

export interface AgentDockProps {
  agents?: Record<string, AgentView>;
  open?: boolean;
  defaultExpandedIds?: readonly string[];
}

/** 子智能体 dock：多子代理并发监控与控制条。 */
export function AgentDock(props?: AgentDockProps) {
  const storeAgents = useStore((state) => state.agents);
  const storeOpen = useStore((state) => state.ui.agentsDockOpen);
  const agents = props?.agents ?? storeAgents;
  const open = props?.open ?? storeOpen;
  const [now, setNow] = useState(() => Date.now());
  const [expandedIds, setExpandedIds] = useState<Record<string, boolean>>(() => {
    const initial: Record<string, boolean> = {};
    for (const id of props?.defaultExpandedIds || []) initial[id] = true;
    return initial;
  });
  const list = Object.values(agents || {});
  const summary = summarizeAgents(list);
  const shouldTick = Boolean(open && summary.running > 0);

  useEffect(() => {
    if (!shouldTick) return undefined;
    setNow(Date.now());
    const timer = setInterval(() => setNow(Date.now()), 1000);
    return () => clearInterval(timer);
  }, [shouldTick]);

  if (!list.length) return null;
  // 已结束的子任务留在线程中；只有用户点顶部入口时才重开底部列表。
  if (!open && !summary.running) return null;

  const ordered = [...list].sort((left, right) => (
    Number(right.status === 'running') - Number(left.status === 'running')
  ));

  const toggleDock = () => {
    useStore.getState().setUi({ agentsDockOpen: !open });
    if (open && !summary.running) document.getElementById('agents-chip')?.focus();
  };

  const toggleDetail = (agentId: string) => {
    setExpandedIds((prev) => ({ ...prev, [agentId]: !prev[agentId] }));
  };

  return (
    <div id="agents-dock" className={`agents-dock${summary.running > 0 ? ' is-running' : ''}`}>
      <ActionButton
        variant="ghost"
        size="sm"
        width="100%"
        className="agents-dock-head"
        label={`${summary.text}，${open ? '收起' : '展开'}`}
        aria-expanded={open}
        aria-controls="agents-dock-list"
        onClick={toggleDock}
      >
        <span className="agents-dock-head-main">
          {summary.running > 0 && <StatusDot variant="accent" label="运行中" aria-hidden="true" />}
          <span className="agents-dock-head-text">{summary.text}</span>
        </span>
        <span className="queue-toggle">{open ? '收起' : '展开'}</span>
      </ActionButton>
      {open && (
        <ul id="agents-dock-list" className="agents-dock-list">
          {ordered.map((agent) => {
            const status = agent.status || 'stopped';
            const displayName = agent.name || shortAgentId(agent.id) || agent.id;
            const badges = agentBadges(agent);
            const tools = Array.isArray(agent.tools) ? agent.tools : [];
            const elapsedMs = agentElapsedMs(agent, now);
            const metaText = agentMeta({ tools: tools.length, ms: elapsedMs, status });
            const split = splitSubagentResult(agent.result);
            const changedFiles = collectChangedFiles(agent, split.changed);
            const facts = split.hasManifest
              ? manifestFacts(split)
              : (status !== 'running' && changedFiles.length > 0 ? [`改动 ${changedFiles.length} 个文件`] : []);
            const activity = agentActivityLine(agent);
            const conclusionText = split.text || String(agent.conclusion || '').trim();
            const taskText = cleanAgentTask(agent.task);
            const hasDetail = Boolean(tools.length > 0 || changedFiles.length > 0 || conclusionText || taskText);
            const isExpanded = Boolean(hasDetail && expandedIds[agent.id]);
            const detailId = safeDetailId(agent.id);
            const recentTools = tools.slice(-RECENT_TOOLS_LIMIT);
            const visibleFiles = changedFiles.slice(0, CHANGED_FILES_LIMIT);
            const hiddenFiles = Math.max(0, changedFiles.length - visibleFiles.length);
            const clippedConclusion = conclusionText.length > CONCLUSION_PREVIEW_LIMIT
              ? `${conclusionText.slice(0, CONCLUSION_PREVIEW_LIMIT - 1)}…`
              : conclusionText;

            return (
              <li
                key={agent.id}
                className={`agents-dock-item is-${status}${isExpanded ? ' is-expanded' : ''}`}
                data-agent-id={agent.id}
              >
                <div
                  className={`agents-dock-item-summary${hasDetail ? ' is-expandable' : ''}`}
                  onClick={hasDetail ? () => {
                    const selected = typeof window !== 'undefined' ? window.getSelection?.()?.toString() : '';
                    if (!selected) toggleDetail(agent.id);
                  } : undefined}
                >
                  <div className="agents-dock-item-top">
                    <StatusDot
                      variant={agentStatusDotVariant(status)}
                      label={agentStatusLabel(status)}
                      aria-hidden="true"
                    />
                    <span className="agent-name" title={taskText || displayName}>{displayName}</span>
                    {badges.length > 0 && (
                      <span className="agents-dock-badges">
                        {badges.map((badge) => (
                          <span key={badge} className="agents-dock-badge" title={badge}>{badge}</span>
                        ))}
                      </span>
                    )}
                    <span className="agents-dock-item-right">
                      <span className="agents-dock-meta tabular-nums">{metaText}</span>
                      <span className={`agent-state is-${status}`}>{agentStatusLabel(status)}</span>
                      <ActionButton
                        variant="ghost"
                        size="xs"
                        className="agents-dock-open-inspector"
                        label="侧栏查看"
                        aria-label={`在侧栏查看 ${displayName}`}
                        onClick={(event) => {
                          event.stopPropagation();
                          useStore.getState().setUi({
                            inspectorOpen: true,
                            inspectorTab: 'agents',
                            selectedSubagentId: agent.id,
                            ideMode: false
                          });
                        }}
                      />
                      {hasDetail && (
                        <ActionButton
                          variant="ghost"
                          size="xs"
                          className="agents-dock-toggle"
                          label={isExpanded ? '收起' : '详情'}
                          aria-label={`${isExpanded ? '收起' : '展开'} ${displayName} 详情`}
                          aria-expanded={isExpanded}
                          aria-controls={detailId}
                          onClick={(event) => {
                            event.stopPropagation();
                            toggleDetail(agent.id);
                          }}
                        />
                      )}
                    </span>
                  </div>
                  <div className="agents-dock-item-sub">
                    <span className="agents-dock-activity" title={activity}>{activity}</span>
                    {facts.length > 0 && (
                      <span className="agents-dock-facts">{facts.join(' · ')}</span>
                    )}
                  </div>
                </div>
                {isExpanded && (
                  <div id={detailId} className="agents-dock-detail">
                    {taskText && (
                      <div className="agents-dock-detail-section">
                        <span className="agents-dock-detail-label">任务目标</span>
                        <p className="agents-dock-detail-task">{taskText}</p>
                      </div>
                    )}
                    {recentTools.length > 0 && (
                      <div className="agents-dock-detail-section">
                        <span className="agents-dock-detail-label">
                          {tools.length > RECENT_TOOLS_LIMIT ? `最近 ${RECENT_TOOLS_LIMIT} / ${tools.length} 项操作` : `已执行操作（${tools.length}）`}
                        </span>
                        <div className="agents-dock-detail-tools">
                          {recentTools.map((tool, index) => {
                            const effectiveToolStatus = tool.status === 'run' && status !== 'running' ? 'interrupted' : (tool.status || 'ok');
                            const summaryText = agentToolSummary(tool, 64);
                            return (
                              <div key={tool.callId || `${index}-${tool.name}`} className="agents-dock-tool-row">
                                <StatusDot
                                  variant={toolDotVariant(effectiveToolStatus)}
                                  label={toolShortState(effectiveToolStatus)}
                                  aria-hidden="true"
                                />
                                <span className="agents-dock-tool-summary" title={summaryText}>{summaryText}</span>
                                <span className={`agents-dock-tool-state is-${effectiveToolStatus}`}>
                                  {toolShortState(effectiveToolStatus)}
                                </span>
                              </div>
                            );
                          })}
                        </div>
                      </div>
                    )}
                    {visibleFiles.length > 0 && (
                      <div className="agents-dock-detail-section">
                        <span className="agents-dock-detail-label">{`改动文件（${changedFiles.length}）`}</span>
                        <div className="agents-dock-detail-files">
                          {visibleFiles.map((file) => (
                            <code key={file} className="agents-dock-file-chip" title={file}>{file}</code>
                          ))}
                          {hiddenFiles > 0 && (
                            <span className="agents-dock-files-more">{`其余 ${hiddenFiles} 个文件`}</span>
                          )}
                        </div>
                      </div>
                    )}
                    {clippedConclusion && (
                      <div className="agents-dock-detail-section">
                        <span className="agents-dock-detail-label">结论摘要</span>
                        <p className="agents-dock-detail-conclusion">{clippedConclusion}</p>
                      </div>
                    )}
                  </div>
                )}
              </li>
            );
          })}
        </ul>
      )}
    </div>
  );
}
