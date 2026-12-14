import test from 'node:test';
import assert from 'node:assert/strict';
import { createDetachedWindowRestorer } from '../detached-window.mjs';

test("独立窗口 'close' 阶段摘除视图并挂回主窗口，'closed' 不重复处理", () => {
  const calls = [];
  let destroyed = false;
  const window = {
    isDestroyed: () => destroyed,
    contentView: {
      removeChildView: (view) => calls.push(`remove:${view.id}`)
    }
  };
  const view = { id: 'tab-view' };
  const restoreDetachedView = createDetachedWindowRestorer({
    window,
    view,
    restore: () => calls.push('restore')
  });

  // 'close'：窗口仍存活，视图可安全摘除
  restoreDetachedView();
  // 'closed'：窗口已销毁，不得重复摘除或重复挂回
  destroyed = true;
  restoreDetachedView();

  assert.deepEqual(calls, ['remove:tab-view', 'restore']);
});

test('窗口已销毁时跳过 contentView 操作，但仍恢复主窗口', () => {
  const calls = [];
  const window = {
    isDestroyed: () => true,
    contentView: {
      removeChildView: () => calls.push('remove')
    }
  };
  createDetachedWindowRestorer({ window, view: { id: 'v' }, restore: () => calls.push('restore') })();
  assert.deepEqual(calls, ['restore']);
});

test('摘除视图抛错时不阻断挂回主窗口', () => {
  const calls = [];
  const window = {
    isDestroyed: () => false,
    contentView: {
      removeChildView: () => {
        throw new Error('view already detached');
      }
    }
  };
  createDetachedWindowRestorer({ window, view: { id: 'v' }, restore: () => calls.push('restore') })();
  assert.deepEqual(calls, ['restore']);
});
