import { useEffect, useState } from 'react';
import { Popover } from '@astryxdesign/core/Popover';
import { sumChangeLines } from '../../lib/changes.js';
import { commandStatusLabel, isCommandActive } from '../../lib/command-tasks.js';
import { useStore } from '../../store.js';
import type { CommandTask } from '../../types/store.js';
import { Icon } from '../Icon.js';
import { ActionButton } from '../ui/ActionButton.js';
import { IconActionButton } from '../ui/IconActionButton.js';
import { setWorkbenchIdeMode } from './useWorkbenchShell.js';
import './workbench-overview.css';

function ReviewSummary({ sessionId }: { sessionId: string | null }) {
  const report = useStore(state => state.changeReport);
  const state = useStore(state => state.changesState);
  const workspace = useStore(state => state.workspace);
  useEffect(() => {
    if (sessionId) void useStore.getState().loadChanges();
  }, [sessionId, workspace]);
  if (!sessionId) return <span>—</span>;
  if (state === 'error' || report?.error) return <span>读取失败</span>;
  if (!report || state === 'loading' || state === 'restoring') return <span>读取中…</span>;
  if (!report.gitRepository) return <span>非 Git 工作区</span>;
  const files = report.files || [];
  if (!files.length) return <span>{report.truncated ? '统计不完整' : '工作区干净'}</span>;
  const tracked = files.filter(file => file.status !== '??');
  if (!tracked.length) return <span>{files.length} 个未跟踪</span>;
  const lines = sumChangeLines(tracked);
  if (!lines.known) return <span title={lines.note || undefined}>行数未知</span>;
  if (!lines.added && !lines.removed) return <span>{tracked.length} 个已跟踪文件</span>;
  return (
    <span className="overview-stats">
      {report.truncated && <small>已列文件</small>}
      <span className="overview-diff" aria-label={`新增 ${lines.added} 行，删除 ${lines.removed} 行`}>
        <span>+{lines.added}</span><span>−{lines.removed}</span>
      </span>
    </span>
  );
}

function BackgroundTasks({ sessionId, onOpen }: { sessionId: string; onOpen: (task?: CommandTask) => void }) {
  const tasks = useStore(state => state.commandTasks);
  const error = useStore(state => state.commandTasksError);
  const [ready, setReady] = useState(false);
  const [expanded, setExpanded] = useState(false);
  const [retry, setRetry] = useState(0);
  useEffect(() => {
    let current = true;
    void useStore.getState().loadCommandTasks().then(() => { if (current) setReady(true); });
    return () => { current = false; };
  }, [sessionId, retry]);

  // 服务端按开始时间倒序返回任务；收起时优先呈现仍在运行的后台命令。
  const background = tasks.filter(task => task.background && (!task.sessionId || task.sessionId === sessionId));
  const count = ready && !error ? background.length : null;
  const multiple = count !== null && count > 1;
  const latest = background.find(isCommandActive) || background[0];
  const visible = expanded ? background : latest ? [latest] : [];
  return <>
    <ActionButton variant="ghost" size="sm" className="overview-row"
      label={count === null ? '后台任务' : `后台任务，${count} 个`}
      aria-expanded={multiple ? expanded : undefined} aria-controls={multiple ? 'overview-command-list' : undefined}
      title={multiple ? (expanded ? '收起后台任务' : '查看全部后台任务') : '打开命令面板'}
      onClick={() => multiple ? setExpanded(!expanded) : onOpen()}>
      <span className="overview-row-inner"><Icon name="clock" /><strong>后台任务</strong>
        {count !== null && <span className="overview-activity-count">{count}</span>}
        {multiple ? <span className="overview-all">{expanded ? '收起' : '查看全部'}</span> : <Icon name="chevron" />}
      </span>
    </ActionButton>
    {count ? <div id="overview-command-list" className="overview-commands">
      {visible.map(task => {
        const command = task.command || task.taskId || task.id || '命令';
        return (
          <ActionButton key={task.taskId || task.id} variant="ghost" size="sm" className="overview-row overview-command"
            label={`查看命令日志：${command}，${commandStatusLabel(task)}`} title={command} onClick={() => onOpen(task)}>
            <span className="overview-row-inner"><span className="overview-command-name">{command}</span>
              <span className="overview-command-status">{commandStatusLabel(task)}</span>
            </span>
          </ActionButton>
        );
      })}
    </div> : <div className="overview-task-message">
      <p className="overview-hint" role="status">{error ? '任务读取失败' : ready ? '暂无后台任务' : '正在读取任务…'}</p>
      {error && <ActionButton size="xs" variant="ghost" title={error} label="重试读取后台任务" onClick={() => {
        setReady(false);
        setRetry(value => value + 1);
      }}>重试</ActionButton>}
    </div>}
  </>;
}

