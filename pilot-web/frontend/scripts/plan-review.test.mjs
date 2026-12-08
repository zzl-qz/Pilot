import test from 'node:test';
import assert from 'node:assert/strict';

import {
  PLAN_APPROVE_EXECUTE_PROMPT,
  extractMarkdownPlanSteps,
  formatPlanReviewFeedback,
  normalizePlanAnnotation,
  planStepKey
} from '../src/lib/plan-review.ts';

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
