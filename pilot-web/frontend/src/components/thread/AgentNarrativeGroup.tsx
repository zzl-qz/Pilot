import { memo, useCallback, useState } from 'react';
import { Spinner } from '@astryxdesign/core/Spinner';
import { StatusDot } from '@astryxdesign/core/StatusDot';
import type { AgentView } from '../../types/thread.js';
import type * as S from '../../types/server.js';
import { useStore } from '../../store.js';
import { api } from '../../api.js';
import { errorInfo } from '../../lib/errors.js';
import { TOOL_STATUS_TITLES, parseToolDisplay, toolLabel } from '../../lib/tool-meta.js';
import {
  agentMeta,
  agentStatusDotVariant,
  agentStatusLabel,
  agentTitle,
  manifestFacts,
  splitSubagentResult,
  summarizeAgents
} from '../../lib/agents.js';
import { ActionButton } from '../ui/index.js';
import { ProcessChevron, isSummaryClick, useSecondTick } from './process-helpers.js';
import { ProcessKindIcon } from './ProcessKindIcon.js';
import { ProcessScrollViewport } from './ProcessScrollViewport.js';

/** 子智能体折叠组：运行中以克制流光呈现摘要，展开后限高 280px 内部滑动。 */
export const AgentGroup = memo(function AgentGroup({ agents }: { agents: Record<string, AgentView> }) {
  const list = Object.values(agents || {});
  const hasRunning = list.some((agent) => agent.status === 'running');
  const sessionLive = useStore((state) => hasRunning && state.running);
  const [open, setOpen] = useState(false);
  if (!list.length) return null;
  const effective = sessionLive
    ? list
    : list.map((agent) => (agent.status === 'running' ? { ...agent, status: 'stopped' as const } : agent));
  const summary = summarizeAgents(effective);
  return (
    <details
      className={`agent-group${summary.running > 0 ? ' is-live' : ''}`}
      open={open}
      onToggle={(event) => setOpen(event.currentTarget.open)}
    >
      <summary className="agent-group-head">
        {summary.running > 0 && <Spinner size="sm" shade="subtle" aria-hidden="true" />}
        {!summary.running && summary.failed > 0 && <StatusDot variant="error" label="有子智能体失败" aria-hidden="true" />}
        <span className={`agent-group-label${summary.running > 0 ? ' pilot-shimmer process-live-shimmer' : ''}`}>
          {summary.text}
        </span>
        <span className="tool-group-chevron" aria-hidden="true"><ProcessChevron /></span>
      </summary>
      {open && (
        <ProcessScrollViewport active className="agent-group-list" followKey={list.length}>
          {list.map((agent) => <AgentCard key={agent.id} agent={agent} />)}
        </ProcessScrollViewport>
      )}
    </details>
  );
});

