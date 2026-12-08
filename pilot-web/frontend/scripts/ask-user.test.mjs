import test from 'node:test';
import assert from 'node:assert/strict';

const {
  parseAsk,
  questionChoice,
  parseQuestionOption,
  defaultQuestionOptionIndex,
  resolveQuestionKeyAction
} = await import('../src/lib/tool-meta.ts');
const { platformAltKey, altShortcut } = await import('../src/lib/interaction.ts');

test('点选和自行填写都会变成交给当前任务的答案', () => {
  const ask = parseAsk('ASK\n用哪种方案\n保留\u001f删除');
  assert.equal(ask.question, '用哪种方案');
  assert.deepEqual(ask.options, ['保留', '删除']);
  assert.equal(questionChoice('保留', ''), '保留');
  assert.equal(questionChoice('保留', '我自己写的方案'), '我自己写的方案');
  assert.equal(parseAsk('普通参数'), null);
});

test('parseQuestionOption 识别中英文推荐标记并无损保留原始选项值', () => {
  assert.deepEqual(parseQuestionOption('增量迁移 (Recommended)'), {
    raw: '增量迁移 (Recommended)',
    label: '增量迁移',
    recommended: true
  });
  assert.deepEqual(parseQuestionOption('方案 B（推荐）'), {
    raw: '方案 B（推荐）',
    label: '方案 B',
    recommended: true
  });
  assert.deepEqual(parseQuestionOption('【推荐】统一沙箱方案'), {
    raw: '【推荐】统一沙箱方案',
    label: '统一沙箱方案',
    recommended: true
  });
  assert.deepEqual(parseQuestionOption('保持现状'), {
    raw: '保持现状',
    label: '保持现状',
    recommended: false
  });
  assert.equal(defaultQuestionOptionIndex(['方案 A', '方案 B (Recommended)', '方案 C']), 1);
  assert.equal(defaultQuestionOptionIndex(['方案 A', '方案 B']), 0);
  assert.equal(defaultQuestionOptionIndex([]), -1);
});

test('resolveQuestionKeyAction 支持 1-9 勾选、Enter 确认、Alt/Option 直选，并严防输入框/模态/IME 误触', () => {
  const base = {
    optionCount: 3,
    selectedIndex: 1,
    inTypingTarget: false,
    inQuestionCard: false,
    onInteractiveControl: false,
    modalBlocked: false,
    busy: false
  };

  // 裸数字 1-9 快速勾选
  assert.deepEqual(resolveQuestionKeyAction({ key: '1', code: 'Digit1' }, base), { type: 'select-index', index: 0 });
  assert.deepEqual(resolveQuestionKeyAction({ key: '3', code: 'Digit3' }, base), { type: 'select-index', index: 2 });
  assert.equal(resolveQuestionKeyAction({ key: '5', code: 'Digit5' }, base), null);

  // 回车确认当前已勾选选项
  assert.deepEqual(resolveQuestionKeyAction({ key: 'Enter', code: 'Enter' }, base), { type: 'confirm-selected', index: 1 });
  assert.equal(resolveQuestionKeyAction({ key: 'Enter', code: 'Enter' }, { ...base, onInteractiveControl: true }), null);

  // 方向键与 Home/End 切换
  assert.deepEqual(resolveQuestionKeyAction({ key: 'ArrowDown' }, base), { type: 'move-index', index: 2 });
  assert.deepEqual(resolveQuestionKeyAction({ key: 'ArrowUp' }, { ...base, selectedIndex: 0 }), { type: 'move-index', index: 2 });
  assert.deepEqual(resolveQuestionKeyAction({ key: 'Home' }, base), { type: 'move-index', index: 0 });
  assert.deepEqual(resolveQuestionKeyAction({ key: 'End' }, base), { type: 'move-index', index: 2 });

  // Alt+1 / macOS Option+1 直接提交
  assert.deepEqual(resolveQuestionKeyAction({ key: '¡', code: 'Digit1', altKey: true }, base), { type: 'submit-index', index: 0 });

  // 焦点在输入框、模态遮挡、IME 组合、AltGr 或提交中全部屏蔽
  assert.equal(resolveQuestionKeyAction({ key: '1', code: 'Digit1' }, { ...base, inTypingTarget: true }), null);
  assert.equal(resolveQuestionKeyAction({ key: 'Enter' }, { ...base, inTypingTarget: true }), null);
  assert.equal(resolveQuestionKeyAction({ key: '1', code: 'Digit1' }, { ...base, modalBlocked: true }), null);
  assert.equal(resolveQuestionKeyAction({ key: '1', code: 'Digit1' }, { ...base, busy: true }), null);
  assert.equal(resolveQuestionKeyAction({ key: '1', code: 'Digit1', isComposing: true }, base), null);
  assert.equal(resolveQuestionKeyAction({ key: 'Enter', keyCode: 229 }, base), null);
  assert.equal(resolveQuestionKeyAction({ key: '1', code: 'Digit1', ctrlKey: true }, base), null);
  assert.equal(resolveQuestionKeyAction({ key: '1', code: 'Digit1', getModifierState: (k) => k === 'AltGraph' }, base), null);

  // 卡片内 Esc 安全退焦而非中断任务
  assert.deepEqual(resolveQuestionKeyAction({ key: 'Escape' }, { ...base, inQuestionCard: true, inTypingTarget: true }), { type: 'blur-card' });
  assert.equal(resolveQuestionKeyAction({ key: 'Escape' }, base), null);
});

test('跨平台 Alt/Option 快捷键文案兼容 macOS、Windows 与 Linux', () => {
  assert.equal(platformAltKey({ platform: 'MacIntel' }), '⌥');
  assert.equal(platformAltKey({ userAgentData: { platform: 'macOS' } }), '⌥');
  assert.equal(platformAltKey({ platform: 'Win32' }), 'Alt');
  assert.equal(platformAltKey({ platform: 'Linux x86_64' }), 'Alt');
  assert.equal(altShortcut('1-9', { platform: 'MacIntel' }), '⌥1-9');
  assert.equal(altShortcut('1-9', { platform: 'Win32' }), 'Alt+1-9');
});
