// 已遵守 Clean Code 规范版本：v1.0
import assert from 'node:assert/strict';
import test from 'node:test';
import {
  applyWorkbenchSnapshot,
  isLegacySnapshotFallbackError,
  isValidWorkbenchSnapshot
} from '../src/store/workbench-snapshot.js';

function createBaseDraft() {
  return {
    sessionId: 'sess-2',
    sessionTitle: 'Old title',
    projects: [{ id: 'existing', name: 'Existing', folders: [] }],
    sessions: [],
    settingsData: null,
    permissionMode: 'ASK',
    completionChecks: false,
    planApprovalBeforeEdit: false,
    modelOptions: [],
    modelSave: { busy: false, message: '', error: false },
    ui: {
      syncError: 'previous error',
      connection: { status: 'error', text: '断开' }
    }
  };
}

function createSampleSnapshot() {
  return {
    health: { status: 'ok', frontendStale: false },
    settings: { permissionMode: 'auto_edit', completionChecks: true, planApprovalBeforeEdit: true, modelOptions: ['gpt-5'] },
    projects: [{ id: 'proj-1', name: 'Pilot', folders: ['/repo'] }],
    sessions: [
      { id: 'sess-1', title: 'Older', updatedAt: '2026-12-01T00:00:00Z' },
      { id: 'sess-2', title: 'Pinned Active', pinned: true, updatedAt: '2026-12-02T00:00:00Z' }
    ]
  };
}

test('isValidWorkbenchSnapshot rejects arrays, missing status, and invalid settings', () => {
  assert.equal(isValidWorkbenchSnapshot(null), false);
  assert.equal(isValidWorkbenchSnapshot({ health: [], settings: null, projects: [], sessions: [] }), false);
  assert.equal(isValidWorkbenchSnapshot({ health: {}, settings: null, projects: [], sessions: [] }), false);
  assert.equal(isValidWorkbenchSnapshot({ health: { status: 'ok' }, settings: [], projects: [], sessions: [] }), false);
  assert.equal(isValidWorkbenchSnapshot(createSampleSnapshot()), true);
});

test('applyWorkbenchSnapshot hydrates slices and reflects non-ok health status accurately', () => {
  const draft = createBaseDraft();
  applyWorkbenchSnapshot(draft, createSampleSnapshot());
  assert.equal(draft.sessions[0].id, 'sess-2');
  assert.equal(draft.sessionTitle, 'Pinned Active');
  assert.equal(draft.permissionMode, 'AUTO_EDIT');
  assert.equal(draft.planApprovalBeforeEdit, true);
  assert.equal(draft.ui.connection.status, 'ok');

  applyWorkbenchSnapshot(draft, { health: { status: 'degraded' }, settings: null, projects: [], sessions: [] });
  assert.equal(draft.ui.connection.status, 'error');
});

test('applyWorkbenchSnapshot respects concurrency guards and fallback error classifier', () => {
  const draft = createBaseDraft();
  draft.permissionMode = 'READ_ONLY';
  applyWorkbenchSnapshot(draft, createSampleSnapshot(), {
    canApplyProjects: false,
    canApplySettings: false,
    canApplySessions: true
  });
  assert.equal(draft.projects[0].id, 'existing');
  assert.equal(draft.permissionMode, 'READ_ONLY');
  assert.equal(draft.sessions.length, 2);

  assert.equal(isLegacySnapshotFallbackError({ status: 404 }), true);
  assert.equal(isLegacySnapshotFallbackError({ status: 503 }), false);
  assert.equal(isLegacySnapshotFallbackError({ status: 429 }), false);
});
