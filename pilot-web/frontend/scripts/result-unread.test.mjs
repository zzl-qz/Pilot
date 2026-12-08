import test from 'node:test';
import assert from 'node:assert/strict';

globalThis.localStorage ??= { getItem: () => null, setItem() {}, removeItem() {} };
globalThis.window ??= { fetch: async () => { throw Error('unexpected network'); } };
globalThis.document ??= { title: '', hidden: false, querySelector: () => null };
globalThis.requestAnimationFrame ??= () => 1;
globalThis.cancelAnimationFrame ??= () => {};

const { useStore } = await import('../src/store.js');
const { isActionableUnreadResult, isPendingActionableResult, matchesResultFilter, updateResultUnread } = await import('../src/lib/result-unread.js');

function makeResult(partial = {}) {
  return {
    id: 'res_1',
    revision: 'v1',
    sessionId: 's_1',
    title: '任务',
    source: 'CHAT',
    state: 'COMPLETED',
    summary: '',
    at: '2026-12-08T00:00:00Z',
    runId: 'run_1',
    scheduleId: '',
    read: false,
    handled: false,
    changedFiles: [],
    checks: [],
    openSteps: [],
    workspace: null,
    ...partial
  };
}

test('result-unread：只统计需人工处理、异常或定时任务新产出未读，不统计普通完成对话', () => {
  assert.equal(isActionableUnreadResult(makeResult({ source: 'CHAT', state: 'COMPLETED' })), false);
  assert.equal(isActionableUnreadResult(makeResult({ source: 'SCHEDULE', state: 'COMPLETED' })), true);
  assert.equal(isActionableUnreadResult(makeResult({ source: 'CHAT', state: 'NEEDS_ATTENTION' })), true);
  assert.equal(isActionableUnreadResult(makeResult({ source: 'CHAT', state: 'AWAITING_REVIEW' })), true);
  assert.equal(isActionableUnreadResult(makeResult({ source: 'CHAT', state: 'FAILED' })), true);
  assert.equal(isActionableUnreadResult(makeResult({ source: 'SCHEDULE', state: 'COMPLETED', read: true })), false);
  assert.equal(isActionableUnreadResult(makeResult({ source: 'CHAT', state: 'NEEDS_ATTENTION', handled: true })), false);

  updateResultUnread([
    makeResult({ id: '1', source: 'CHAT', state: 'COMPLETED', read: false, handled: false }),
    makeResult({ id: '2', source: 'CHAT', state: 'COMPLETED', read: false, handled: false }),
    makeResult({ id: '3', source: 'SCHEDULE', state: 'COMPLETED', read: false, handled: false }),
    makeResult({ id: '4', source: 'CHAT', state: 'NEEDS_ATTENTION', read: false, handled: false }),
    makeResult({ id: '5', source: 'SCHEDULE', state: 'COMPLETED', read: true, handled: false })
  ]);
  assert.equal(useStore.getState().ui.resultUnread, 2);
});

test('result-unread：matchesResultFilter 将普通 COMPLETED 对话归入全部而非待处理或未读', () => {
  const normalChat = makeResult({ source: 'CHAT', state: 'COMPLETED', read: false, handled: false });
  const scheduled = makeResult({ source: 'SCHEDULE', state: 'COMPLETED', read: false, handled: false });
  const partialChat = makeResult({ source: 'CHAT', state: 'PARTIAL', read: false, handled: false });
  const reviewChat = makeResult({ source: 'CHAT', state: 'AWAITING_REVIEW', read: true, handled: false });
  const handledItem = makeResult({ source: 'CHAT', state: 'NEEDS_ATTENTION', read: true, handled: true });

  assert.equal(isPendingActionableResult(normalChat), false);
  assert.equal(matchesResultFilter('pending', normalChat), false);
  assert.equal(matchesResultFilter('unread', normalChat), false);
  assert.equal(matchesResultFilter('all', normalChat), true);
  assert.equal(matchesResultFilter('handled', normalChat), false);

  assert.equal(matchesResultFilter('pending', scheduled), true);
  assert.equal(matchesResultFilter('pending', partialChat), true);
  assert.equal(matchesResultFilter('pending', reviewChat), true);
  assert.equal(matchesResultFilter('unread', reviewChat), false);
  assert.equal(matchesResultFilter('pending', handledItem), false);
  assert.equal(matchesResultFilter('handled', handledItem), true);
});
