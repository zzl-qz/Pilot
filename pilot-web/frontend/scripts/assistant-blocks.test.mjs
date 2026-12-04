import test from 'node:test';
import assert from 'node:assert/strict';
import { produce } from 'immer';
import { initialThread, applyEvent, restoreLiveOutput, prependHistoryPage } from '../src/thread-reducer.js';
import { buildThreadDisplay } from '../src/lib/thread-display.js';
import { buildThreadTranscript } from '../src/lib/transcript.js';
import {
  activeNativeBlocks,
  groupBlocksForDisplay,
  hasVisibleReplyBlock,
  resolveTurnBlocks
} from '../src/lib/assistant-blocks.js';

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

function rng(seed) {
  let state = seed >>> 0;
  return () => {
    state = (Math.imul(state, 1664525) + 1013904223) >>> 0;
    return state / 0x100000000;
  };
}

function lastTurn(state) {
  return state.thread.rows.findLast(row => row.type === 'turn');
}

function reduceEvents(events, { live = true } = {}) {
  let state = baseState();
  for (const event of events) {
    state = produce(state, draft => applyEvent(draft, event, { live }));
  }
  return state;
}

test('属性测试：任意分片、重复投递、过期 revision、重试作废与断线快照下块序列收敛一致', () => {
  for (let seed = 1; seed <= 30; seed += 1) {
    const rand = rng(seed * 7919);
    const runId = `r_${seed}`;
    let seq = 1;
    const events = [
      { sequence: seq, type: 'run.started', runId, timestamp: '2026-12-04T01:00:00Z', payload: { input: `任务 ${seed}` } }
    ];
    let ordinal = 0;
    let attempt = 0;
    const expectedCommentaries = [];
    const expectedTools = [];
    const rounds = 1 + Math.floor(rand() * 3);

    for (let r = 0; r < rounds; r += 1) {
      // 随机重试作废
      if (rand() > 0.45) {
        const abortedId = `${runId}:${attempt}:${ordinal}`;
        events.push({
          sequence: seq,
          type: 'assistant.block.preview',
          runId,
          timestamp: '2026-12-04T01:00:01Z',
          payload: { blockId: abortedId, ordinal, kind: 'text', revision: 1, delta: `作废稿-${r}` }
        });
        events.push({
          sequence: ++seq,
          type: 'assistant.block',
          runId,
          timestamp: '2026-12-04T01:00:02Z',
          payload: { blockId: abortedId, ordinal, kind: 'text', revision: 3, settled: false, aborted: true }
        });
        attempt += 1;
      }

      if (rand() > 0.4) {
        const blockId = `${runId}:${attempt}:${ordinal}`;
        const reasoning = `思考步骤 ${r}`;
        let rev = 0;
        for (let i = 0; i < reasoning.length; i += 2) {
          events.push({
            sequence: seq,
            type: 'assistant.block.preview',
            runId,
            timestamp: '2026-12-04T01:00:03Z',
            payload: { blockId, ordinal, kind: 'reasoning', revision: ++rev, delta: reasoning.slice(i, i + 2) }
          });
        }
        events.push({
          sequence: ++seq,
          type: 'assistant.block',
          runId,
          timestamp: '2026-12-04T01:00:04Z',
          payload: { blockId, ordinal, kind: 'reasoning', revision: ++rev, text: reasoning, settled: true }
        });
        ordinal += 1;
      }

      if (r < rounds - 1) {
        const note = `过程说明 ${r}`;
        expectedCommentaries.push(note);
        const noteId = `${runId}:${attempt}:${ordinal}`;
        let rev = 0;
        for (let i = 0; i < note.length; i += 2) {
          events.push({
            sequence: seq,
            type: 'assistant.block.preview',
            runId,
            timestamp: '2026-12-04T01:00:05Z',
            payload: { blockId: noteId, ordinal, kind: 'text', revision: ++rev, delta: note.slice(i, i + 2) }
          });
        }
        events.push({
          sequence: ++seq,
          type: 'assistant.block',
          runId,
          timestamp: '2026-12-04T01:00:06Z',
          payload: { blockId: noteId, ordinal, kind: 'text', revision: ++rev, text: note, settled: true, phase: 'commentary' }
        });
        ordinal += 1;

        const callId = `call_${r}`;
        expectedTools.push(callId);
        const toolBlockId = `${runId}:${attempt}:${ordinal}`;
        events.push({
          sequence: ++seq,
          type: 'tool.started',
          runId,
          timestamp: '2026-12-04T01:00:07Z',
          payload: { callId, name: 'read_file', summary: `path=f${r}.ts` }
        });
        events.push({
          sequence: seq,
          type: 'assistant.block.preview',
          runId,
          timestamp: '2026-12-04T01:00:07Z',
          payload: { blockId: toolBlockId, ordinal, kind: 'tool', revision: 1, toolCall: { callId, name: 'read_file', args: `path=f${r}.ts`, status: 'run' } }
        });
        events.push({
          sequence: ++seq,
          type: 'tool.completed',
          runId,
          timestamp: '2026-12-04T01:00:08Z',
          payload: { callId, resultSummary: 'OK', latencyMs: 12 }
        });
        events.push({
          sequence: ++seq,
          type: 'assistant.block',
          runId,
          timestamp: '2026-12-04T01:00:08Z',
          payload: { blockId: toolBlockId, ordinal, kind: 'tool', revision: 2, toolCall: { callId, name: 'read_file', args: `path=f${r}.ts`, status: 'ok', body: 'OK', meta: '12 ms' }, settled: true }
        });
        ordinal += 1;
      } else {
        const finalId = `${runId}:${attempt}:${ordinal}`;
        const finalText = `最终结果 seed=${seed}，验证通过。`;
        let rev = 0;
        for (let i = 0; i < finalText.length; i += 3) {
          events.push({
            sequence: seq,
            type: 'assistant.block.preview',
            runId,
            timestamp: '2026-12-04T01:00:09Z',
            payload: { blockId: finalId, ordinal, kind: 'text', revision: ++rev, delta: finalText.slice(i, i + 3) }
          });
        }
        events.push({
          sequence: ++seq,
          type: 'assistant.block',
          runId,
          timestamp: '2026-12-04T01:00:10Z',
          payload: { blockId: finalId, ordinal, kind: 'text', revision: ++rev, text: finalText, settled: true, phase: 'final' }
        });
        // 双写旧 delta 不得重复拼接
        events.push({
          sequence: ++seq,
          type: 'assistant.delta',
          runId,
          timestamp: '2026-12-04T01:00:10Z',
          payload: { text: finalText }
        });
        events.push({
          sequence: ++seq,
          type: 'run.completed',
          runId,
          timestamp: '2026-12-04T01:00:11Z',
          payload: { summary: finalText, changedFiles: [], checks: [] }
        });
      }
    }

    const fullState = reduceEvents(events, { live: true });
    const persistedOnly = events.filter(e => e.type !== 'assistant.block.preview');
    const persistedState = reduceEvents(persistedOnly, { live: false });

    // 随机重复 + 过期乱序预览
    const noisyEvents = [];
    for (let i = 0; i < events.length; i += 1) {
      noisyEvents.push(events[i]);
      if (rand() > 0.5 && events[i].type === 'assistant.block.preview') noisyEvents.push(events[i]);
      if (i > 1 && rand() > 0.7 && events[i - 1].type === 'assistant.block.preview') noisyEvents.push(events[i - 1]);
    }
    const noisyState = reduceEvents(noisyEvents, { live: true });

    // 中途断线快照重连
    const splitAt = Math.max(1, Math.floor(rand() * (events.length - 1)));
    const midState = reduceEvents(events.slice(0, splitAt), { live: true });
    let reconState = reduceEvents(events.slice(0, splitAt).filter(e => e.type !== 'assistant.block.preview'), { live: false });
    const midBlocks = activeNativeBlocks(lastTurn(midState)).filter(b => !b.settled);
    reconState = produce(reconState, draft => {
      restoreLiveOutput(draft, {
        runId,
        previewId: 'snap-1',
        previewOffset: 1,
        baseSequence: draft.thread.cursor,
        historyRevision: 0,
        text: '',
        reasoning: '',
        complete: true,
        blocks: midBlocks
      });
    });
    for (const event of events.slice(splitAt)) {
      reconState = produce(reconState, draft => applyEvent(draft, event, { live: true }));
    }

    const simplify = (state) => activeNativeBlocks(lastTurn(state)).map(b => ({
      blockId: b.blockId,
      ordinal: b.ordinal,
      kind: b.kind,
      phase: b.phase ?? null,
      settled: b.settled,
      text: b.text ?? null,
      toolCall: b.toolCall ? { callId: b.toolCall.callId, status: b.toolCall.status, body: b.toolCall.body ?? '' } : null
    }));

    const expected = simplify(persistedState);
    assert.deepEqual(simplify(fullState), expected, `seed=${seed} 实时流与持久回放必须一致`);
    assert.deepEqual(simplify(noisyState), expected, `seed=${seed} 重复/过期乱序事件必须幂等`);
    assert.deepEqual(simplify(reconState), expected, `seed=${seed} 断线快照重连必须一致`);
    assert.deepEqual(lastTurn(fullState).commentaries, expectedCommentaries);
    assert.equal(lastTurn(fullState).reply.text, `最终结果 seed=${seed}，验证通过。`);
    assert.equal(hasVisibleReplyBlock(lastTurn(fullState)), true);
    assert.deepEqual(
      expected.filter(b => b.kind === 'tool').map(b => b.toolCall.callId),
      expectedTools
    );
  }
});

