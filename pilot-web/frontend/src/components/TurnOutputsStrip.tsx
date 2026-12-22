import { useEffect, useState } from 'react';
import { api } from '../api.js';
import { useStore } from '../store.js';
import { countChangeFiles } from '../lib/changes.js';
import { isCommandActive } from '../lib/command-tasks.js';
import { navigateToDiff, navigateToFile, navigateToIdeOrInspector } from '../lib/navigation.js';
import type { ThreadRow, PlanItem } from '../types/thread.js';
import type { CommandTask } from '../types/store.js';
import { ActionButton } from './ui/ActionButton.js';

const NO_TASKS: CommandTask[] = [];
const NO_PLAN: PlanItem[] = [];

function shortPathName(path: string): string {
  return path.split(/[\\/]/).filter(Boolean).pop() || path;
}

export interface TurnOutputItem {
  id: 'agents' | 'plan' | 'products' | 'changes' | 'preview' | 'commands' | 'instructions';
  label: string;
  countText?: string;
  title: string;
  inspectorTab?: string;
}

export function buildTurnOutputItems(input: {
  agentsTotal: number;
  agentsRunning: number;
  planDone: number;
  planTotal: number;
  productCount: number;
  changeCount: number;
  previewPath?: string;
  commandsTotal: number;
  commandsRunning: number;
  showInstructions?: boolean;
}): TurnOutputItem[] {
  const items: TurnOutputItem[] = [];
  if (input.agentsTotal > 0) {
    items.push({
      id: 'agents',
      label: '子代理',
      countText: input.agentsRunning > 0 ? `${input.agentsRunning}/${input.agentsTotal}` : String(input.agentsTotal),
      title: '在侧栏查看子代理对话与待审批动作',
      inspectorTab: 'agents'
    });
  }
  if (input.planTotal > 0) {
    items.push({
      id: 'plan',
      label: '目标',
      countText: `${input.planDone}/${input.planTotal}`,
      title: '展开本轮目标与步骤清单'
    });
  }
  if (input.productCount > 0) {
    items.push({
      id: 'products',
      label: '产物',
      countText: String(input.productCount),
      title: '在侧栏查看交付物与审核状态',
      inspectorTab: 'products'
    });
  }
  if (input.changeCount > 0) {
    items.push({
      id: 'changes',
      label: '改过的文件',
      countText: String(input.changeCount),
      title: '在侧栏查看代码 Diff 与审阅操作',
      inspectorTab: 'changes'
    });
  }
  const trimmedPreview = (input.previewPath || '').trim();
  if (trimmedPreview) {
    items.push({
      id: 'preview',
      label: '打开的文件',
      countText: shortPathName(trimmedPreview),
      title: `查看 ${trimmedPreview}`,
      inspectorTab: 'preview'
    });
  }
  if (input.commandsTotal > 0) {
    items.push({
      id: 'commands',
      label: '命令',
      countText: input.commandsRunning > 0 ? `${input.commandsRunning} 运行中` : String(input.commandsTotal),
      title: '在侧栏查看命令任务与输出',
      inspectorTab: 'commands'
    });
  }
  if (input.showInstructions) {
    items.push({
      id: 'instructions',
      label: '项目说明',
      title: '编辑工作区根目录 AGENTS.md，查看 .pilot/rules 规则',
      inspectorTab: 'instructions'
    });
  }
  return items;
}

function countThreadArtifactBlocks(rows: readonly ThreadRow[]): number {
  let count = 0;
  for (const row of rows) {
    if (row.type !== 'turn') continue;
    const seenCallIds = new Set<string>();
    for (const tool of row.tools) {
      if (String(tool?.name || '').toLowerCase() === 'publish_artifact') {
        seenCallIds.add(tool.callId);
        count += 1;
      }
    }
    for (const block of row.blocks || []) {
      const name = String(block.toolCall?.name || '').toLowerCase();
      const callId = block.toolCall?.callId || '';
      if (name === 'publish_artifact' && (!callId || !seenCallIds.has(callId))) { count += 1; }
    }
  }
  return count;
}

