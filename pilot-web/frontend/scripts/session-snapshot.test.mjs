// 已遵守 Clean Code 规范版本：v1.0
import assert from 'node:assert/strict';
import test from 'node:test';
import { applySessionSnapshot } from '../src/store/session-snapshot.ts';

function createEmptySessionDraft() {
  return {
    planItems: [],
    thread: { rows: [], cursor: 0 },
    queue: [],
    queueEntries: [],
    queueRevision: null,
    queueHeld: false,
    queueWaitingReason: '',
    task: null,
    taskDirty: false,
    contextStatus: null,
    runId: null,
    running: false
  };
}

test('applySessionSnapshot hydrates plan row, queue, task, context, and active run', () => {
  const draft = createEmptySessionDraft();
  applySessionSnapshot(draft, {
    session: { id: 'session-1', title: 'Demo' },
    plan: [{ step: 'Build index', status: 'in_progress' }],
    queue: { entries: [{ content: 'Follow up' }], revision: 'rev-9', held: true, waitingReason: 'Paused' },
    task: { goal: 'Ship clean architecture' },
    context: { tokens: 120, limit: 1000 },
    activeRunId: 'run-7'
  });
  assert.equal(draft.planItems.length, 1);
  assert.equal(draft.thread.rows[0].type, 'plan');
  assert.equal(draft.queueRevision, 'rev-9');
  assert.equal(draft.queueHeld, true);
  assert.equal(draft.runId, 'run-7');
  assert.equal(draft.running, true);
});