test('跨端契约测试：与 Java / Android 消费同一事件流产出一致块序列', () => {
  const stream = [
    { sequence: 1, type: 'run.started', runId: 'r1', payload: { input: '排查问题' } },
    { sequence: 1, type: 'assistant.block.preview', runId: 'r1', previewId: 'p1', previewOffset: 1, payload: { blockId: 'r1:0:0', ordinal: 0, kind: 'reasoning', revision: 1, delta: '先定位根因' } },
    { sequence: 2, type: 'assistant.block', runId: 'r1', payload: { blockId: 'r1:0:0', ordinal: 0, kind: 'reasoning', revision: 2, text: '先定位根因', settled: true } },
    { sequence: 2, type: 'assistant.block.preview', runId: 'r1', previewId: 'p1', previewOffset: 2, payload: { blockId: 'r1:0:1', ordinal: 1, kind: 'text', revision: 1, delta: '先读配置。' } },
    { sequence: 3, type: 'assistant.block', runId: 'r1', payload: { blockId: 'r1:0:1', ordinal: 1, kind: 'text', revision: 2, text: '先读配置。', settled: true, phase: 'commentary' } },
    { sequence: 4, type: 'tool.started', runId: 'r1', payload: { callId: 'c1', name: 'read_file', summary: 'path=a.kt' } },
    { sequence: 4, type: 'assistant.block.preview', runId: 'r1', previewId: 'p1', previewOffset: 3, payload: { blockId: 'r1:0:2', ordinal: 2, kind: 'tool', revision: 1, toolCall: { callId: 'c1', name: 'read_file', args: 'path=a.kt', status: 'run' } } },
    { sequence: 5, type: 'tool.completed', runId: 'r1', payload: { callId: 'c1', resultSummary: 'OK', latencyMs: 15 } },
    { sequence: 6, type: 'assistant.block', runId: 'r1', payload: { blockId: 'r1:0:2', ordinal: 2, kind: 'tool', revision: 2, toolCall: { callId: 'c1', name: 'read_file', args: 'path=a.kt', status: 'ok', body: 'OK', meta: '15 ms' }, settled: true } },
    { sequence: 6, type: 'assistant.block.preview', runId: 'r1', previewId: 'p1', previewOffset: 4, payload: { blockId: 'r1:0:3', ordinal: 3, kind: 'text', revision: 1, delta: '错误重复' } },
    { sequence: 7, type: 'assistant.block', runId: 'r1', payload: { blockId: 'r1:0:3', ordinal: 3, kind: 'text', revision: 3, settled: false, aborted: true } },
    { sequence: 7, type: 'assistant.block.preview', runId: 'r1', previewId: 'p1', previewOffset: 5, payload: { blockId: 'r1:1:3', ordinal: 3, kind: 'text', revision: 1, delta: '最终' } },
    { sequence: 7, type: 'assistant.block.preview', runId: 'r1', previewId: 'p1', previewOffset: 6, payload: { blockId: 'r1:1:3', ordinal: 3, kind: 'text', revision: 2, delta: '结论' } },
    { sequence: 7, type: 'assistant.block.preview', runId: 'r1', previewId: 'p1', previewOffset: 7, payload: { blockId: 'r1:1:3', ordinal: 3, kind: 'text', revision: 1, delta: '过期碎片' } },
    { sequence: 8, type: 'assistant.block', runId: 'r1', payload: { blockId: 'r1:1:3', ordinal: 3, kind: 'text', revision: 3, text: '最终结论', settled: true, phase: 'final' } },
    { sequence: 9, type: 'assistant.delta', runId: 'r1', payload: { text: '最终结论' } },
    { sequence: 10, type: 'run.completed', runId: 'r1', payload: { summary: '最终结论', changedFiles: [], checks: [] } }
  ];

  const state = reduceEvents(stream, { live: true });
  const turn = lastTurn(state);
  const blocks = resolveTurnBlocks(turn);
  assert.deepEqual(blocks.map(b => b.blockId), ['r1:0:0', 'r1:0:1', 'r1:0:2', 'r1:1:3']);
  assert.deepEqual(blocks.map(b => b.ordinal), [0, 1, 2, 3]);
  assert.deepEqual(blocks.map(b => b.kind), ['reasoning', 'text', 'tool', 'text']);
  assert.equal(blocks[1].phase, 'commentary');
  assert.equal(blocks[1].text, '先读配置。');
  assert.equal(blocks[2].toolCall.status, 'ok');
  assert.equal(blocks[3].phase, 'final');
  assert.equal(blocks[3].text, '最终结论');

  // 验证与服务端 SessionExport 对齐的块级导出顺序
  const md = buildThreadTranscript({ title: '导出对照', rows: state.thread.rows });
  const uIdx = md.indexOf('### 你\n\n排查问题');
  const cIdx = md.indexOf('### Pilot\n\n先读配置。');
  const tIdx = md.indexOf('> 工具调用：read_file path=a.kt');
  const fIdx = md.indexOf('### Pilot\n\n最终结论');
  assert.ok(uIdx > 0 && cIdx > uIdx && tIdx > cIdx && fIdx > tIdx, md);
});

