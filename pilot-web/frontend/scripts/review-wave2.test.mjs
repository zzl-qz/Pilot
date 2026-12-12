import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import test from 'node:test';

import { resolveApprovalDiff } from '../src/components/composer/ApprovalDock.tsx';
import { formatQueuedDiffCommentsPrompt } from '../src/components/inspector/changes/MultiFileDiffView.tsx';

test('ApprovalDock resolveApprovalDiff prioritizes previewDiff and synthesizes edit_file/create_file diffs', () => {
  const withPreview = resolveApprovalDiff({
    callId: 'c1',
    agent: null,
    name: 'edit_file',
    args: '{}',
    structuredArgs: { path: 'src/a.ts', previewDiff: '--- a/src/a.ts\n+++ b/src/a.ts\n@@ -1 +1 @@\n-a\n+b' }
  }, 'edit_file');
  assert.equal(withPreview.path, 'src/a.ts');
  assert.match(withPreview.diff, /\+b/);

  const synthesized = resolveApprovalDiff({
    callId: 'c2',
    agent: null,
    name: 'edit_file',
    args: JSON.stringify({ path: 'src/b.ts', old_string: 'oldVal', new_string: 'newVal' })
  }, 'edit_file');
  assert.equal(synthesized.path, 'src/b.ts');
  assert.match(synthesized.diff, /-oldVal\n\+newVal/);

  const created = resolveApprovalDiff({
    callId: 'c3',
    agent: null,
    name: 'create_file',
    args: JSON.stringify({ path: 'src/new.ts', content: 'line1\nline2' })
  }, 'create_file');
  assert.match(created.diff, /\+line1\n\+line2/);
});

test('MultiFileDiffView formatQueuedDiffCommentsPrompt formats single and cross-file comments cleanly', () => {
  assert.equal(formatQueuedDiffCommentsPrompt([]), '');
  const prompt = formatQueuedDiffCommentsPrompt([
    { id: '1', path: 'src/a.ts', line: 12, snippet: 'const x = 1;', body: '改为 const x = 2' },
    { id: '2', path: 'src/b.ts', line: 4, snippet: '', body: '补上空值校验' }
  ]);
  assert.match(prompt, /1\. `src\/a\.ts:12`：改为 const x = 2/);
  assert.match(prompt, /2\. `src\/b\.ts:4`：补上空值校验/);
});

test('ReviewBottomBar and DiffReviewFeedback stay free of raw button elements and barrel imports', async () => {
  const bottomBarSrc = await readFile(new URL('../src/components/inspector/changes/ReviewBottomBar.tsx', import.meta.url), 'utf8');
  const feedbackSrc = await readFile(new URL('../src/components/inspector/changes/DiffReviewFeedback.tsx', import.meta.url), 'utf8');
  assert.equal(/<button\b/.test(bottomBarSrc), false, 'ReviewBottomBar must not contain bare <button>');
  assert.equal(/<button\b/.test(feedbackSrc), false, 'DiffReviewFeedback must not contain bare <button>');
  assert.equal(bottomBarSrc.includes('../ui/index.js'), false, 'ReviewBottomBar must not import barrel ui/index');
  assert.match(feedbackSrc, /按批注改/);
});
