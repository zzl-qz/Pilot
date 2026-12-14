import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { createIdeDebugState } from '../desktop-shell.mjs';

test('IDE 调试态只在状态变化时重建原生菜单', () => {
  let applied = 0;
  const state = createIdeDebugState(() => { applied += 1; });

  assert.equal(state.get(), false);
  assert.equal(state.set(true), true);
  assert.equal(state.get(), true);
  assert.equal(applied, 1);

  // 重复上报同一状态不得反复重建菜单
  assert.equal(state.set(true), false);
  assert.equal(applied, 1);

  assert.equal(state.set(false), true);
  assert.equal(applied, 2);
  assert.equal(state.set(0), false);
  assert.equal(state.get(), false);
});

test('未提供回调时调试态仍可安全切换', () => {
  const state = createIdeDebugState();
  assert.equal(state.set(true), true);
  assert.equal(state.set(false), true);
  assert.equal(state.get(), false);
});

test('工作台重载/重连就绪时主进程复位 IDE 调试态', () => {
  const source = readFileSync(new URL('../main.mjs', import.meta.url), 'utf8');
  assert.match(source, /const ideDebugState = createIdeDebugState\(\(\) => installMenu\(\)\)/);
  assert.match(
    source,
    /workbench\.on\('pilot-workbench-ready'[\s\S]{0,200}ideDebugState\.set\(false\)/,
    '渲染层刷新就绪后必须归零，否则 F5 与菜单加速器一直失效'
  );
  assert.match(
    source,
    /function reconnectWorkbench\(\)[\s\S]{0,220}ideDebugState\.set\(false\)/,
    '重新连接重建页面时同样要归零'
  );
  assert.match(source, /debugActive: ideDebugState\.get\(\)/, '菜单与按键拦截都必须读取同一份调试态');
});
