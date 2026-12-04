import test from 'node:test';
import assert from 'node:assert/strict';
import { produce } from 'immer';
import { applyEvent, initialThread, restoreLiveOutput } from '../src/thread-reducer.ts';
import { groupBlocksForDisplay, mergeTurnBlocks, resolveTurnBlocks } from '../src/lib/assistant-blocks.ts';
import { buildThreadTranscript } from '../src/lib/transcript.ts';

function baseState() {
  return {
    thread: initialThread(),
    ui: { notice: null },
    timeline: [],
    pendingInputs: [],
    queue: [],
    pendingApprovals: {},
    pendingQuestions: {},
    pendingArbitrations: {},
    agents: {},
    running: false,
    runUsage: null,
    contextStatus: null
  };
}

function lastTurn(state) {
  return state.thread.rows.findLast(row => row.type === 'turn');
}

test('对抗：作废块不可通过更高 revision 的持久事件、预览或断线快照复活（含派生字段校验）', () => {
  let state = baseState();
  state = produce(state, draft => {
    applyEvent(draft, { sequence: 1, type: 'run.started', runId: 'r_res', payload: { input: '测试复活攻击' } }, { live: true });
    applyEvent(draft, { sequence: 1, type: 'assistant.block.preview', runId: 'r_res', payload: { blockId: 'r_res:0:0', ordinal: 0, kind: 'text', revision: 1, delta: '草稿' } }, { live: true });
    applyEvent(draft, { sequence: 2, type: 'assistant.block', runId: 'r_res', payload: { blockId: 'r_res:0:0', ordinal: 0, kind: 'text', revision: 2, settled: false, aborted: true } }, { live: true });
    // 攻击：试图用更高 revision 的 settled 块、preview、snapshot 复活同一 blockId
    applyEvent(draft, { sequence: 3, type: 'assistant.block', runId: 'r_res', payload: { blockId: 'r_res:0:0', ordinal: 0, kind: 'text', revision: 99, text: '恶意复活正文', settled: true, phase: 'final' } }, { live: true });
    applyEvent(draft, { sequence: 3, type: 'assistant.block.preview', runId: 'r_res', payload: { blockId: 'r_res:0:0', ordinal: 0, kind: 'text', revision: 100, delta: '恶意复活预览', phase: 'final' } }, { live: true });
    restoreLiveOutput(draft, {
      runId: 'r_res',
      previewId: 'p1',
      previewOffset: 10,
      baseSequence: 3,
      historyRevision: 1,
      text: '',
      reasoning: '',
      complete: true,
      blocks: [{ blockId: 'r_res:0:0', ordinal: 0, kind: 'text', revision: 101, settled: false, text: '恶意复活快照', phase: 'final' }]
    });
  });

  const turn = lastTurn(state);
  assert.deepEqual(resolveTurnBlocks(turn), [], '已作废块不得重新出现在活跃块列表中');
  assert.equal(turn.blocks.find(b => b.blockId === 'r_res:0:0')?.aborted, true, '底层块记录必须保留 aborted 终态');
  assert.equal(turn.reply.text, '', '派生 reply.text 不得被复活块污染');
  assert.equal(turn.reply.preview, '', '派生 reply.preview 不得被复活块污染');
  assert.deepEqual(turn.commentaries, [], '派生 commentaries 不得被复活块污染');
});

test('对抗：assistant.delta 先于首个 assistant.block 到达同一回合时不得造成正文双倍拼接', () => {
  let state = baseState();
  state = produce(state, draft => {
    applyEvent(draft, { sequence: 1, type: 'run.started', runId: 'r_ord', payload: { input: '乱序双写' } }, { live: true });
    applyEvent(draft, { sequence: 2, type: 'assistant.delta', runId: 'r_ord', payload: { text: '唯一答复正文' } }, { live: true });
    applyEvent(draft, { sequence: 3, type: 'assistant.block', runId: 'r_ord', payload: { blockId: 'r_ord:0:0', ordinal: 0, kind: 'text', revision: 1, text: '唯一答复正文', settled: true, phase: 'final' } }, { live: true });
  });

  const turn = lastTurn(state);
  assert.equal(turn.reply.text, '唯一答复正文', '切换为原生块时必须重算派生字段，不得把旧 delta 拼两遍');
  assert.equal(resolveTurnBlocks(turn).length, 1);
});