/** 底部上下文胶囊清单：仅列出非空产出项，点击直接打开对应侧栏页签。 */
export function TurnOutputsStrip({ hasPinnedPlan = false }: { hasPinnedPlan?: boolean } = {}) {
  const sessionId = useStore((state) => state.sessionId);
  const workbenchLayout = useStore((state) => state.ui.workbenchLayout || 'coding');
  const changeCount = useStore((state) => countChangeFiles(state.changeReport).display);
  const previewPath = useStore((state) => state.ui.previewPath || '');
  const agentsMap = useStore((state) => state.agents);
  const planItems = useStore((state) => state.planItems || NO_PLAN);
  const commandTasks = useStore((state) => state.commandTasks || NO_TASKS);
  const threadArtifactCount = useStore((state) => countThreadArtifactBlocks(state.thread.rows));
  const lastRunId = useStore((state) => state.lastRunId);
  const [fetchedProducts, setFetchedProducts] = useState(0);

  useEffect(() => {
    if (!sessionId) {
      setFetchedProducts(0);
      return;
    }
    const controller = new AbortController();
    api.workProducts(sessionId, controller.signal)
      .then((list) => {
        if (!controller.signal.aborted && Array.isArray(list)) { setFetchedProducts(list.length); }
      })
      .catch(() => {});
    return () => controller.abort();
  }, [sessionId, lastRunId, threadArtifactCount]);

  const agentValues = Object.values(agentsMap || {});
  const agentsTotal = agentValues.length;
  const agentsRunning = agentValues.filter((item) => ['running', 'waiting_approval', 'paused'].includes(item.status)).length;
  const planTotal = planItems.length;
  const planDone = planItems.filter((item) => item.status === 'completed' || item.status === 'done').length;
  const commandsTotal = workbenchLayout === 'knowledge' ? 0 : commandTasks.length;
  const commandsRunning = workbenchLayout === 'knowledge'
    ? 0
    : commandTasks.filter((task) => isCommandActive(task)).length;
  const productCount = Math.max(fetchedProducts, threadArtifactCount);
  const hasOutputs =
    agentsTotal > 0
    || planTotal > 0
    || productCount > 0
    || (workbenchLayout !== 'knowledge' && changeCount > 0)
    || Boolean(previewPath.trim())
    || commandsTotal > 0;
  const showInstructions = Boolean(hasOutputs);

  const items = buildTurnOutputItems({
    agentsTotal,
    agentsRunning,
    planDone,
    planTotal: hasPinnedPlan ? 0 : planTotal,
    productCount,
    changeCount: workbenchLayout === 'knowledge' ? 0 : changeCount,
    previewPath,
    commandsTotal,
    commandsRunning,
    showInstructions
  });

  if (items.length === 0) return null;

  const activateOutput = (item: TurnOutputItem) => {
    if (item.inspectorTab) {
      if (item.id === 'agents') {
        const preferred = agentValues.find((agent) => agent.status === 'waiting_approval')
          || agentValues.find((agent) => agent.status === 'running')
          || agentValues[0];
        navigateToIdeOrInspector('agents', { uiPatch: { selectedSubagentId: preferred?.id ?? null } });
        return;
      }
      if (item.id === 'changes') {
        void navigateToDiff();
        return;
      }
      if (item.id === 'preview') {
        const state = useStore.getState();
        if (state.ui.ideMode) {
          if (previewPath.trim()) void navigateToFile(previewPath.trim());
          else navigateToIdeOrInspector('files');
          return;
        }
        const keepChanges = state.ui.inspectorOpen
          && (state.ui.inspectorTab === 'changes' || state.ui.returnInspectorTab === 'changes');
        state.setUi({
          inspectorOpen: true,
          inspectorTab: 'preview',
          returnInspectorTab: keepChanges ? 'changes' : null
        });
        return;
      }
      if (item.id === 'commands') {
        navigateToIdeOrInspector('commands');
        return;
      }
      if (item.id === 'products') {
        navigateToIdeOrInspector('products');
        return;
      }
      if (item.id === 'instructions') {
        navigateToIdeOrInspector('instructions');
        return;
      }
      return;
    }
    if (item.id === 'plan') {
      const el = document.querySelector<HTMLDetailsElement>('.task-contract');
      if (el) {
        el.open = true;
        el.scrollIntoView?.({ block: 'nearest' });
      }
    }
  };

  return (
    <div id="turn-outputs-strip" className="turn-outputs-strip" role="region" aria-label="本轮产出清单">
      <div className="turn-outputs-items">
        {items.map((item) => (
          <ActionButton
            key={item.id}
            id={`turn-output-${item.id}`}
            variant="ghost"
            size="xs"
            className="turn-output-pill"
            title={item.title}
            label={`${item.label}${item.countText ? ` ${item.countText}` : ''}`}
            onClick={() => activateOutput(item)}
          >
            <span className="turn-output-label">{item.label}</span>
            {item.countText && <span className="turn-output-count tabular-nums">{item.countText}</span>}
          </ActionButton>
        ))}
      </div>
    </div>
  );
}
