import test from 'node:test';
import assert from 'node:assert/strict';
import { produce } from 'immer';
import { groupBlocksForDisplay } from '../src/lib/assistant-blocks.js';
import { initialThread, applyEvent, restoreLiveOutput } from '../src/thread-reducer.js';
import { eventTimestamp, parseTimestamp } from '../src/lib/tool-meta.js';

const start = Date.parse('2026-11-12T00:00:00Z');
const iso = seconds => new Date(start + seconds * 1000).toISOString();
const turn = state => state.thread.rows.findLast(row => row.type === 'turn');
function session() {
  let state = { thread: initialThread(), ui: {}, timeline: [], pendingInputs: [], queue: [], pendingApprovals: {}, agents: {} };
  let sequence = 0;
  return {
    get state() { return state; },
    event(type, payload, seconds) {
      state = produce(state, draft => applyEvent(draft, { type, payload, sequence: ++sequence, runId: 'r', timestamp: iso(seconds) }, { live: true }));
    },
    restore(snapshot) {
      state = produce(state, draft => restoreLiveOutput(draft, {
        runId: 'r', previewId: 'p', previewOffset: 3, baseSequence: state.thread.cursor,
        historyRevision: 0, complete: true,
        blocks: [{ blockId: 'r:0:0', ordinal: 0, kind: 'reasoning', revision: 1, settled: false, text: '思考' }],
        ...snapshot
      }));
    }
  };
}

test('重新进入和重复恢复使用服务端起点，正文开始后恢复已结束的计时', () => {
  const original = session(); original.event('run.started', { input: '任务' }, 0);
  original.event('assistant.block.preview', { blockId: 'r:0:0', ordinal: 0, kind: 'reasoning', revision: 1, delta: '思考' }, 10);
  const reopened = session(); reopened.event('run.started', { input: '任务' }, 0);
  reopened.restore({ reasoningStartedAt: iso(10) });
  assert.equal(turn(reopened.state).thinking.startedAt, turn(original.state).thinking.startedAt);
  reopened.restore({ reasoningStartedAt: iso(10) });
  assert.equal(turn(reopened.state).thinking.startedAt, start + 10000);
  assert.equal(turn(reopened.state).thinking.text, '思考');
  reopened.restore({
    reasoningStartedAt: iso(10),
    reasoningFinishedAt: iso(80),
    blocks: [
      { blockId: 'r:0:0', ordinal: 0, kind: 'reasoning', revision: 2, settled: true, text: '思考' },
      { blockId: 'r:0:1', ordinal: 1, kind: 'text', revision: 1, settled: false, text: '正文' }
    ]
  });
  assert.equal(turn(reopened.state).thinking.live, false);
  assert.equal(turn(reopened.state).thinking.finishedAt, start + 80000);
  reopened.event('assistant.block.preview', { blockId: 'r:0:2', ordinal: 2, kind: 'reasoning', revision: 1, delta: '继续思考' }, 95);
  const row = turn(reopened.state);
  const parts = groupBlocksForDisplay(row.blocks, row).filter(item => item.kind === 'thinking');
  assert.equal(parts.length, 2);
  assert.equal(parts[0].finishedAt - parts[0].startedAt, 70000, '后续推理不得抹掉已恢复的上一段耗时');
  assert.equal(parts[1].live, true);
  assert.equal(parts[1].startedAt, start + 10000);
});

test('快照不能把整轮时长重复分给多段思考或覆盖已知的分段时长', () => {
  const s = session();
  s.event('run.started', { input: '任务' }, 0);
  const first = { blockId: 'r:0:0', ordinal: 0, kind: 'reasoning', revision: 1 };
  s.event('assistant.block.preview', { ...first, delta: '开始' }, 10);
  s.event('assistant.block', { ...first, revision: 2, settled: true, text: '完成' }, 15);
  const clock = { reasoningStartedAt: iso(10), reasoningFinishedAt: iso(80) };
  s.restore({ ...clock, blocks: [{ ...first, revision: 2, settled: true, text: '完成' }] });
  const before = turn(s.state).blocks[0];
  assert.equal(before.finishedAt - before.startedAt, 5000);
  s.restore({ ...clock, blocks: [{ ...first, blockId: 'r:0:1', ordinal: 1, settled: true, text: '继续' }] });
  const blocks = turn(s.state).blocks;
  assert.equal(blocks[0].finishedAt - blocks[0].startedAt, 5000);
  assert.notEqual(blocks[1].finishedAt - blocks[1].startedAt, 70000);
});

test('重试保留起点，后续推理重新变为活动状态，结束事件固定终点', () => {
  const s = session(); s.event('run.started', { input: '任务' }, 0);
  s.event('assistant.block.preview', { blockId: 'r:0:0', ordinal: 0, kind: 'reasoning', revision: 1, delta: '旧' }, 10);
  s.event('assistant.block.preview', { blockId: 'r:0:0', ordinal: 0, kind: 'reasoning', revision: 2, reset: true }, 20);
  s.event('assistant.block.preview', { blockId: 'r:0:0', ordinal: 0, kind: 'reasoning', revision: 3, delta: '新' }, 30);
  assert.equal(turn(s.state).thinking.startedAt, start + 10000);
  assert.equal(turn(s.state).thinking.text, '新');
  s.event('assistant.block.preview', { blockId: 'r:0:1', ordinal: 1, kind: 'text', revision: 1, delta: '正文' }, 40);
  assert.equal(turn(s.state).thinking.live, false);
  s.event('assistant.block', { blockId: 'r:0:1', ordinal: 1, kind: 'text', revision: 2, text: '正文', settled: true, phase: 'final' }, 50);
  s.event('assistant.block.preview', { blockId: 'r:0:2', ordinal: 2, kind: 'reasoning', revision: 1, delta: '下一步' }, 60);
  assert.equal(turn(s.state).thinking.live, true);
  assert.equal(turn(s.state).thinking.finishedAt, null);
  assert.equal(turn(s.state).thinking.startedAt, start + 10000);
  s.event('run.cancelled', { reason: '结束' }, 90);
  assert.equal(turn(s.state).thinking.live, false);
  assert.equal(turn(s.state).thinking.finishedAt, start + 90000);
});

test('正文入库后仍恢复计时元数据，新运行不继承旧起点', () => {
  const s = session(); s.event('run.started', { input: '任务' }, 0);
  s.event('assistant.block', { blockId: 'r:0:0', ordinal: 0, kind: 'text', revision: 1, text: '正文', settled: true, phase: 'final' }, 60);
  s.restore({ blocks: [], reasoningStartedAt: iso(10), reasoningFinishedAt: iso(50) });
  assert.equal(turn(s.state).thinking.startedAt, start + 10000);
  assert.equal(turn(s.state).thinking.live, false);
  s.event('run.completed', { summary: '完成', changedFiles: [], checks: [] }, 70);
  s.event('run.started', { input: '新任务' }, 90);
  s.event('assistant.block.preview', { blockId: 'r2:0:0', ordinal: 0, kind: 'reasoning', revision: 1, delta: '新思考' }, 100);
  assert.equal(turn(s.state).thinking.startedAt, start + 100000);
});

test('时间戳解析兼容数字与 ISO 字符串并忽略非法值', () => {
  assert.equal(parseTimestamp(undefined), undefined);
  assert.equal(parseTimestamp('invalid'), undefined);
  assert.equal(eventTimestamp({ timestamp: 0 }), 0);
  assert.equal(eventTimestamp({ timestamp: start }), start);
  assert.equal(eventTimestamp({ timestamp: iso(0) }), start);
});
