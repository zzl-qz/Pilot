import test from 'node:test';
import assert from 'node:assert/strict';
import { createElement } from 'react';
import { renderToStaticMarkup } from 'react-dom/server';
import { useMeasuredRowHeights } from '../src/components/inspector/changes/use-measured-row-heights.js';

function Harness(props) {
  const map = useMeasuredRowHeights(props.containerRef, props.enabled, props.resetKey);
  return createElement('span', null, String(map.size));
}

const containerRef = () => ({ current: null });

test('useMeasuredRowHeights 在无 DOM / 无 ResizeObserver 环境安全降级', () => {
  const markup = renderToStaticMarkup(
    createElement(Harness, { containerRef: containerRef(), enabled: true, resetKey: 'a|1' })
  );
  assert.equal(markup, '<span>0</span>');
});

test('useMeasuredRowHeights 在禁用或无容器时不报错', () => {
  for (const enabled of [false, true]) {
    assert.doesNotThrow(() =>
      renderToStaticMarkup(createElement(Harness, { containerRef: containerRef(), enabled, resetKey: 'b|2' }))
    );
  }
});
