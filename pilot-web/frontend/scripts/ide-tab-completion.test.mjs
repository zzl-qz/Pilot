import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { dirname, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { EditorState } from '@codemirror/state';
import { keymap } from '@codemirror/view';

const {
  acceptGhostText,
  acceptGhostWord,
  buildCompletionEndpoint,
  createTabCompletionExtension,
  dismissGhostText,
  extractNextAcceptChunk,
  ghostTextField,
  readIdeCompletionPrefs,
  setGhostTextEffect
} = await import('../src/components/ide/ide-tab-completion.js');

const ROOT = resolve(dirname(fileURLToPath(import.meta.url)), '..');

function createHarness(doc, anchor = doc.length, options = { sessionId: 'sess-1', path: 'src/App.ts', language: 'typescript' }) {
  let state = EditorState.create({
    doc,
    selection: { anchor },
    extensions: [createTabCompletionExtension(options)]
  });
  return {
    get state() {
      return state;
    },
    dispatch(spec) {
      state = state.update(spec).state;
    }
  };
}

function findBinding(state, key) {
  const groups = state.facet(keymap);
  for (const group of groups) {
    for (const binding of group) {
      if (binding.key === key) return binding;
    }
  }
  return null;
}

test('ghostTextField stores ghost text via setGhostTextEffect and clears on null/empty/out-of-range', () => {
  const harness = createHarness('const total = ');
  assert.equal(harness.state.field(ghostTextField), null);

  harness.dispatch({ effects: setGhostTextEffect.of({ pos: 14, text: 'items.length;' }) });
  assert.deepEqual(harness.state.field(ghostTextField), { pos: 14, text: 'items.length;' });

  // 无文档/选区变化的普通事务应保留 Ghost Text
  harness.dispatch({});
  assert.deepEqual(harness.state.field(ghostTextField), { pos: 14, text: 'items.length;' });

  // 空字符串或越界位置应清空
  harness.dispatch({ effects: setGhostTextEffect.of({ pos: 14, text: '' }) });
  assert.equal(harness.state.field(ghostTextField), null);

  harness.dispatch({ effects: setGhostTextEffect.of({ pos: 999, text: 'oops' }) });
  assert.equal(harness.state.field(ghostTextField), null);

  harness.dispatch({ effects: setGhostTextEffect.of({ pos: 14, text: '42;' }) });
  assert.deepEqual(harness.state.field(ghostTextField), { pos: 14, text: '42;' });

  harness.dispatch({ effects: setGhostTextEffect.of(null) });
  assert.equal(harness.state.field(ghostTextField), null);
});

test('ghostTextField auto-clears when document changes or selection moves away from pos', () => {
  const harness = createHarness('function add(a, b) {\n  return \n}', 30);
  harness.dispatch({ effects: setGhostTextEffect.of({ pos: 30, text: 'a + b;' }) });
  assert.deepEqual(harness.state.field(ghostTextField), { pos: 30, text: 'a + b;' });

  // 文档发生变更时自动清除
  harness.dispatch({ changes: { from: 30, to: 30, insert: 'a' } });
  assert.equal(harness.state.field(ghostTextField), null);

  // 光标移动到其他位置时自动清除
  harness.dispatch({ effects: setGhostTextEffect.of({ pos: 31, text: ' + b;' }) });
  assert.deepEqual(harness.state.field(ghostTextField), { pos: 31, text: ' + b;' });
  harness.dispatch({ selection: { anchor: 0 } });
  assert.equal(harness.state.field(ghostTextField), null);

  // 拖选非空选区时自动清除
  harness.dispatch({ selection: { anchor: 31 } });
  harness.dispatch({ effects: setGhostTextEffect.of({ pos: 31, text: ' + b;' }) });
  harness.dispatch({ selection: { anchor: 24, head: 31 } });
  assert.equal(harness.state.field(ghostTextField), null);
});

test('acceptGhostText inserts full completion, advances cursor, and passes through Tab when inactive', () => {
  const harness = createHarness('function sum(a, b) {\n  return \n}', 30);
  const tabBinding = findBinding(harness.state, 'Tab');
  assert.ok(tabBinding && typeof tabBinding.run === 'function', 'Tab 快捷键应由扩展注册');

  // 无 Ghost Text 时 Tab 必须返回 false 放行默认缩进
  assert.equal(acceptGhostText(harness), false);
  assert.equal(tabBinding.run(harness), false);
  assert.equal(harness.state.doc.toString(), 'function sum(a, b) {\n  return \n}');
  assert.equal(harness.state.selection.main.head, 30);

  // 激活多行 Ghost Text 后，Tab 采纳整段并将光标移动到末尾
  const suggestion = 'a + b;\n  // done';
  harness.dispatch({ effects: setGhostTextEffect.of({ pos: 30, text: suggestion }) });
  assert.equal(tabBinding.run(harness), true);
  assert.equal(harness.state.doc.toString(), 'function sum(a, b) {\n  return a + b;\n  // done\n}');
  assert.equal(harness.state.selection.main.head, 30 + suggestion.length);
  assert.equal(harness.state.field(ghostTextField), null);

  // 采纳后再次按 Tab 恢复返回 false
  assert.equal(tabBinding.run(harness), false);
});

test('extractNextAcceptChunk splits words, punctuation, indentation, and newlines losslessly', () => {
  assert.deepEqual(extractNextAcceptChunk(''), { accepted: '', remaining: '' });
  assert.deepEqual(extractNextAcceptChunk('    const x = 1;'), { accepted: '    const', remaining: ' x = 1;' });
  assert.deepEqual(extractNextAcceptChunk('\n    return ok;'), { accepted: '\n    return', remaining: ' ok;' });
  assert.deepEqual(extractNextAcceptChunk('\n\nnext'), { accepted: '\n', remaining: '\nnext' });

  const sample = 'return total + 1;\n  console.log(total);';
  const chunks = [];
  let rest = sample;
  while (rest) {
    const step = extractNextAcceptChunk(rest);
    assert.ok(step.accepted.length > 0, '每次切分都必须前进至少一个字符');
    assert.equal(step.accepted + step.remaining, rest);
    chunks.push(step.accepted);
    rest = step.remaining;
  }
  assert.equal(chunks.join(''), sample);
  assert.deepEqual(chunks.slice(0, 5), ['return', ' total', ' +', ' 1', ';']);
  assert.equal(chunks[5], '\n  console');
});

test('acceptGhostWord accepts partial chunks sequentially via Mod-ArrowRight and updates remaining ghost', () => {
  const harness = createHarness('const value = ', 14);
  const modRightBinding = findBinding(harness.state, 'Mod-ArrowRight');
  assert.ok(modRightBinding && typeof modRightBinding.run === 'function', 'Mod-ArrowRight 快捷键应由扩展注册');

  // 无 Ghost Text 时放行默认移动
  assert.equal(acceptGhostWord(harness), false);
  assert.equal(modRightBinding.run(harness), false);

  harness.dispatch({ effects: setGhostTextEffect.of({ pos: 14, text: 'items.length;\nreturn value;' }) });

  assert.equal(modRightBinding.run(harness), true);
  assert.equal(harness.state.doc.toString(), 'const value = items');
  assert.equal(harness.state.selection.main.head, 19);
  assert.deepEqual(harness.state.field(ghostTextField), { pos: 19, text: '.length;\nreturn value;' });

  assert.equal(acceptGhostWord(harness), true);
  assert.equal(harness.state.doc.toString(), 'const value = items.');
  assert.deepEqual(harness.state.field(ghostTextField), { pos: 20, text: 'length;\nreturn value;' });

  // 持续按词采纳直至耗尽
  let guard = 0;
  while (harness.state.field(ghostTextField) && guard < 20) {
    assert.equal(acceptGhostWord(harness), true);
    guard += 1;
  }
  assert.equal(harness.state.doc.toString(), 'const value = items.length;\nreturn value;');
  assert.equal(harness.state.field(ghostTextField), null);
  assert.equal(acceptGhostWord(harness), false);
});

test('dismissGhostText clears ghost on Escape and passes through when inactive', () => {
  const harness = createHarness('let count = ', 12);
  const escBinding = findBinding(harness.state, 'Escape');
  assert.ok(escBinding && typeof escBinding.run === 'function', 'Escape 快捷键应由扩展注册');

  assert.equal(dismissGhostText(harness), false);
  assert.equal(escBinding.run(harness), false);

  harness.dispatch({ effects: setGhostTextEffect.of({ pos: 12, text: '0;' }) });
  assert.equal(escBinding.run(harness), true);
  assert.equal(harness.state.field(ghostTextField), null);
  assert.equal(harness.state.doc.toString(), 'let count = ');
  assert.equal(escBinding.run(harness), false);
});

test('buildCompletionEndpoint handles session and draft URLs and source has zero hardcoded colors', () => {
  assert.equal(buildCompletionEndpoint('sess-1'), '/api/ide/sessions/sess-1/complete');
  assert.equal(buildCompletionEndpoint('a/b c'), '/api/ide/sessions/a%2Fb%20c/complete');
  assert.equal(buildCompletionEndpoint(''), '/api/ide/complete');
  assert.equal(buildCompletionEndpoint(null), '/api/ide/complete');
  assert.equal(buildCompletionEndpoint(undefined), '/api/ide/complete');

  const source = readFileSync(resolve(ROOT, 'src/components/ide/ide-tab-completion.ts'), 'utf8');
  assert.doesNotMatch(source, /#[0-9a-fA-F]{3,8}\b/, '不得包含硬编码 hex 色值');
  assert.doesNotMatch(source, /\b(?:rgb|rgba|hsl|hsla)\s*\(/i, '不得包含硬编码 rgb/hsl 色值');
  assert.doesNotMatch(source, /!important/i, '不得使用 !important');
  assert.match(source, /var\(--ink-tertiary\)/, 'Ghost Text 必须使用语义变量 var(--ink-tertiary)');

  // S4: 自研 AI Tab 补全默认退役关闭
  const prefs = readIdeCompletionPrefs();
  assert.equal(prefs.enabled, false, 'readIdeCompletionPrefs() 默认必须为 enabled: false');
});