const AgentCard = memo(function AgentCard({ agent }: { agent: AgentView }) {
  const sessionId = useStore((state) => state.sessionId);
  const sessionLive = useStore((state) => agent.status === 'running' && state.running);
  const live = agent.status === 'running' && sessionLive;
  useSecondTick(live);
  // 回传正文末尾的 <subagent_result> / <worktree> 是给父模型合并用的清单，不该原样糊在界面上
  const split = splitSubagentResult(agent.result);
  const facts = manifestFacts(split);
  const tools = (agent.tools || []).length;
  const ms = agent.startedAt ? ((live ? Date.now() : (agent.finishedAt || Date.now())) - agent.startedAt) : null;
  const status = live ? agent.status : (agent.status === 'running' ? 'stopped' : agent.status);
  const [open, setOpen] = useState(false);
  const [showDetail, setShowDetail] = useState(false);
  const [detail, setDetail] = useState<S.SubagentServiceDetail | null>(null);
  const [detailError, setDetailError] = useState('');
  const [busy, setBusy] = useState<'' | 'detail' | 'cancel' | 'merge' | 'discard' | 'steer'>('');
  const [worktreeCleared, setWorktreeCleared] = useState(false);
  const [actionNote, setActionNote] = useState('');
  const [steerText, setSteerText] = useState('');

  const worktreeBranch = worktreeCleared ? '' : (detail?.agent?.worktreeBranch ?? agent.worktreeBranch ?? '');
  const hasUnmergedWorktree = !worktreeCleared && (
    detail ? Boolean(detail.agent?.hasUnmergedWorktree) : Boolean(agent.worktreePath)
  );

  const loadDetail = useCallback(async () => {
    if (!sessionId || !agent.id) return;
    setBusy('detail');
    setDetailError('');
    try {
      const loaded = await api.subagentDetail(sessionId, agent.id);
      setDetail(loaded);
      if (loaded?.agent && !loaded.agent.hasUnmergedWorktree) {
        setWorktreeCleared(true);
      }
    } catch (error) {
      setDetailError(errorInfo(error).message || '读取子代理详情失败');
    } finally {
      setBusy('');
    }
  }, [sessionId, agent.id]);

  const toggleDetail = () => {
    if (showDetail) {
      setShowDetail(false);
      return;
    }
    setShowDetail(true);
    void loadDetail();
  };

  const handleCancel = async () => {
    if (!sessionId || busy) return;
    setBusy('cancel');
    try {
      const res = await api.subagentCancel(sessionId, agent.id, false);
      const message = res?.message || '已中止子代理';
      setActionNote(message);
      useStore.getState().showNotice(message);
      if (showDetail) void loadDetail();
    } catch (error) {
      const msg = errorInfo(error).message || '中止失败';
      setActionNote(msg);
      useStore.getState().showNotice(`中止失败：${msg}`);
    } finally {
      setBusy('');
    }
  };

  const handleMerge = async () => {
    if (!sessionId || busy) return;
    setBusy('merge');
    try {
      const merged = await api.subagentMerge(sessionId, agent.id, { allowConflicts: false, deleteBranch: true });
      setWorktreeCleared(Boolean(merged?.cleaned));
      const note = merged?.note || '已三方合入主工作区并清理临时分支';
      setActionNote(note);
      useStore.getState().showNotice(note);
      void useStore.getState().loadChanges();
      if (showDetail) void loadDetail();
    } catch (error) {
      const info = errorInfo(error);
      const errMsg = info.message || '';
      if (info.status === 409 && errMsg.includes('冲突')) {
        const confirmed = await useStore.getState().askConfirm({
          title: '合并存在文本冲突',
          message: `${errMsg}\n\n是否把冲突标记写入主工作区文件，由你或 AI 解决冲突？（冲突未解前会安全保留临时分支作备份）`,
          confirmText: '写入冲突标记',
          danger: true
        });
        if (confirmed) {
          try {
            const merged = await api.subagentMerge(sessionId, agent.id, { allowConflicts: true, deleteBranch: false });
            setWorktreeCleared(Boolean(merged?.cleaned));
            const note = merged?.note || '已写入冲突标记';
            setActionNote(note);
            useStore.getState().showNotice(note);
            void useStore.getState().loadChanges();
            if (showDetail) void loadDetail();
          } catch (retryError) {
            const msg = errorInfo(retryError).message || '合入失败';
            setActionNote(msg);
            useStore.getState().showNotice(`合入失败：${msg}`);
          }
        }
      } else {
        setActionNote(errMsg || '合入失败');
        useStore.getState().showNotice(`合入失败：${errMsg || '未知错误'}`);
      }
    } finally {
      setBusy('');
    }
  };

  const handleSteer = async () => {
    const trimmed = steerText.trim();
    if (!sessionId || !trimmed || busy) return;
    setBusy('steer');
    try {
      const res = await api.subagentSteer(sessionId, agent.id, trimmed);
      setSteerText('');
      const msg = res?.message || '已投递实时纠偏消息';
      setActionNote(msg);
      useStore.getState().showNotice(msg);
    } catch (error) {
      const msg = errorInfo(error).message || '纠偏投递失败';
      setActionNote(msg);
      useStore.getState().showNotice(`纠偏失败：${msg}`);
    } finally {
      setBusy('');
    }
  };

  const handleDiscard = async () => {
    if (!sessionId || busy) return;
    const confirmed = await useStore.getState().askConfirm({
      title: '丢弃子代理 Worktree 分支',
      message: `将删除分支 ${worktreeBranch || agent.id} 及其独立目录中尚未合入的全部改动，且不会修改主工作区。确认丢弃吗？`,
      confirmText: '确认丢弃',
      danger: true
    });
    if (!confirmed) return;
    setBusy('discard');
    try {
      await api.subagentDiscard(sessionId, agent.id);
      setWorktreeCleared(true);
      setActionNote('已丢弃该子代理的独立 Worktree 分支');
      useStore.getState().showNotice('已丢弃子代理 Worktree 分支');
      if (showDetail) void loadDetail();
    } catch (error) {
      const msg = errorInfo(error).message || '丢弃失败';
      setActionNote(msg);
      useStore.getState().showNotice(`丢弃失败：${msg}`);
    } finally {
      setBusy('');
    }
  };

  const modeBadge = agent.isolation === 'worktree' || worktreeBranch
    ? 'Worktree'
    : (agent.mode === 'write' ? '可写' : (agent.role === 'verifier' ? '验证' : ''));

  return (
    <details
      className={`tool-group agent-card is-${status || 'stopped'}`}
      data-agent-id={agent.id}
      open={open}
      onClick={(event) => { if (isSummaryClick(event)) setOpen(!open); }}
    >
      <summary className="tool-group-head agent-head">
        <StatusDot variant={agentStatusDotVariant(status)} label={agentStatusLabel(status)} aria-hidden="true" />
        <span className="tool-group-label agent-name" title={agent.task}>
          {agent.name || agentTitle(agent.task) || agent.id}
        </span>
        {agent.role && <span className="agent-badge mono">{agent.role}</span>}
        {modeBadge && <span className="agent-badge">{modeBadge}</span>}
        {agent.background && <span className="agent-badge">后台</span>}
        <span className="agent-state">{agentStatusLabel(status)}</span>
        <span className="tool-group-count tabular-nums">{agentMeta({ tools, ms, status })}</span>
        <span className="tool-group-chevron" aria-hidden="true"><ProcessChevron /></span>
      </summary>
      {open && (
        <div className="agent-body">
          <p className="agent-brief">{agent.task}</p>
          {Boolean(agent.ownedPaths?.length) && (
            <p className="agent-result-facts">负责范围：{agent.ownedPaths?.join('、')}</p>
          )}
          {hasUnmergedWorktree && (
            <div className="agent-worktree-bar" data-agent-worktree={worktreeBranch || agent.id}>
              <span className="agent-worktree-info">
                独立分支 <code className="mono">{worktreeBranch || 'worktree'}</code>
                {(agent.changedFiles?.length || detail?.worktreePreview?.files?.length)
                  ? ` · ${detail?.worktreePreview?.files?.length ?? agent.changedFiles?.length ?? 0} 个改动文件待审阅`
                  : ' · 有未合入改动'}
              </span>
              <div className="agent-actions-inline">
                <ActionButton
                  variant="secondary"
                  size="sm"
                  label={busy === 'merge' ? '合入中…' : '三方合入主工作区'}
                  isLoading={busy === 'merge'}
                  disabled={Boolean(busy) || live}
                  onClick={() => void handleMerge()}
                />
                <ActionButton
                  variant="ghost"
                  size="sm"
                  label="丢弃分支"
                  disabled={Boolean(busy) || live}
                  onClick={() => void handleDiscard()}
                />
              </div>
            </div>
          )}
          <div className="agent-card-toolbar">
            {sessionId && (
              <>
                <ActionButton
                  variant="ghost"
                  size="sm"
                  label="侧栏查看"
                  onClick={() => useStore.getState().setUi({
                    inspectorOpen: true,
                    inspectorTab: 'agents',
                    selectedSubagentId: agent.id,
                    ideMode: false
                  })}
                />
                <ActionButton
                  variant="ghost"
                  size="sm"
                  label={showDetail ? '收起子会话与 Diff' : '查看子会话与 Diff'}
                  isLoading={busy === 'detail'}
                  disabled={busy === 'cancel' || busy === 'merge' || busy === 'discard'}
                  onClick={toggleDetail}
                />
              </>
            )}
            {live && sessionId && (
              <ActionButton
                variant="danger"
                size="sm"
                label="中止"
                isLoading={busy === 'cancel'}
                disabled={Boolean(busy)}
                onClick={() => void handleCancel()}
              />
            )}
            {actionNote && <span className="agent-action-note" role="status">{actionNote}</span>}
          </div>
          {live && sessionId && (
            <form
              className="agent-steer-form"
              onSubmit={(event) => {
                event.preventDefault();
                void handleSteer();
              }}
            >
              <input
                type="text"
                className="agent-steer-input"
                placeholder="给该运行中的子代理发一条实时纠偏指令…"
                value={steerText}
                onChange={(event) => setSteerText(event.target.value)}
                disabled={busy === 'steer'}
              />
              <ActionButton
                variant="secondary"
                size="sm"
                label={busy === 'steer' ? '发送中…' : '发送纠偏'}
                disabled={Boolean(busy) || !steerText.trim()}
                onClick={() => void handleSteer()}
              />
            </form>
          )}
          {tools > 0 && (
            <div className="tool-group-list agent-tools">
              {(agent.tools || []).map((tool, index) => {
                const toolStatus = tool.status === 'run' && !sessionLive ? 'interrupted' : tool.status;
                const display = parseToolDisplay(tool);
                return (
                  <div key={index} className="tool-row">
                    <div className="conversation-agent-tool">
                      <ProcessKindIcon kind={display.kind} />
                      <span className="conversation-tool-name">{toolLabel(tool.name)}</span>
                      <span className="tool-args" title={display.fullTarget || undefined}>{display.primary}</span>
                      {display.diff && (
                        <span className="tool-diff tabular-nums">
                          <span className="tool-diff-add">+{display.diff.added}</span>
                          <span className="tool-diff-del">-{display.diff.removed}</span>
                        </span>
                      )}
                      <span className={`conversation-tool-state is-${toolStatus}`}>
                        {(TOOL_STATUS_TITLES[toolStatus] || '状态未知').split('：')[0]}
                      </span>
                    </div>
                  </div>
                );
              })}
            </div>
          )}
          {split.text && (
            <>
              <span className="agent-result-label">结论</span>
              <div className="agent-result"><pre>{split.text}</pre></div>
            </>
          )}
          {facts.length > 0 && <p className="agent-result-facts">{facts.join(' · ')}</p>}
          {showDetail && (
            <div className="agent-detail-drawer" data-agent-detail={agent.id}>
              {detailError && <p className="agent-action-note" role="alert">{detailError}</p>}
              {detail?.worktreePreview && detail.worktreePreview.files.length > 0 && (
                <div className="agent-detail-section">
                  <span className="agent-result-label">Worktree Diff（{detail.worktreePreview.files.join('、')}）</span>
                  <pre className="agent-diff-preview">{detail.worktreePreview.diff || '（无可展示的文本差异）'}</pre>
                </div>
              )}
              {detail && (
                <div className="agent-detail-section">
                  <span className="agent-result-label">子会话记录（{detail.messages.length} 条消息）</span>
                  {detail.messages.length === 0 ? (
                    <p className="agent-action-note">暂无持久化消息记录。</p>
                  ) : (
                    <div className="agent-transcript-list">
                      {detail.messages.filter((msg) => msg.role !== 'system').slice(-12).map((msg, idx) => (
                        <div key={idx} className={`agent-transcript-item is-${msg.role}`}>
                          <span className="agent-transcript-role mono">{msg.role}</span>
                          <pre className="agent-transcript-text">{(msg.content || '').slice(0, 1200)}</pre>
                        </div>
                      ))}
                    </div>
                  )}
                </div>
              )}
            </div>
          )}
        </div>
      )}
    </details>
  );
});