test('旧会话适配器与跨页合并：无原生块事件重建 provenance=reconstructed，且翻页拆分合并无重复', () => {
  const legacyEvents = [
    { sequence: 1, type: 'run.started', runId: 'old_1', payload: { input: '旧问题' } },
    { sequence: 2, type: 'assistant.reasoning', runId: 'old_1', payload: { text: '旧思考' } },
    { sequence: 3, type: 'assistant.delta', runId: 'old_1', payload: { text: '旧过程' } },
    { sequence: 4, type: 'tool.started', runId: 'old_1', payload: { callId: 'c1', name: 'read_file', summary: 'a.ts' } },
    { sequence: 5, type: 'tool.completed', runId: 'old_1', payload: { callId: 'c1', resultSummary: 'OK', latencyMs: 9 } },
    { sequence: 6, type: 'assistant.delta', runId: 'old_1', payload: { text: '旧回答' } },
    { sequence: 7, type: 'run.completed', runId: 'old_1', payload: { summary: '旧回答', changedFiles: [], checks: [] } }
  ];
  const state = reduceEvents(legacyEvents, { live: false });
  const turn = lastTurn(state);
  assert.equal(turn.hasNativeBlocks, undefined);
  const reconstructed = resolveTurnBlocks(turn);
  assert.ok(reconstructed.every(b => b.provenance === 'reconstructed'));
  assert.deepEqual(reconstructed.map(b => b.kind), ['text', 'reasoning', 'tool', 'text']);
  assert.equal(reconstructed[0].phase, 'commentary');
  assert.equal(reconstructed[3].phase, 'final');
  assert.equal(reconstructed[3].text, '旧回答');

  // 跨页拆分原生块回合
  const page2 = [
    { sequence: 12, type: 'assistant.block', runId: 'r_split', payload: { blockId: 'r_split:0:1', ordinal: 1, kind: 'text', revision: 2, text: '后半回答', settled: true, phase: 'final' } }
  ];
  const page1 = [
    { sequence: 10, type: 'run.started', runId: 'r_split', payload: { input: '跨页问题' } },
    { sequence: 11, type: 'assistant.block', runId: 'r_split', payload: { blockId: 'r_split:0:0', ordinal: 0, kind: 'text', revision: 2, text: '前半过程', settled: true, phase: 'commentary' } }
  ];
  let paged = reduceEvents(page2, { live: false });
  paged = produce(paged, draft => prependHistoryPage(draft, page1));
  const merged = lastTurn(paged);
  assert.deepEqual(resolveTurnBlocks(merged).map(b => b.blockId), ['r_split:0:0', 'r_split:0:1']);
  const display = buildThreadDisplay(paged.thread.rows);
  assert.equal(display.rows.filter(r => r.type === 'turn').length, 1);
});