function OverviewBody({ sessionId, narrow, close, actions }: {
  actions?: React.ReactNode;
  sessionId: string | null;
  narrow: boolean;
  close: () => void;
}) {
  const workspace = useStore(state => state.workspace || state.draftSession?.workspace);
  const coding = useStore(state => state.ui.workbenchLayout !== 'knowledge');
  const agentCount = useStore(state => Object.keys(state.agents).length);

  function openPanel(tab: string) {
    close();
    setWorkbenchIdeMode(false);
    useStore.getState().setUi({
      inspectorOpen: true, inspectorTab: tab, reviewExpanded: false,
      ...(narrow && { sidebarOpen: false }),
      ...(tab === 'changes' && { reviewRunId: null, changeView: null }),
    });
  }

  const folder = workspace?.split(/[\\/]/).filter(Boolean).pop() || workspace;
  return (
    <section className="workbench-overview" data-workbench-menu-open>
      <header className="overview-heading">
        <span className="overview-mark"><Icon name="overview" /></span>
        <div><h2>工作台概览</h2>{folder && <small title={workspace || undefined}>{folder}</small>}</div>
        <IconActionButton variant="ghost" size="sm" icon={<Icon name="close" />} label="关闭概览" onClick={close} />
      </header>
      {coding && (
        <ActionButton variant="ghost" size="sm" className="overview-row overview-review" label="审阅改动"
          disabled={!sessionId} aria-describedby="overview-review-summary" onClick={() => openPanel('changes')}>
          <span className="overview-row-inner"><Icon name="branch" /><strong>审阅改动</strong>
            <span className="overview-meta" id="overview-review-summary"><ReviewSummary sessionId={sessionId} /></span>
          </span>
        </ActionButton>
      )}
      <div className="overview-shortcuts">
        <ActionButton variant="ghost" size="sm" icon={<Icon name="folder" />} disabled={!workspace && !sessionId} onClick={() => openPanel('preview')}>文件</ActionButton>
        {coding && <ActionButton variant="ghost" size="sm" icon={<Icon name="terminal" />} disabled={!sessionId} onClick={() => openPanel('terminal')}>终端</ActionButton>}
        <ActionButton variant="ghost" size="sm" icon={<Icon name="plug" />} onClick={() => {
          close();
          useStore.getState().setUi({ settingsOpen: true, settingsSection: 'plugins' });
        }}>插件</ActionButton>
      </div>
      {actions && (
        <div className="overview-mobile-actions" onClick={event => {
          if ((event.target as Element).closest('button')) close();
        }}>{actions}</div>
      )}
      <div className="overview-activity">
        {sessionId ? <>
          <ActionButton variant="ghost" size="sm" className="overview-row" label={`子代理，${agentCount} 个`} onClick={() => openPanel('agents')}>
            <span className="overview-row-inner"><Icon name="agents" /><strong>子代理</strong>
              <span className="overview-activity-count">{agentCount}</span><Icon name="chevron" />
            </span>
          </ActionButton>
          {coding && <BackgroundTasks sessionId={sessionId} onOpen={task => {
            openPanel('commands');
            if (task) void useStore.getState().loadCommandLog(task);
          }} />}
        </> : <p className="overview-hint">选择会话后可查看活动</p>}
      </div>
    </section>
  );
}

export function WorkbenchOverview({ narrow, actions }: { narrow: boolean; actions?: React.ReactNode }) {
  const [open, setOpen] = useState(false);
  const sessionId = useStore(state => state.sessionId);
  const epoch = useStore(state => state.sessionEpoch);
  return (
    <Popover label="工作台概览" placement="below" alignment="end" presentation="adaptive"
      width={312} padding={0} isOpen={open} onOpenChange={setOpen} closeButtonLabel="关闭概览"
      content={open && <OverviewBody key={`${sessionId}:${epoch}`} sessionId={sessionId} narrow={narrow} actions={actions} close={() => setOpen(false)} />}>
      {trigger => (
        <ActionButton {...trigger} className="workbench-control" variant={open ? 'secondary' : 'ghost'} size="sm"
          icon={<Icon name="overview" />} isIconOnly={narrow} label="工作台概览" title="工作台概览">概览</ActionButton>
      )}
    </Popover>
  );
}
