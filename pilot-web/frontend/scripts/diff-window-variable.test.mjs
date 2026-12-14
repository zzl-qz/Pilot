import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { dirname, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const ROOT = resolve(dirname(fileURLToPath(import.meta.url)), '..');

const {
  buildDiffHeightIndex,
  computeDiffWindow,
  DIFF_ROW_HEIGHT_PX,
  DIFF_WINDOW_THRESHOLD
} = await import('../src/components/inspector/changes/diff-window.js');

test('变高虚拟化：未实测行按基准行高构建等比前缀和', () => {
  const { offsets, totalHeight } = buildDiffHeightIndex(5);
  assert.deepEqual([...offsets], [0, 22, 44, 66, 88, 110]);
  assert.equal(totalHeight, 110);
  assert.equal(DIFF_ROW_HEIGHT_PX, 22);
});

test('变高虚拟化：实测行高优先，非法高度回退基准行高', () => {
  const { offsets, totalHeight } = buildDiffHeightIndex(
    4,
    new Map([
      [0, 66],
      [1, 0],
      [2, Number.NaN],
      [3, -8]
    ])
  );
  assert.deepEqual([...offsets], [0, 66, 88, 110, 132]);
  assert.equal(totalHeight, 132);
});

test('变高虚拟化：固定行高行为与旧实现完全一致（大文件不回退）', () => {
  const range = computeDiffWindow({ total: 1000, scrollTop: 2200, viewportHeight: 440, rowHeight: 22, overscan: 10 });
  assert.equal(range.virtualized, true);
  assert.equal(range.start, 90);
  assert.equal(range.end, 130);
  assert.equal(range.topSpacerPx, 1980);
  assert.equal(range.bottomSpacerPx, 19140);

  const small = computeDiffWindow({ total: DIFF_WINDOW_THRESHOLD, scrollTop: 500, viewportHeight: 400 });
  assert.deepEqual(small, { virtualized: false, start: 0, end: DIFF_WINDOW_THRESHOLD, topSpacerPx: 0, bottomSpacerPx: 0 });
});

test('变高虚拟化：diffWrap 折行后长行占多行高，可见区与占位精准对齐', () => {
  // 第 1~3 行被折成各 2 个基准行高（44px），其余 22px
  const heights = new Map([[1, 44], [2, 44], [3, 44]]);
  const range = computeDiffWindow({
    total: 200,
    scrollTop: 110,
    viewportHeight: 44,
    rowHeights: heights,
    overscan: 1
  });

  assert.equal(range.start, 2);
  assert.equal(range.end, 5);
  assert.equal(range.topSpacerPx, 66);
  assert.equal(range.bottomSpacerPx, 4290);

  const { totalHeight } = buildDiffHeightIndex(200, heights);
  assert.equal(totalHeight, 4466);
  // 占位 + 渲染切片高度 === 总高度，滚动条不会抖动
  assert.equal(range.topSpacerPx + (176 - 66) + range.bottomSpacerPx, totalHeight);

  // 同一输入若仍按固定 22px 计算就会错位（缺陷原始行为）
  const fixed = computeDiffWindow({ total: 200, scrollTop: 110, viewportHeight: 44, overscan: 1 });
  assert.notEqual(fixed.start, range.start);
  assert.notEqual(fixed.topSpacerPx, range.topSpacerPx);
});

test('变高虚拟化：任意滚动位置切片都覆盖可视区且占位总高恒定', () => {
  const total = 500;
  const heights = new Map();
  let seed = 20240614;
  const rand = () => {
    seed = (seed * 1103515245 + 12345) % 2147483648;
    return seed / 2147483648;
  };
  for (let i = 0; i < total; i += 1) {
    if (rand() < 0.4) heights.set(i, 22 * (2 + Math.floor(rand() * 3)));
  }
  const { offsets, totalHeight } = buildDiffHeightIndex(total, heights);
  const viewport = 320;
  const overscan = 4;

  for (let step = 0; step < 120; step += 1) {
    const scrollTop = Math.floor(rand() * (totalHeight - viewport));
    const range = computeDiffWindow({ total, scrollTop, viewportHeight: viewport, rowHeights: heights, overscan });
    assert.ok(range.start >= 0 && range.end <= total && range.start < range.end);
    assert.ok(offsets[range.start] <= scrollTop, `topSpacer 不应越过滚动位置 (${scrollTop})`);
    assert.ok(offsets[range.end] >= scrollTop + viewport, '可见区底部不得被裁切');
    assert.equal(
      range.topSpacerPx + (offsets[range.end] - offsets[range.start]) + range.bottomSpacerPx,
      totalHeight,
      '占位总高必须恒等于全部行高之和'
    );
  }
});

test('缺陷4：DiffView / MultiFileDiffView 使用实测行高并把评论草稿状态局部化', () => {
  const diffView = readFileSync(resolve(ROOT, 'src/components/inspector/changes/DiffView.tsx'), 'utf8');
  assert.match(diffView, /rowHeights=\{rowHeights\}/);
  assert.match(diffView, /data-diff-row=\{windowRange\.start \+ offset\}/);
  assert.match(diffView, /useMeasuredRowHeights\(/);

  const multi = readFileSync(resolve(ROOT, 'src/components/inspector/changes/MultiFileDiffView.tsx'), 'utf8');
  assert.match(multi, /const MultiDiffFileCard = memo\(function MultiDiffFileCard/);
  assert.match(multi, /useMeasuredRowHeights\(/);
  assert.match(multi, /const commentCounts = useMemo/);
  assert.match(multi, /draftRef\.current = \{ target: draftTarget, body: draftBody \}/);
  assert.match(multi, /const toggleCollapse = useCallback\(/, 'toggleCollapse 必须稳定，否则输入会击穿 memo');
  // 传给文件卡片的回调必须稳定，否则每次输入都会让全部卡片重渲染
  for (const prop of ['onCancelComment', 'onSubmitWithDraft', 'onQueueComment', 'onStartComment', 'onChangeDraftBody']) {
    assert.doesNotMatch(
      multi,
      new RegExp(`${prop}=\\{\\(`),
      `${prop} 不能在渲染时重建内联箭头函数`
    );
  }

  const hook = readFileSync(resolve(ROOT, 'src/components/inspector/changes/use-measured-row-heights.ts'), 'utf8');
  assert.match(hook, /getBoundingClientRect\(\)\.height/, '实测行高必须来自真实布局测量');
  assert.match(hook, /data-diff-row/, '按渲染下标缓存实测行高');
  assert.match(hook, /typeof ResizeObserver !== 'function'/, '无 ResizeObserver 环境要安全降级');
  assert.match(hook, /new ResizeObserver\(/, '拖拽侧栏改变宽度必须失效行高缓存');
  assert.match(hook, /observer\.disconnect\(\)/);

  // 同路径补丁被改写后必须让旧行高缓存失效
  assert.match(diffView, /\$\{totalRowCount\}/);
  assert.match(diffView, /\$\{change\?\.diff\?\.length \?\? 0\}/);
  assert.match(multi, /\$\{displayLines\.length\}/);
  assert.match(multi, /\$\{diff\?\.added \?\? 0\}/);
});

test('缺陷4：文件卡片的每个回调 prop 都是稳定引用（单文件输入不牵连其他卡片）', () => {
  const multi = readFileSync(resolve(ROOT, 'src/components/inspector/changes/MultiFileDiffView.tsx'), 'utf8');
  const start = multi.indexOf('<MultiDiffFileCard');
  const end = multi.indexOf('/>', start);
  assert.ok(start > 0 && end > start, '必须找到 MultiDiffFileCard 的 JSX 用法');
  const props = [...multi.slice(start, end).matchAll(/(\w+)=\{([^{}]+)\}/g)]
    .map((match) => [match[1], match[2].trim()]);
  // 这些回调来自父组件 props，本地 draftBody 变化不会重建它们
  const parentProps = new Set(['onAddComment', 'onClearComments', 'onToggleReviewed', 'onSelectSingleFile']);
  const callbacks = props.filter(([name]) => /^on[A-Z]/.test(name));
  assert.ok(callbacks.length >= 8, `应覆盖卡片全部回调 prop（实际 ${callbacks.length} 个）`);
  for (const [name, value] of callbacks) {
    assert.match(value, /^[A-Za-z_$][\w$]*$/, `${name} 不能使用内联表达式（${value}）`);
    const stable = value.startsWith('set')
      || parentProps.has(value)
      || multi.includes(`const ${value} = useCallback(`);
    assert.ok(stable, `${name}={${value}} 不是稳定引用，评论输入会让全部卡片重渲染`);
  }
});
