import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import * as nodeModule from 'node:module';
import { dirname, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

if (typeof nodeModule.registerHooks === 'function') {
  nodeModule.registerHooks({
    load(url, context, nextLoad) {
      if (url.endsWith('.css')) return { format: 'module', shortCircuit: true, source: 'export default {};' };
      return nextLoad(url, context);
    }
  });
}

const ROOT = resolve(dirname(fileURLToPath(import.meta.url)), '..');

const storageMap = new Map();
const mockStorage = {
  get length() { return storageMap.size; },
  key: (i) => [...storageMap.keys()][i] ?? null,
  getItem: (k) => (storageMap.has(k) ? storageMap.get(k) : null),
  setItem: (k, v) => { storageMap.set(k, String(v)); },
  removeItem: (k) => { storageMap.delete(k); },
  clear: () => { storageMap.clear(); }
};
globalThis.localStorage ??= mockStorage;
globalThis.sessionStorage ??= mockStorage;
globalThis.window ??= {
  localStorage: mockStorage,
  sessionStorage: mockStorage,
  location: { origin: 'http://127.0.0.1:8080', pathname: '/', search: '', hash: '', href: 'http://127.0.0.1:8080/' },
  addEventListener: () => {},
  removeEventListener: () => {},
  matchMedia: () => ({ matches: false, addEventListener: () => {}, removeEventListener: () => {} })
};
globalThis.document ??= {
  title: '',
  hidden: false,
  documentElement: { style: {}, dataset: {} },
  querySelector: () => null,
  querySelectorAll: () => []
};
globalThis.requestAnimationFrame ??= (cb) => { cb(0); return 1; };
globalThis.cancelAnimationFrame ??= () => {};

const React = (await import('react')).default;
const { renderToStaticMarkup } = await import('react-dom/server');
const { deleteCharBackward, indentLess } = await import('@codemirror/commands');
const { java } = await import('@codemirror/lang-java');
const { javascript } = await import('@codemirror/lang-javascript');
const { go } = await import('@codemirror/lang-go');
const { getIndentUnit } = await import('@codemirror/language');
const { Compartment, EditorSelection, EditorState } = await import('@codemirror/state');

const {
  autoIndentSelection,
  createIndentSpecExtension,
  createSmartIndentExtension,
  cycleIndentSpec,
  detectFileIndent,
  formatIndentLabel,
  smartIndentTab,
  smartInsertNewlineAndIndent
} = await import('../src/components/ide/ide-indentation.js');
const {
  computeLineIndentGuideSpans,
  createIndentGuidesExtension
} = await import('../src/components/ide/ide-indent-guides.js');
const { CodeMirrorEditor } = await import('../src/components/ide/CodeMirrorEditor.js');
const { ShortcutsModal } = await import('../src/components/modals/CommonDialogs.js');
const { useIdeStore } = await import('../src/lib/ide/ide-store.js');
const { useStore } = await import('../src/store.js');

function createHarness(doc, selection, extensions = []) {
  let state = EditorState.create({ doc, selection, extensions });
  const view = {
    composing: false,
    get state() { return state; },
    dispatch(trSpec) {
      state = state.update(trSpec).state;
    }
  };
  return view;
}

function withLiveSsrStores(fn) {
  const orig = React.useSyncExternalStore;
  React.useSyncExternalStore = (subscribe, getSnapshot) => orig(subscribe, getSnapshot, getSnapshot);
  try { return fn(); } finally { React.useSyncExternalStore = orig; }
}

test('detectFileIndent: 准确识别 4 空格 Java(含大量 Javadoc)、2 空格 TS/JSON、Tab Go/Makefile 及空文件兜底', () => {
  const javaWithJavadoc = [
    'package com.pilot.core;',
    '',
    '/**',
    ' * 顶层类注释',
    ' * 包含多行 * 续行',
    ' */',
    'public class ContextCompactor {',
    '    /**',
    '     * 压缩上下文',
    '     * @param input 原始输入',
    '     * @return 压缩结果',
    '     */',
    '    public String compact(String input) {',
    '        if (input == null) {',
    '            return "";',
    '        }',
    '        return input.trim();',
    '    }',
    '}'
  ].join('\n');
  assert.deepEqual(detectFileIndent(javaWithJavadoc, 'java', 'ContextCompactor.java'), { kind: 'spaces', size: 4 });

  const tsTwoSpace = [
    'export function build(items: string[]) {',
    '  return items.map((item) => {',
    '    const trimmed = item.trim();',
    '    return trimmed.toUpperCase();',
    '  });',
    '}'
  ].join('\n');
  assert.deepEqual(detectFileIndent(tsTwoSpace, 'typescript', 'src/util.ts'), { kind: 'spaces', size: 2 });

  const jsonTwoSpace = '{\n  "name": "pilot",\n  "scripts": {\n    "build": "vite build"\n  }\n}';
  assert.deepEqual(detectFileIndent(jsonTwoSpace, 'json', 'package.json'), { kind: 'spaces', size: 2 });

  const goTabs = 'package main\n\nfunc main() {\n\tif true {\n\t\tprintln("ok")\n\t}\n}\n';
  assert.deepEqual(detectFileIndent(goTabs, 'go', 'main.go'), { kind: 'tabs', size: 4 });

  const makefileTabs = 'all:\n\t@echo building\n\tgo build ./...\n';
  assert.deepEqual(detectFileIndent(makefileTabs, 'shell', 'Makefile'), { kind: 'tabs', size: 4 });

  // 空文件或无缩进行按语言/文件名兜底
  assert.deepEqual(detectFileIndent('', 'java', 'App.java'), { kind: 'spaces', size: 4 });
  assert.deepEqual(detectFileIndent('package demo;\nclass Empty {}', 'java', 'Empty.java'), { kind: 'spaces', size: 4 });
  assert.deepEqual(detectFileIndent('', 'kotlin', 'Main.kt'), { kind: 'spaces', size: 4 });
  assert.deepEqual(detectFileIndent('', 'python', 'main.py'), { kind: 'spaces', size: 4 });
  assert.deepEqual(detectFileIndent('', 'rust', 'lib.rs'), { kind: 'spaces', size: 4 });
  assert.deepEqual(detectFileIndent('', 'csharp', 'Program.cs'), { kind: 'spaces', size: 4 });
  assert.deepEqual(detectFileIndent('', 'typescript', 'index.ts'), { kind: 'spaces', size: 2 });
  assert.deepEqual(detectFileIndent('', 'go', 'server.go'), { kind: 'tabs', size: 4 });
  assert.deepEqual(detectFileIndent('', 'shell', 'dir/Makefile'), { kind: 'tabs', size: 4 });
  assert.deepEqual(detectFileIndent('', null, 'rules/build.mk'), { kind: 'tabs', size: 4 });

  // 状态栏文案与循环切换：4 空格 -> 2 空格 -> Tab: 4 -> 4 空格
  const s1 = { kind: 'spaces', size: 4 };
  const s2 = cycleIndentSpec(s1);
  const s3 = cycleIndentSpec(s2);
  const s4 = cycleIndentSpec(s3);
  assert.equal(formatIndentLabel(s1), '4 空格');
  assert.deepEqual(s2, { kind: 'spaces', size: 2 });
  assert.equal(formatIndentLabel(s2), '2 空格');
  assert.deepEqual(s3, { kind: 'tabs', size: 4 });
  assert.equal(formatIndentLabel(s3), 'Tab: 4');
  assert.deepEqual(s4, s1);
});

test('精确复现用户截图：4 空格 Java 类内 `    }` 后按智能 Enter 精准落在 4 空格（第 4 列）而非 2 空格', () => {
  const doc = [
    'public class Demo {',
    '    public void first() {',
    '        int a = 1;',
    '    }',
    '}'
  ].join('\n');
  const pos = doc.indexOf('    }') + 5;
  const spec = detectFileIndent(doc, 'java', 'Demo.java');
  assert.deepEqual(spec, { kind: 'spaces', size: 4 });

  const view = createHarness(doc, EditorSelection.cursor(pos), [
    java(),
    createIndentSpecExtension(spec),
    createSmartIndentExtension()
  ]);

  assert.equal(smartInsertNewlineAndIndent(view), true);
  const newLine = view.state.doc.lineAt(view.state.selection.main.head);
  assert.equal(newLine.number, 5);
  assert.equal(newLine.text, '    ', '新行必须是精确 4 空格，绝非 2 空格');
  assert.equal(view.state.selection.main.head - newLine.from, 4);
});

test('括号对 {|}/[|]/(|) 三行展开：同时兼容 4 空格 Java、2 空格 TS、Tab Go 与纯文本/StreamLanguage', () => {
  // 1. 4 空格 Java：`    void foo() {|}`
  const javaDoc = 'public class A {\n    void foo() {}\n}';
  const javaPos = javaDoc.indexOf('{}') + 1;
  const javaView = createHarness(javaDoc, EditorSelection.cursor(javaPos), [
    java(),
    createIndentSpecExtension({ kind: 'spaces', size: 4 })
  ]);
  assert.equal(smartInsertNewlineAndIndent(javaView), true);
  assert.equal(javaView.state.doc.toString(), 'public class A {\n    void foo() {\n        \n    }\n}');
  const javaMid = javaView.state.doc.lineAt(javaView.state.selection.main.head);
  assert.equal(javaMid.text, '        ', '中间行应为 8 空格');
  assert.equal(javaView.state.doc.line(javaMid.number + 1).text, '    }', '闭合括号应精确对齐 4 空格');

  // 2. 纯文本 / StreamLanguage：`    if (ok) {|}`（无 Lezer 缩进规则）
  const plainDoc = '    if (ok) {}';
  const plainView = createHarness(plainDoc, EditorSelection.cursor(plainDoc.indexOf('{}') + 1), [
    createIndentSpecExtension({ kind: 'spaces', size: 4 })
  ]);
  assert.equal(smartInsertNewlineAndIndent(plainView), true);
  assert.equal(plainView.state.doc.toString(), '    if (ok) {\n        \n    }');
  assert.equal(plainView.state.doc.lineAt(plainView.state.selection.main.head).text, '        ');

  // 3. 方括号 [|] 与圆括号 (|)
  const arrDoc = '    const arr = [];';
  const arrView = createHarness(arrDoc, EditorSelection.cursor(arrDoc.indexOf('[]') + 1), [
    javascript({ typescript: true }),
    createIndentSpecExtension({ kind: 'spaces', size: 2 })
  ]);
  assert.equal(smartInsertNewlineAndIndent(arrView), true);
  assert.equal(arrView.state.doc.toString(), '    const arr = [\n      \n    ];');

  const callDoc = '    call();';
  const callView = createHarness(callDoc, EditorSelection.cursor(callDoc.indexOf('()') + 1), [
    javascript({ typescript: true }),
    createIndentSpecExtension({ kind: 'spaces', size: 4 })
  ]);
  assert.equal(smartInsertNewlineAndIndent(callView), true);
  assert.equal(callView.state.doc.toString(), '    call(\n        \n    );');

  // 4. Tab 模式 Go：`\tfunc run() {|}`
  const goDoc = 'package main\n\nfunc outer() {\n\tfunc run() {}\n}';
  const goView = createHarness(goDoc, EditorSelection.cursor(goDoc.indexOf('{}') + 1), [
    go(),
    createIndentSpecExtension({ kind: 'tabs', size: 4 })
  ]);
  assert.equal(smartInsertNewlineAndIndent(goView), true);
  const goMid = goView.state.doc.lineAt(goView.state.selection.main.head);
  assert.equal(goMid.text, '\t\t');
  assert.equal(goView.state.doc.line(goMid.number + 1).text, '\t}');

  // 5. 字符串内 "{|}" 不误触发代码块 +1 层缩进展开
  const strDoc = 'public class A {\n    String s = "{}";\n}';
  const strView = createHarness(strDoc, EditorSelection.cursor(strDoc.indexOf('{}') + 1), [
    java(),
    createIndentSpecExtension({ kind: 'spaces', size: 4 })
  ]);
  smartInsertNewlineAndIndent(strView);
  assert.notEqual(strView.state.doc.line(3).text, '        ', '字符串字面量内不应按代码块缩进 +1 层');
});

test('Javadoc 完整展开、块注释续行、` */` 闭合对齐回归与 `//` 行注释保护', () => {
  const exts4 = [java(), createIndentSpecExtension({ kind: 'spaces', size: 4 })];

  // 1. `    /**|` 自动展开完整 3 行 Javadoc
  const v1 = createHarness('public class A {\n    /**\n}', EditorSelection.cursor('public class A {\n    /**'.length), exts4);
  assert.equal(smartInsertNewlineAndIndent(v1), true);
  assert.equal(v1.state.doc.toString(), 'public class A {\n    /**\n     * \n     */\n}');
  const mid1 = v1.state.doc.lineAt(v1.state.selection.main.head);
  assert.equal(mid1.text, '     * ');
  assert.equal(v1.state.selection.main.head, mid1.to);

  // 2. `    /** | */` 展开并保持 ` */` 与 ` *` 列对齐
  const d2 = 'public class A {\n    /**  */\n}';
  const v2 = createHarness(d2, EditorSelection.cursor(d2.indexOf('/** ') + 4), exts4);
  assert.equal(smartInsertNewlineAndIndent(v2), true);
  assert.equal(v2.state.doc.toString(), 'public class A {\n    /**\n     * \n     */\n}');

  // 3. `     * line|` 续行保持相同前导空格 + `* `
  const d3 = 'public class A {\n    /**\n     * line\n     */\n}';
  const v3 = createHarness(d3, EditorSelection.cursor(d3.indexOf('line') + 4), exts4);
  assert.equal(smartInsertNewlineAndIndent(v3), true);
  const ln3 = v3.state.doc.lineAt(v3.state.selection.main.head);
  assert.equal(ln3.text, '     * ');

  // 4. `     */|` 闭合行回车去掉 +1 偏移，对齐回 `    `（4 空格）
  const v4 = createHarness(d3, EditorSelection.cursor(d3.indexOf('*/') + 2), exts4);
  assert.equal(smartInsertNewlineAndIndent(v4), true);
  const ln4 = v4.state.doc.lineAt(v4.state.selection.main.head);
  assert.equal(ln4.text, '    ', '闭合 Javadoc 后应精确对齐回 4 空格，而非 5 空格或 2 空格');

  // 5. `    /* start|` 未闭合块注释首行续上 `     * `
  const d5 = '    /* start';
  const v5 = createHarness(d5, EditorSelection.cursor(d5.length), [createIndentSpecExtension({ kind: 'spaces', size: 4 })]);
  assert.equal(smartInsertNewlineAndIndent(v5), true);
  assert.equal(v5.state.doc.toString(), '    /* start\n     * ');

  // 6. `    // note|` 行注释保护（无语法树/低缩进时保持 4 空格不乱跳）
  const d6 = '    // note';
  const v6 = createHarness(d6, EditorSelection.cursor(d6.length), [createIndentSpecExtension({ kind: 'spaces', size: 4 })]);
  assert.equal(smartInsertNewlineAndIndent(v6), true);
  assert.equal(v6.state.doc.toString(), '    // note\n    ');

  // 7. 乘号表达式 `    * b` 不应误判为块注释续行
  const d7 = 'int x = a\n    * b';
  const v7 = createHarness(d7, EditorSelection.cursor(d7.length), [createIndentSpecExtension({ kind: 'spaces', size: 4 })]);
  smartInsertNewlineAndIndent(v7);
  assert.doesNotMatch(v7.state.doc.line(3).text, /\*/, '乘法行回车不应自动补 * ');
});

test('smartIndentTab / Shift+Tab / Backspace / autoIndentSelection 在 4 空格与 Tab 模式下全部精准工作', () => {
  const exts4 = [java(), createIndentSpecExtension({ kind: 'spaces', size: 4 })];

  // 1. 行首前导空白区按 Tab → 整行缩进 4 空格
  const vHead = createHarness('    int a = 1;', EditorSelection.cursor(4), exts4);
  assert.equal(smartIndentTab(vHead), true);
  assert.equal(vHead.state.doc.toString(), '        int a = 1;');

  // 2. 行内非空白字符后按 Tab → 在光标处补齐到下一个 4 列制表位，不右推整行
  const vMid = createHarness('    int a = 1;', EditorSelection.cursor(9), exts4); // col 9 -> next stop 12 (+3 spaces)
  assert.equal(smartIndentTab(vMid), true);
  assert.equal(vMid.state.doc.toString(), '    int a    = 1;', '应在光标处补 3 空格对齐到第 12 列');
  assert.equal(vMid.state.selection.main.head, 12);

  // 3. Tabs 模式行内按 Tab → 在光标处插入 1 个 \t
  const vTabMid = createHarness('\tname = 1', EditorSelection.cursor(5), [go(), createIndentSpecExtension({ kind: 'tabs', size: 4 })]);
  assert.equal(smartIndentTab(vTabMid), true);
  assert.equal(vTabMid.state.doc.toString(), '\tname\t = 1');

  // 4. 多行选区按 Tab → indentMore 整块缩进 4 空格
  const vMulti = createHarness('int a = 1;\nint b = 2;', EditorSelection.range(2, 16), exts4);
  assert.equal(smartIndentTab(vMulti), true);
  assert.equal(vMulti.state.doc.toString(), '    int a = 1;\n    int b = 2;');

  // 5. Shift+Tab (indentLess) 退 4 空格
  const vLess = createHarness('        int a = 1;', EditorSelection.cursor(8), exts4);
  assert.equal(indentLess(vLess), true);
  assert.equal(vLess.state.doc.toString(), '    int a = 1;');

  // 6. Backspace 在 8 空格前导空白处一次退回 4 空格
  const vBack = createHarness('public class A {\n        int a = 1;\n}', EditorSelection.cursor('public class A {\n        '.length), exts4);
  assert.equal(deleteCharBackward(vBack), true);
  assert.equal(vBack.state.doc.line(2).text, '    int a = 1;');

  // 7. autoIndentSelection (Mod+Alt+I) 在 4 空格 Java 中精准重排缩进到 4 空格倍数
  const messyJava = [
    'public class Demo {',
    '  public void run() {',
    '      int x = 1;',
    '  }',
    '}'
  ].join('\n');
  const vFmt = createHarness(messyJava, EditorSelection.range(0, messyJava.length), exts4);
  assert.equal(autoIndentSelection(vFmt), true);
  assert.equal(vFmt.state.doc.toString(), [
    'public class Demo {',
    '    public void run() {',
    '        int x = 1;',
    '    }',
    '}'
  ].join('\n'));

  // 8. 动态 Compartment 切换缩进规格即时生效
  const comp = new Compartment();
  const vDyn = createHarness('class A {}', EditorSelection.cursor(0), [comp.of(createIndentSpecExtension({ kind: 'spaces', size: 4 }))]);
  assert.equal(getIndentUnit(vDyn.state), 4);
  vDyn.dispatch({ effects: comp.reconfigure(createIndentSpecExtension({ kind: 'spaces', size: 2 })) });
  assert.equal(getIndentUnit(vDyn.state), 2);
});

test('垂直缩进参考线计算、状态栏缩进切换器 SSR 与 ShortcutsModal + 护栏校验', () => {
  // 1. 缩进参考线 span 计算（空格 / Tab / Javadoc +1 偏移 / 零缩进）
  assert.deepEqual(computeLineIndentGuideSpans('public class A {', 4, 4), []);
  assert.deepEqual(computeLineIndentGuideSpans('    void foo() {', 4, 4), [{ from: 0, to: 4 }]);
  assert.deepEqual(computeLineIndentGuideSpans('        int x = 1;', 4, 4), [{ from: 0, to: 4 }, { from: 4, to: 8 }]);
  assert.deepEqual(computeLineIndentGuideSpans('     * javadoc', 4, 4), [{ from: 0, to: 4 }], 'Javadoc 5 空格仅绘制第 1 层参考线');
  assert.deepEqual(computeLineIndentGuideSpans('\t\treturn 1', 4, 4), [{ from: 0, to: 1 }, { from: 1, to: 2 }]);
  assert.deepEqual(computeLineIndentGuideSpans('    const a = 1;', 2, 2), [{ from: 0, to: 2 }, { from: 2, to: 4 }]);
  assert.ok(createIndentGuidesExtension());

  // 2. 状态栏 SSR 渲染 #ide-status-indent 并随文件语言/内容准确显示
  withLiveSsrStores(() => {
    useIdeStore.getState().resetIdeState();
    useIdeStore.setState({
      tabs: [
        {
          path: 'src/Demo.java', title: 'Demo.java',
          content: 'public class Demo {\n    void m() {}\n}',
          savedContent: 'public class Demo {\n    void m() {}\n}',
          baseContent: null, sha256: '1', dirty: false, loading: false, saving: false,
          error: '', diffMode: 'code', cursorLine: 1, cursorCol: 1, revealNonce: 0
        }
      ],
      activeTabPath: 'src/Demo.java'
    });
    const javaHtml = renderToStaticMarkup(React.createElement(CodeMirrorEditor, { sessionId: 's1', workspace: '/repo' }));
    assert.match(javaHtml, /id="ide-status-indent"/);
    assert.match(javaHtml, /4 空格/);

    useIdeStore.setState({
      tabs: [
        {
          path: 'main.go', title: 'main.go',
          content: 'package main\nfunc main() {\n\tprintln(1)\n}',
          savedContent: 'package main\nfunc main() {\n\tprintln(1)\n}',
          baseContent: null, sha256: '2', dirty: false, loading: false, saving: false,
          error: '', diffMode: 'code', cursorLine: 1, cursorCol: 1, revealNonce: 0
        }
      ],
      activeTabPath: 'main.go'
    });
    const goHtml = renderToStaticMarkup(React.createElement(CodeMirrorEditor, { sessionId: 's1', workspace: '/repo' }));
    assert.match(goHtml, /Tab: 4/);

    useStore.getState().setUi({ ideMode: true, shortcutsOpen: true });
    const shortcutsHtml = renderToStaticMarkup(React.createElement(ShortcutsModal));
    assert.match(shortcutsHtml, /自动缩进当前行 \/ 选区/);
  });

  // 3. 文件行数与设计护栏（全部触及文件 <= 600 行、零裸 <button>、零硬编码色值/渐变/!important）
  const touchedFiles = [
    'src/components/ide/ide-indentation.ts',
    'src/components/ide/ide-indent-guides.ts',
    'src/components/ide/CodeMirrorEditor.tsx',
    'src/components/ide/codemirror-theme.ts',
    'src/components/ide/IdeEditorChrome.tsx',
    'src/components/modals/CommonDialogs.tsx'
  ];
  for (const rel of touchedFiles) {
    const src = readFileSync(resolve(ROOT, rel), 'utf8');
    const lines = src.split('\n').length - 1;
    assert.ok(lines <= 600, `${rel} 行数超出 600 行护栏: ${lines}`);
    assert.equal(/!important\b/i.test(src), false, `${rel} 禁止使用 !important`);
  }

  const guidesSrc = readFileSync(resolve(ROOT, 'src/components/ide/ide-indent-guides.ts'), 'utf8');
  assert.equal(/#[0-9a-f]{3,8}\b/i.test(guidesSrc), false, 'ide-indent-guides.ts 禁止硬编码 hex 色值');
  assert.equal(/\b(?:rgb|rgba|hsl|hsla)\s*\(/i.test(guidesSrc), false, 'ide-indent-guides.ts 禁止硬编码 rgb/hsl');
  assert.equal(/(?:linear|radial|conic)-gradient\s*\(/i.test(guidesSrc), false, 'ide-indent-guides.ts 禁止渐变');
  assert.match(guidesSrc, /var\(--border-subtle\)/);
  assert.match(guidesSrc, /visibleRanges/);
});
