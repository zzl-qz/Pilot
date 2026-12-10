import test from 'node:test';
import assert from 'node:assert/strict';
import { createElement } from 'react';
import { renderToString } from 'react-dom/server';
import { lazyPreloadable } from '../src/lib/lazy-preload.ts';

const Hello = ({ name }) => createElement('b', null, `你好 ${name}`);

test('预载完成后同步渲染真实组件，不再依赖 Suspense 挂起', async () => {
  let loads = 0;
  const Comp = lazyPreloadable(async () => { loads += 1; return { default: Hello }; });
  await Comp.preload();
  assert.equal(renderToString(createElement(Comp, { name: '设置' })), '<b>你好 设置</b>');
  assert.equal(loads, 1);
});

test('没预载时仍然走 React.lazy，加载失败的 preload 会抛出由调用方处理', async () => {
  const Comp = lazyPreloadable(async () => { throw new Error('chunk 404'); });
  await assert.rejects(Comp.preload(), /chunk 404/);
});