test('对抗：原型链关键字 blockId/callId（__proto__/constructor/toString）不泄露原型也不崩溃', () => {
  let state = baseState();
  state = produce(state, draft => {
    applyEvent(draft, { sequence: 1, type: 'run.started', runId: 'r_proto', payload: { input: '原型链污染测试' } }, { live: true });
    applyEvent(draft, {
      sequence: 2,
      type: 'assistant.block',
      runId: 'r_proto',
      payload: {
        blockId: 'constructor',
        ordinal: 0,
        kind: 'tool',
        revision: 1,
        settled: true,
        toolCall: { callId: 'toString', name: 'read_file', args: 'a.ts', status: 'ok', body: 'ok', meta: '1 ms' }
      }
    }, { live: true });
    applyEvent(draft, {
      sequence: 3,
      type: 'assistant.block',
      runId: 'r_proto',
      payload: { blockId: '__proto__', ordinal: 1, kind: 'text', revision: 1, settled: true, phase: 'final', text: '安全正文' }
    }, { live: true });
  });

  const turn = lastTurn(state);
  const blocks = resolveTurnBlocks(turn);
  const segments = groupBlocksForDisplay(blocks, turn);
  assert.equal(blocks.length, 2);
  const toolSeg = segments.find(s => s.kind === 'tools');
  assert.ok(toolSeg);
  assert.equal(toolSeg.tools[0].callId, 'toString');
  assert.equal(toolSeg.tools[0].name, 'read_file');
  assert.equal(typeof toolSeg.tools[0].status, 'string');
  assert.equal(({}).polluted, undefined);
});

test('对抗：畸形载荷（NaN 序号、未知块类型、空 toolCall、坏快照）静默防御且不破坏有效块', () => {
  let state = baseState();
  state = produce(state, draft => {
    applyEvent(draft, { sequence: 1, type: 'run.started', runId: 'r_bad', payload: { input: '畸形测试' } }, { live: true });
    applyEvent(draft, { sequence: 2, type: 'assistant.block', runId: 'r_bad', payload: { blockId: 'r_bad:0:0', ordinal: 0, kind: 'text', revision: 1, text: '有效正文', settled: true, phase: 'final' } }, { live: true });
    // 注入各种畸形事件
    applyEvent(draft, { sequence: 3, type: 'assistant.block', runId: 'r_bad', payload: { blockId: '', ordinal: 1, kind: 'text', revision: 1, text: '空ID', settled: true } }, { live: true });
    applyEvent(draft, { sequence: 4, type: 'assistant.block', runId: 'r_bad', payload: { blockId: 'r_bad:0:badkind', ordinal: Number.NaN, kind: 'future_chart_v9', revision: Number.NaN, text: '未知类型', settled: true } }, { live: true });
    applyEvent(draft, { sequence: 5, type: 'assistant.block.preview', runId: 'r_bad', payload: { blockId: 'r_bad:0:badtool', ordinal: 2, kind: 'tool', revision: 1, toolCall: null } }, { live: true });
    restoreLiveOutput(draft, {
      runId: 'r_bad',
      previewId: 'p2',
      previewOffset: 1,
      baseSequence: 4,
      historyRevision: 1,
      text: '',
      reasoning: '',
      complete: true,
      blocks: [null, { blockId: '', kind: 'text', ordinal: 0, revision: 1, settled: false }, { blockId: 'r_bad:0:unknown', kind: 'unknown', ordinal: 3, revision: 1, settled: false, text: 'bad' }]
    });
  });

  const turn = lastTurn(state);
  const blocks = resolveTurnBlocks(turn);
  assert.equal(blocks.length, 1, '畸形/未知类型块不得混入活跃块');
  assert.equal(blocks[0].text, '有效正文');
});

