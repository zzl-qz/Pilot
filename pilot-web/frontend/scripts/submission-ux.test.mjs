import test from 'node:test';
import assert from 'node:assert/strict';
import {
  SESSIONS_SYNC_KEY,
  broadcastSessionsChanged,
  draftMatchesSubmission,
  dropUncertainRollback,
  provisionalSessionTitle,
  rememberUncertainRollback,
  submissionAlreadyDelivered,
  takeUncertainRollback,
  watchSessionsChanged
} from '../src/lib/submission-ux.ts';

test('draftMatchesSubmission matches submitted text, truncated preview, slash prefix, and attachment-only drafts', () => {
  assert.equal(draftMatchesSubmission('', 0, '你好'), false);
  assert.equal(draftMatchesSubmission('你好', 0, '你好'), true);
  assert.equal(draftMatchesSubmission('  你好  ', 0, '你好'), true);

  const longText = '/goal ' + '点击按钮不会跳转需要排查全局路由和事件绑定问题'.repeat(8);
  const preview = longText.slice(0, 100);
  assert.equal(draftMatchesSubmission(longText, 1, preview), true);
  assert.equal(draftMatchesSubmission('这是用户紧接着输入的新消息', 0, preview), false);

  assert.equal(draftMatchesSubmission('', 1, '附件消息'), true);
  assert.equal(draftMatchesSubmission('新消息', 1, '附件消息'), false);

  assert.equal(draftMatchesSubmission('/plan 检查登录逻辑', 0, '检查登录逻辑'), true);
  assert.equal(draftMatchesSubmission('/effort high 修复构建失败', 0, '修复构建失败'), true);
});

test('submissionAlreadyDelivered detects confirmed SSE/history or queued delivery without matching old messages', () => {
  const now = 1_750_000_000_000;
  const record = { preview: '继续', createdAt: now, status: 'unknown' };

  // 1 小时前同样发过「继续」，不能误判为本次已送达
  const oldRows = [{ type: 'user', key: 'u1', start: 1, end: 1, sequence: 1, text: '继续', attachments: [], imagePositions: [], at: now - 3600_000 }];
  assert.equal(submissionAlreadyDelivered(oldRows, [], record), false);

  // 未落库的本地乐观行（sequence == null）不算服务端已送达
  const optimisticRows = [{ type: 'user', key: 'pending:1', start: 0, end: 0, sequence: null, text: '继续', attachments: [], imagePositions: [], at: now + 50 }];
  assert.equal(submissionAlreadyDelivered(optimisticRows, [], record), false);

  // 带服务端 sequence 且时间戳吻合的新用户行 -> 已送达
  const confirmedRows = [{ type: 'user', key: 'u2', start: 2, end: 2, sequence: 2, text: '继续', attachments: [], imagePositions: [], at: now + 200 }];
  assert.equal(submissionAlreadyDelivered(confirmedRows, [], record), true);

  // in-flight 记录不提前解除
  assert.equal(submissionAlreadyDelivered(confirmedRows, [], { ...record, status: 'in-flight' }), false);

  // 队列里已出现对应消息 -> 已送达
  const queueEntries = [{ content: '继续', text: '继续', attachments: [] }];
  assert.equal(submissionAlreadyDelivered([], queueEntries, record), true);
});

test('uncertain rollback snapshot stores once and clears on take/drop', () => {
  const snapshot = {
    html: '<span data-chip="slash" data-command="/goal">/goal</span> 修好按钮',
    text: '/goal 修好按钮',
    attachments: [{ id: 'a1', name: 'shot.png', size: 120, mimeType: 'image/png', dataBase64: 'data:image/png;base64,AA==' }]
  };
  rememberUncertainRollback('s-1', snapshot);
  const restored = takeUncertainRollback('s-1');
  assert.equal(restored?.text, snapshot.text);
  assert.equal(restored?.html, snapshot.html);
  assert.equal(restored?.attachments?.length, 1);
  assert.equal(takeUncertainRollback('s-1'), null);

  rememberUncertainRollback('s-2', snapshot);
  dropUncertainRollback('s-2');
  assert.equal(takeUncertainRollback('s-2'), null);
});

test('broadcastSessionsChanged and watchSessionsChanged sync across windows via storage event', () => {
  const store = new Map();
  const fakeStorage = { setItem: (k, v) => store.set(k, String(v)) };
  broadcastSessionsChanged(fakeStorage);
  assert.ok(store.has(SESSIONS_SYNC_KEY));

  const listeners = new Set();
  const fakeWin = {
    addEventListener: (_type, fn) => listeners.add(fn),
    removeEventListener: (_type, fn) => listeners.delete(fn)
  };
  let hits = 0;
  const off = watchSessionsChanged(() => { hits += 1; }, fakeWin);
  for (const fn of listeners) fn({ key: 'unrelated.key' });
  assert.equal(hits, 0);
  for (const fn of listeners) fn({ key: SESSIONS_SYNC_KEY });
  assert.equal(hits, 1);
  off();
  assert.equal(listeners.size, 0);
});

test('provisionalSessionTitle normalizes whitespace, truncates long text, and handles attachment-only input', () => {
  assert.equal(provisionalSessionTitle('  修复\n  点击跳转  ', false), '修复 点击跳转');
  assert.equal(provisionalSessionTitle('', true), '附件任务');
  assert.equal(provisionalSessionTitle('', false), '新对话');
  const longTitle = provisionalSessionTitle('一'.repeat(50), false);
  assert.equal([...longTitle].length, 37);
  assert.ok(longTitle.endsWith('…'));
});