test('性能预算：1000 块 / 10 万字符会话归约与渲染分组在 1s 内完成', () => {
  const started = performance.now();
  let state = baseState();
  state = produce(state, draft => applyEvent(draft, { sequence: 1, type: 'run.started', runId: 'perf_1', payload: { input: '性能压测' } }, { live: false }));
  const payloadChunk = '段落内容-'.repeat(20); // ~100 chars * 1000 = 100,000 chars
  state = produce(state, draft => {
    for (let i = 0; i < 1000; i += 1) {
      const kind = i % 3 === 1 ? 'tool' : 'text';
      const phase = i === 999 ? 'final' : 'commentary';
      applyEvent(draft, {
        sequence: i + 2,
        type: 'assistant.block',
        runId: 'perf_1',
        payload: kind === 'tool'
          ? { blockId: `perf_1:0:${i}`, ordinal: i, kind: 'tool', revision: 1, settled: true, toolCall: { callId: `c_${i}`, name: 'read_file', args: `f${i}.ts`, status: 'ok', body: 'ok', meta: '1 ms' } }
          : { blockId: `perf_1:0:${i}`, ordinal: i, kind: 'text', revision: 1, settled: true, phase, text: payloadChunk }
      }, { live: false });
    }
  });
  const turn = lastTurn(state);
  const blocks = resolveTurnBlocks(turn);
  const segments = groupBlocksForDisplay(blocks, turn);
  const elapsed = performance.now() - started;
  assert.equal(blocks.length, 1000);
  assert.ok(segments.length > 0);
  assert.ok(elapsed < 1000, `1000 块归约与分组耗时过长：${elapsed.toFixed(1)} ms`);
});