test('对抗：跨页合并时一侧标记作废的块不得被另一侧草稿覆盖复活', () => {
  const older = {
    type: 'turn',
    key: 't1',
    runId: 'r_merge',
    runIds: ['r_merge'],
    hasNativeBlocks: true,
    blocks: [{ blockId: 'r_merge:0:0', ordinal: 0, kind: 'text', revision: 2, settled: false, aborted: true, text: '作废草稿', runId: 'r_merge' }],
    abortedBlockIds: ['r_merge:0:0'],
    reply: { text: '', preview: '', live: false },
    commentaries: [],
    tools: [],
    toolIndex: {},
    agents: []
  };
  const newer = {
    type: 'turn',
    key: 't2',
    runId: 'r_merge',
    runIds: ['r_merge'],
    hasNativeBlocks: true,
    blocks: [
      { blockId: 'r_merge:0:0', ordinal: 0, kind: 'text', revision: 5, settled: true, text: '幽灵复活', runId: 'r_merge' },
      { blockId: 'r_merge:1:0', ordinal: 0, kind: 'text', revision: 1, settled: true, phase: 'final', text: '合法重试正文', runId: 'r_merge' }
    ],
    reply: { text: '合法重试正文', preview: '', live: false },
    commentaries: [],
    tools: [],
    toolIndex: {},
    agents: []
  };
  const merged = mergeTurnBlocks(older, newer);
  const combinedTurn = { ...newer, ...merged };
  const active = resolveTurnBlocks(combinedTurn);
  assert.equal(active.length, 1);
  assert.equal(active[0].blockId, 'r_merge:1:0');
  assert.equal(active[0].text, '合法重试正文');
});

test('对抗：线程导出闭合未闭合围栏、脱敏密钥、过滤子代理工具并兼容新旧混合回合', () => {
  const rows = [
    { type: 'user', key: 'u1', sequence: 1, text: '导出对抗' },
    {
      type: 'turn',
      key: 't1',
      runId: 'r1',
      hasNativeBlocks: false,
      reply: { text: '旧回合代码：\n```ts\nconst token = "sk-proj-secret1234567890";', preview: '', live: false },
      commentaries: [],
      tools: [],
      toolIndex: {},
      agents: []
    },
    {
      type: 'turn',
      key: 't2',
      runId: 'r2',
      hasNativeBlocks: true,
      blocks: [
        { blockId: 'r2:0:0', ordinal: 0, kind: 'tool', revision: 1, settled: true, toolCall: { callId: 'c1', name: 'read_file', args: 'a.ts', status: 'ok' } },
        { blockId: 'r2:0:1', ordinal: 1, kind: 'tool', revision: 1, settled: true, toolCall: { callId: 'c2', name: 'sub_secret_tool', args: 'b.ts', status: 'ok', agentId: 'agent-1' } },
        { blockId: 'r2:0:2', ordinal: 2, kind: 'text', revision: 1, settled: true, phase: 'final', text: '新回合携带 Bearer my_super_secret_token_999' }
      ],
      reply: { text: '', preview: '', live: false },
      commentaries: [],
      tools: [],
      toolIndex: {},
      agents: []
    }
  ];
  const md = buildThreadTranscript({ title: '对抗导出', rows });
  assert.equal(md.includes('sk-proj-secret1234567890'), false, '必须脱敏 API Key');
  assert.equal(md.includes('my_super_secret_token_999'), false, '必须脱敏 Bearer Token');
  assert.equal(md.includes('sub_secret_tool'), false, '必须过滤子代理工具');
  assert.ok(md.includes('> 工具调用：read_file a.ts'));
  // 检查未闭合的 ```ts 围栏已被自动闭合
  assert.equal((md.match(/```/g) || []).length % 2, 0, '未闭合代码块围栏必须自动闭合');
});
