import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { dirname, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import React from 'react';
import { renderToStaticMarkup } from 'react-dom/server';

if (typeof globalThis.window === 'undefined') {
  const storage = new Map();
  const mockStorage = {
    get length() { return storage.size; },
    key: (index) => [...storage.keys()][index] ?? null,
    getItem: (key) => (storage.has(key) ? storage.get(key) : null),
    setItem: (key, value) => storage.set(key, String(value)),
    removeItem: (key) => storage.delete(key),
    clear: () => storage.clear()
  };
  globalThis.localStorage = mockStorage;
  globalThis.sessionStorage = mockStorage;
  globalThis.window = {
    fetch: async () => new Response('{}', { status: 200 }),
    localStorage: mockStorage,
    sessionStorage: mockStorage,
    location: { origin: 'http://127.0.0.1:8080', pathname: '/', search: '', hash: '', href: 'http://127.0.0.1:8080/' },
    addEventListener: () => {},
    removeEventListener: () => {},
    matchMedia: () => ({ matches: false, addEventListener: () => {}, removeEventListener: () => {} })
  };
  globalThis.document ??= { title: '', hidden: false, querySelector: () => null };
}

import {
  PLAN_APPROVE_EXECUTE_PROMPT,
  extractMarkdownPlanSteps,
  formatPlanReviewFeedback,
  normalizePlanAnnotation,
  planStepKey
} from '../src/lib/plan-review.ts';

const { PlanCard, PlanReplyReview, PlanReviewBar } = await import('../src/components/thread/PlanReview.tsx');
const frontendRoot = resolve(dirname(fileURLToPath(import.meta.url)), '..');

test('extractMarkdownPlanSteps 提取有序步骤与任务清单并忽略代码块内容', () => {
  const md = [
    '## 实施方案',
    '',
    '1. 抽象 **安全沙箱** 核心 `sandbox-widget.ts`',
    '2. 在 [PreviewPanel](src/PreviewPanel.tsx) 中复用同一组件',
    '',
    '```md',
    '1. 代码块内的伪步骤不应提取',
    '2. 另一条伪步骤',
    '```',
    '',
    '3) 补齐单元测试与 E2E 回归'
  ].join('\n');

  assert.deepEqual(extractMarkdownPlanSteps(md), [
    '抽象 安全沙箱 核心 sandbox-widget.ts',
    '在 PreviewPanel 中复用同一组件',
    '补齐单元测试与 E2E 回归'
  ]);

  const checklist = '- [ ] 检查接口兼容性\n- [x] 验证样式无溢出';
  assert.deepEqual(extractMarkdownPlanSteps(checklist), ['检查接口兼容性', '验证样式无溢出']);

  assert.deepEqual(extractMarkdownPlanSteps('1. 仅有一条不算清单'), []);
});

test('normalizePlanAnnotation 裁剪空白并区分修订与跳过校验', () => {
  assert.equal(normalizePlanAnnotation({ stepIndex: 0, stepText: '步骤一', action: 'revise', comment: '   ' }), null);
  assert.deepEqual(
    normalizePlanAnnotation({ stepIndex: 1, stepText: '步骤二', action: 'skip', comment: '' }),
    { stepIndex: 1, stepText: '步骤二', action: 'skip', comment: '' }
  );
  assert.deepEqual(
    normalizePlanAnnotation({ stepIndex: 2, stepText: '  步骤三  ', action: 'revise', comment: '改成\n按需懒加载' }),
    { stepIndex: 2, stepText: '步骤三', action: 'revise', comment: '改成 按需懒加载' }
  );
  assert.equal(normalizePlanAnnotation({ stepIndex: -1, stepText: '非法', action: 'skip', comment: '' }), null);
});

test('formatPlanReviewFeedback 按步骤顺序稳定格式化修订与执行指令', () => {
  const annotations = [
    { stepIndex: 2, stepText: '编写回归测试', action: 'revise', comment: '补充深浅色切换验证' },
    { stepIndex: 0, stepText: '新增独立弹窗', action: 'skip', comment: '复用现有 Modal 即可' }
  ];

  const reviseMsg = formatPlanReviewFeedback(annotations, { execute: false });
  assert.match(reviseMsg, /先不要修改文件/);
  assert.ok(reviseMsg.indexOf('第 1 步（新增独立弹窗）[跳过此步]：复用现有 Modal 即可') < reviseMsg.indexOf('第 3 步（编写回归测试）[需调整]：补充深浅色切换验证'));

  const execMsg = formatPlanReviewFeedback(annotations, { execute: true });
  assert.match(execMsg, /直接开始实施并验证/);
  assert.ok(execMsg.includes('- 第 1 步（新增独立弹窗）[跳过此步]：复用现有 Modal 即可'));

  assert.equal(formatPlanReviewFeedback([]), '');
  assert.equal(planStepKey(1, ' 核对构建 '), '1:核对构建');
  assert.ok(PLAN_APPROVE_EXECUTE_PROMPT.includes('执行模式'));
});

test('PlanReview 渲染清晰审批操作（批准执行 / 带修改意见打回 / 展开全文）并严格遵守设计门禁', () => {
  const barHtml = renderToStaticMarkup(React.createElement(PlanReviewBar, {
    annotations: [],
    canApprove: true,
    fullExpanded: false,
    onToggleFull: () => {},
    onClear: () => {},
    onSubmitted: () => {}
  }));
  assert.match(barHtml, /批准并按此执行/);
  assert.match(barHtml, /带修改意见打回/);
  assert.match(barHtml, /展开全文/);
  assert.doesNotMatch(barHtml, /request_plan_approval|update_plan|executionMode/);

  const replyHtml = renderToStaticMarkup(React.createElement(PlanReplyReview, {
    scopeKey: 's1:b1',
    text: '1. 梳理核心接口\n2. 实现并验证'
  }));
  assert.match(replyHtml, /按步骤批注修订（2 步）/);
  assert.match(replyHtml, /展开全文/);
  assert.match(replyHtml, /带修改意见打回/);
  assert.match(replyHtml, /批准并按此执行/);

  const cardHtml = renderToStaticMarkup(React.createElement(PlanCard, {
    row: {
      key: 'plan-1',
      type: 'plan',
      items: [
        { step: '整理上下文', status: 'pending', verification: 'npm run check' },
        { step: '完成核心修改', status: 'pending' },
        { step: '补充单测', status: 'pending' },
        { step: '执行回归验证', status: 'pending' }
      ]
    }
  }));
  assert.match(cardHtml, /执行计划|待确认方案/);

  // 门禁护栏：无裸 <button>、<= 600 行、work-products.css 无 !important/硬编码色/blur
  for (const rel of [
    'src/components/thread/PlanReview.tsx',
    'src/components/ArtifactCommentsSection.tsx',
    'src/components/WorkProductsPanel.tsx'
  ]) {
    const src = readFileSync(resolve(frontendRoot, rel), 'utf8');
    assert.equal(/<button\b/i.test(src), false, `${rel} 不允许裸 <button>`);
    assert.ok(src.split('\n').length <= 600, `${rel} 行数不能超过 600 行，实际 ${src.split('\n').length}`);
  }
  const css = readFileSync(resolve(frontendRoot, 'src/components/work-products.css'), 'utf8').replace(/\/\*[\s\S]*?\*\//g, '');
  assert.equal(/!important/i.test(css), false, 'work-products.css 不允许使用 !important');
  assert.equal(/#[0-9a-f]{3,8}\b|\b(?:rgba?|hsla?)\s*\(/i.test(css), false, 'work-products.css 不允许硬编码色值');
  assert.equal(/backdrop-filter\s*:\s*[^;]*blur/i.test(css), false, 'work-products.css 不允许 backdrop-filter: blur');
});
