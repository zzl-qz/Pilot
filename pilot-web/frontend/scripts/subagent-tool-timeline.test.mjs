import test from 'node:test';
import assert from 'node:assert/strict';
import { produce } from 'immer';
import { applyEvent, initialThread } from '../src/thread-reducer.js';

// 回归：子代理工具时间线永远为空；会话缓存切回丢失子代理与活动流。

function session(live = true) {
  let state = {
    thread: initialThread(), ui: {}, timeline: [], agents: {}, pendingInputs: [], queue: [],
    pendingApprovals: {}, pendingQuestions: {}, contextStatus: null
  };
  let sequence = 0;
  return {
    get state() { return state; },
    send(type, payload = {}, runId = 'run-a') {
      state = produce(state, (draft) => applyEvent(
        draft,
        { type, payload, runId, sequence: ++sequence, timestamp: 1700000000000 + sequence * 1000 },
        { live }
      ));
      return state;
    },
    turn() { return state.thread.rows.findLast((row) => row.type === 'turn'); }
  };
}

for (const live of [true, false]) {
  test(`${live ? 'SSE' : '历史回放'}：子代理的工具调用归到 agent.tools，并同步 turn.agents 与根 agents`, () => {
    const s = session(live);
    s.send('run.started', { input: '并行调研' });
    s.send('subagent.started', { agentId: 'agent-a', task: '读代码' });
    s.send('tool.started', { callId: 'main-1', name: 'grep', summary: '主代理搜索' });
    s.send('tool.started', { callId: 'sub-1', name: 'read_file', summary: 'src/app.ts', agentId: 'agent-a' });
    s.send('tool.completed', { callId: 'sub-1', resultSummary: '文件内容', latencyMs: 42 });

    const turn = s.turn();
    const agent = turn.agents['agent-a'];
    assert.equal(agent.tools.length, 1, '子代理卡片要有自己的执行步骤');
    assert.equal(agent.tools[0].callId, 'sub-1');
    assert.equal(agent.tools[0].status, 'ok', '工具完成后子代理步骤不能停在运行中');
    assert.equal(agent.tools[0].meta, '42 ms');
    assert.deepEqual(turn.tools.map((tool) => tool.callId), ['main-1'], '主代理工具列表不混入子代理的调用');
    assert.deepEqual(s.state.agents['agent-a'].tools.map((tool) => tool.callId), ['sub-1'], '根 agents 是 AgentDock 的数据源');
    assert.equal(s.state.agents['agent-a'].tools[0].status, 'ok', '根 agents 要在 tools 更新之后同步，不能只拿到旧快照');
    assert.equal(agent.tools[0].agentId, 'agent-a');
    assert.equal(agent.latest, s.state.agents['agent-a'].latest, '行内卡片与 AgentDock 显示同一个最新动作');
    assert.match(agent.latest, /src\/app\.ts/, '最新动作要带上正在跑的工具参数');
  });
}

test('未登记的子代理不会把工具挂到不存在的 agent 上', () => {
  const s = session();
  s.send('run.started', { input: '任务' });
  s.send('tool.started', { callId: 'x-1', name: 'grep', summary: '', agentId: 'never-started' });
  const turn = s.turn();
  assert.equal(turn.agents['never-started'], undefined);
  assert.equal(turn.tools.length, 1);
});

test('子代理工具的迟到结果仍然写回它自己的时间线', () => {
  const s = session();
  s.send('run.started', { input: '任务' });
  s.send('subagent.started', { agentId: 'agent-b', task: '验证' });
  s.send('tool.started', { callId: 'b-1', name: 'run_command', summary: 'npm test', agentId: 'agent-b' });
  s.send('user.message', { input: '下一轮' }, 'run-b');
  s.send('run.started', { input: '下一轮' }, 'run-b');
  s.send('tool.completed', { callId: 'b-1', resultSummary: 'ERROR boom', latencyMs: 5 });
  const owner = s.state.thread.rows.find((row) => row.type === 'turn' && row.agents?.['agent-b']);
  assert.equal(owner.agents['agent-b'].tools[0].status, 'error');
});
