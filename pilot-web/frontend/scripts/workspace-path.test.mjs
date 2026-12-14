import assert from 'node:assert/strict';
import { test } from 'node:test';
import { displayWorkspacePath } from '../src/lib/workspace-path.ts';

test('家目录前缀压成 ~，保留剩余路径', () => {
  assert.equal(displayWorkspacePath('/Users/smt/Desktop/pilot'), '~/Desktop/pilot');
  assert.equal(displayWorkspacePath('/home/dev/code/pilot'), '~/code/pilot');
  assert.equal(displayWorkspacePath('C:\\Users\\smt\\pilot'), '~/pilot');
});

test('家目录本身与近似前缀不被误缩写', () => {
  assert.equal(displayWorkspacePath('/Users/smt'), '~');
  assert.equal(displayWorkspacePath('/Users/smt-mark/pilot'), '~/pilot');
  assert.equal(displayWorkspacePath('/UsersX/pilot'), '/UsersX/pilot');
  assert.equal(displayWorkspacePath('/opt/pilot'), '/opt/pilot');
});

test('空路径与多余空白返回空串，便于调用方回退占位文案', () => {
  assert.equal(displayWorkspacePath(''), '');
  assert.equal(displayWorkspacePath('   '), '');
});
