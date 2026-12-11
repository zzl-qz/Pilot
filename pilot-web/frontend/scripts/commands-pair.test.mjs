import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import * as nodeModule from 'node:module';
import { dirname, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import React from 'react';
import { renderToStaticMarkup } from 'react-dom/server';
import {
  buildCommandFailurePrompt,
  parseAnsiSegments,
  parseCommandFileLink,
  sliceLineWithFileLinks,
  sliceLineWithMatches,
  splitAnsiLines,
  splitTextWithFileLinks
} from '../src/lib/command-tasks.js';

nodeModule.registerHooks?.({
  load(url, context, nextLoad) {
    if (url.endsWith('.css')) return { format: 'module', shortCircuit: true, source: 'export default {};' };
    return nextLoad(url, context);
  }
});

const root = resolve(dirname(fileURLToPath(import.meta.url)), '..');

function ensureBrowserGlobals() {
  if (typeof globalThis.window !== 'undefined') return;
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
  globalThis.document ??= { title: '', hidden: false, querySelector: () => null, getElementById: () => null };
  globalThis.requestAnimationFrame ??= () => 1;
  globalThis.cancelAnimationFrame ??= () => {};
}

test('parseCommandFileLink: 识别主流语言与构建工具堆栈/报错路径与行号（跨平台）', () => {
  assert.deepEqual(
    parseCommandFileLink('src/foo/Bar.tsx:42:10'),
    { path: 'src/foo/Bar.tsx', line: 42, column: 10, raw: 'src/foo/Bar.tsx:42:10' }
  );
  assert.deepEqual(
    parseCommandFileLink('pricing.test.js:10:10'),
    { path: 'pricing.test.js', line: 10, column: 10, raw: 'pricing.test.js:10:10' }
  );
  assert.deepEqual(
    parseCommandFileLink('pilot-core/src/main/java/com/pilot/Foo.java:42'),
    { path: 'pilot-core/src/main/java/com/pilot/Foo.java', line: 42, column: null, raw: 'pilot-core/src/main/java/com/pilot/Foo.java:42' }
  );

  // Java / Maven / Checkstyle
  assert.deepEqual(
    parseCommandFileLink('[ERROR] /abs/path/src/Foo.java:[42,15] cannot find symbol', '/abs/path'),
    { path: 'src/Foo.java', line: 42, column: 15, raw: '/abs/path/src/Foo.java:[42,15]' }
  );
  assert.deepEqual(
    parseCommandFileLink('src/Foo.java:[42,15]'),
    { path: 'src/Foo.java', line: 42, column: 15, raw: 'src/Foo.java:[42,15]' }
  );
  assert.deepEqual(
    parseCommandFileLink('src/Foo.java:[42]'),
    { path: 'src/Foo.java', line: 42, column: null, raw: 'src/Foo.java:[42]' }
  );

  // TypeScript / MSBuild
  assert.deepEqual(
    parseCommandFileLink('src/App.tsx(28,5): error TS2322'),
    { path: 'src/App.tsx', line: 28, column: 5, raw: 'src/App.tsx(28,5)' }
  );
  assert.deepEqual(
    parseCommandFileLink('src\\components\\App.tsx(28, 5)'),
    { path: 'src/components/App.tsx', line: 28, column: 5, raw: 'src\\components\\App.tsx(28, 5)' }
  );

  // Python Traceback
  assert.deepEqual(
    parseCommandFileLink('  File "/abs/path/app/main.py", line 42, in handle_request', '/abs/path'),
    { path: 'app/main.py', line: 42, column: null, raw: 'File "/abs/path/app/main.py", line 42' }
  );
  assert.deepEqual(
    parseCommandFileLink('  File "app/main.py", line 17'),
    { path: 'app/main.py', line: 17, column: null, raw: 'File "app/main.py", line 17' }
  );

  // Node --test file:// URI (Unix & Windows & URL-encoded spaces)
  assert.deepEqual(
    parseCommandFileLink('    at TestContext.<anonymous> (file:///abs/path/pricing.test.js:10:10)', '/abs/path'),
    { path: 'pricing.test.js', line: 10, column: 10, raw: 'file:///abs/path/pricing.test.js:10:10' }
  );
  assert.deepEqual(
    parseCommandFileLink('    at run (file:///c:/Users/Dev/Pilot/src/index.ts:12:4)', 'C:\\Users\\Dev\\Pilot'),
    { path: 'src/index.ts', line: 12, column: 4, raw: 'file:///c:/Users/Dev/Pilot/src/index.ts:12:4' }
  );
  assert.deepEqual(
    parseCommandFileLink('at fn (file:///Users/dev/My%20Repo/src/App.tsx:8:2)', '/Users/dev/My Repo'),
    { path: 'src/App.tsx', line: 8, column: 2, raw: 'file:///Users/dev/My%20Repo/src/App.tsx:8:2' }
  );

  // macOS /private/var <-> /var 双向等价，同时拒绝前缀撞名目录
  assert.deepEqual(
    parseCommandFileLink('/private/var/folders/ab/demo/src/index.ts:8:3', '/var/folders/ab/demo'),
    { path: 'src/index.ts', line: 8, column: 3, raw: '/private/var/folders/ab/demo/src/index.ts:8:3' }
  );
  assert.deepEqual(
    parseCommandFileLink('/var/folders/ab/demo/src/index.ts:8', '/private/var/folders/ab/demo'),
    { path: 'src/index.ts', line: 8, column: null, raw: '/var/folders/ab/demo/src/index.ts:8' }
  );
  assert.equal(
    parseCommandFileLink('/private/var/folders/ab/demo2/src/index.ts:8', '/var/folders/ab/demo'),
    null
  );

  // Windows 盘符与反斜杠大小写不敏感匹配，同时保留源码原大小写
  assert.deepEqual(
    parseCommandFileLink('c:\\users\\dev\\pilot\\src\\App.tsx:19:4', 'C:\\Users\\Dev\\Pilot\\'),
    { path: 'src/App.tsx', line: 19, column: 4, raw: 'c:\\users\\dev\\pilot\\src\\App.tsx:19:4' }
  );

  // 含空格工作区的未加引号绝对路径
  assert.deepEqual(
    parseCommandFileLink('[ERROR] /Users/dev/My Project/src/Foo.java:[15,3]', '/Users/dev/My Project'),
    { path: 'src/Foo.java', line: 15, column: 3, raw: '/Users/dev/My Project/src/Foo.java:[15,3]' }
  );

  // 子目录 workdir 自动补齐工作区相对路径，避免重复拼接与干扰绝对路径
  assert.deepEqual(
    parseCommandFileLink('src/App.tsx(28,5)', '/repo', '/repo/pilot-web/frontend'),
    { path: 'pilot-web/frontend/src/App.tsx', line: 28, column: 5, raw: 'src/App.tsx(28,5)' }
  );
  assert.deepEqual(
    parseCommandFileLink('pilot-web/frontend/src/App.tsx:28:5', '/repo', '/repo/pilot-web/frontend'),
    { path: 'pilot-web/frontend/src/App.tsx', line: 28, column: 5, raw: 'pilot-web/frontend/src/App.tsx:28:5' }
  );
  assert.deepEqual(
    parseCommandFileLink('/repo/pilot-core/Foo.java:42', '/repo', '/repo/pilot-web/frontend'),
    { path: 'pilot-core/Foo.java', line: 42, column: null, raw: '/repo/pilot-core/Foo.java:42' }
  );
});

test('parseCommandFileLink & splitTextWithFileLinks: 严格拦截 URL、内置模块、依赖、越界路径及时间戳/版本号', () => {
  const blockedSamples = [
    'http://localhost:5173/src/App.tsx:10:2',
    'https://example.com/docs/src/App.tsx:10:2',
    'at Module._load (node:internal/modules/cjs/loader.js:900:12)',
    'at render (node_modules/react-dom/index.js:123:4)',
    'at render (/ws/node_modules/vitest/dist/index.js:12:3)',
    'at fn (/other/project/src/App.tsx:10:2)',
    'at fn (C:\\other\\project\\src\\App.tsx:10:2)',
    'at fn (file:///other/project/pricing.test.js:10:10)',
    'File "/usr/lib/python3.11/json/__init__.py", line 346',
    'at fn (../../outside/secret.ts:10:2)',
    'at fn (src/../../outside/secret.ts:10:2)',
    'at fn (/ws/../other/secret.ts:10:2)',
    'at fn (file:///ws/%2e%2e/other/secret.ts:10:2)',
    '12:34:56',
    '[12:34:56] INFO ready',
    'version v1.2.3:45',
    'listening on 127.0.0.1:9999',
    'http server localhost:5173',
    'unknown.ext:10:2',
    '.ts:10',
    'src/App.tsx:0:5'
  ];

  for (const sample of blockedSamples) {
    assert.equal(parseCommandFileLink(sample, '/ws'), null, `不应误判为工作区链接: ${sample}`);
    const parts = splitTextWithFileLinks(sample, '/ws');
    assert.equal(parts.some((p) => p.link !== null), false, `splitTextWithFileLinks 不应产出链接: ${sample}`);
    assert.equal(parts.map((p) => p.text).join(''), sample, '切分拼接必须与原文完全一致');
  }

  // 无 workspace 时拒绝任何绝对路径
  assert.equal(parseCommandFileLink('/ws/src/App.tsx:10:2'), null);
  assert.equal(parseCommandFileLink('C:\\ws\\src\\App.tsx:10:2'), null);

  // 同行混合无效路径与多个有效路径：只链接有效部分并保持原文无损
  const mixed = 'skip /other/a.ts:1 and see src/a.ts:12:3 -> (file:///ws/src/b.tsx:24:8).';
  const parts = splitTextWithFileLinks(mixed, '/ws');
  assert.equal(parts.map((p) => p.text).join(''), mixed);
  const links = parts.filter((p) => p.link).map((p) => ({ path: p.link.path, line: p.link.line, col: p.link.column }));
  assert.deepEqual(links, [
    { path: 'src/a.ts', line: 12, col: 3 },
    { path: 'src/b.tsx', line: 24, col: 8 }
  ]);
});

test('sliceLineWithFileLinks: 兼容 ANSI 颜色分段（如 tsc --pretty）与搜索关键词 <mark> 高亮', () => {
  const tscLine = '\u001b[96msrc/App.tsx\u001b[0m:\u001b[93m28\u001b[0m:\u001b[93m5\u001b[0m - \u001b[91merror\u001b[0m TS2322';
  const lines = splitAnsiLines(parseAnsiSegments(tscLine));
  assert.equal(lines.length, 1);

  const matched = sliceLineWithMatches(lines[0], 'App');
  assert.equal(matched.matchCount, 1);

  const chunks = sliceLineWithFileLinks(matched.parts, '/ws');
  assert.equal(chunks.length, 2);
  assert.deepEqual(chunks[0].link, { path: 'src/App.tsx', line: 28, column: 5, raw: 'src/App.tsx:28:5' });
  assert.equal(chunks[0].parts.map((p) => p.text).join(''), 'src/App.tsx:28:5');
  assert.equal(chunks[0].parts.some((p) => p.match && p.text === 'App' && p.classes.includes('ansi-cyan')), true);
  assert.equal(chunks[0].parts.some((p) => p.text === '28' && p.classes.includes('ansi-yellow')), true);
  assert.equal(chunks[1].link, null);
  assert.equal(chunks[1].parts.map((p) => p.text).join(''), ' - error TS2322');
});

test('buildCommandFailurePrompt: 生成 fix / quote 提示词，剥离 ANSI 并严格限制 60 行与 3200 字符', () => {
  const task = {
    taskId: 'cmd-1',
    command: 'npm test',
    status: 'FAILED',
    exitCode: 1,
    workdir: '/workspace/pilot'
  };
  const ansiLog = '\u001b[31mFAIL\u001b[0m pricing.test.js:10:10\nAssertionError: expected 10 to equal 12';

  const fixPrompt = buildCommandFailurePrompt(task, ansiLog, 'fix');
  assert.match(fixPrompt, /npm test/);
  assert.match(fixPrompt, /退出码 1/);
  assert.match(fixPrompt, /\/workspace\/pilot/);
  assert.match(fixPrompt, /定位报错根因/);
  assert.match(fixPrompt, /重新运行 `npm test` 验证通过/);
  assert.equal(fixPrompt.includes('\u001b'), false, '提示词不得残留 ANSI 控制字符');
  assert.match(fixPrompt, /FAIL pricing\.test\.js:10:10/);

  const quotePrompt = buildCommandFailurePrompt(task, ansiLog, 'quote');
  assert.match(quotePrompt, /^> 命令报错引用：`npm test`/);
  assert.match(quotePrompt, /> 状态：失败（退出码 1）/);
  assert.match(quotePrompt, /> 工作目录：`\/workspace\/pilot`/);
  assert.equal(quotePrompt.includes('重新运行'), false, 'quote 模式只提供干净引用，不强加修复指令');

  // 超过 60 行：只保留最后 60 行并标注省略提示
  const manyLines = Array.from({ length: 85 }, (_, i) => `line-${i + 1}: detail`).join('\n');
  const trimmedLinesPrompt = buildCommandFailurePrompt(task, manyLines, 'fix');
  assert.match(trimmedLinesPrompt, /已省略前部 25 行/);
  const blockMatch = trimmedLinesPrompt.match(/```text\n([\s\S]*?)\n```/);
  assert.ok(blockMatch);
  const blockLines = blockMatch[1].split('\n');
  assert.equal(blockLines.length, 60);
  assert.equal(blockLines[0], 'line-26: detail');
  assert.equal(blockLines[59], 'line-85: detail');

  // 超过 3200 字符：截取尾部 <= 3200 字符并标注省略提示，不破坏代理对
  const longSingleLine = 'A'.repeat(2000) + '😀'.repeat(1200) + 'TAIL_ERR';
  const trimmedCharsPrompt = buildCommandFailurePrompt(task, longSingleLine, 'quote');
  assert.match(trimmedCharsPrompt, /已省略前部/);
  const charBlock = trimmedCharsPrompt.match(/```text\n([\s\S]*?)\n```/);
  assert.ok(charBlock);
  assert.ok(charBlock[1].length <= 3200, `日志片段不得超过 3200 字符，实际 ${charBlock[1].length}`);
  assert.ok(charBlock[1].endsWith('TAIL_ERR'));
  const firstCode = charBlock[1].charCodeAt(0);
  assert.equal(firstCode >= 0xdc00 && firstCode <= 0xdfff, false, '截断起点不得出现孤立低代理项');

  // 日志中包含反引号代码块时自动切换围栏
  const fencedLog = 'error:\n```js\nthrow new Error("boom")\n```';
  const safeFencePrompt = buildCommandFailurePrompt(task, fencedLog, 'fix');
  assert.match(safeFencePrompt, /~~~~text\n/);
});

test('CommandsPanel SSR 与交互逻辑：失败/超时展示诊断按钮、源码路径可点击跳转、空闲直发与运行中回填', async () => {
  ensureBrowserGlobals();
  const { useStore } = await import('../src/store.js');
  const {
    CommandsPanel,
    fixCommandWithPilot,
    quoteCommandFailureToComposer
  } = await import('../src/components/inspector/CommandsPanel.js');

  const prev = useStore.getState();
  const origSyncStore = React.useSyncExternalStore;
  React.useSyncExternalStore = (subscribe, getSnapshot) => origSyncStore(subscribe, getSnapshot, getSnapshot);
  const failedTask = {
    taskId: 'cmd-fail',
    command: 'node --test pricing.test.js',
    status: 'FAILED',
    exitCode: 1,
    workdir: '/workspace/pilot',
    startedAt: '2026-12-09T10:00:00Z',
    finishedAt: '2026-12-09T10:00:02Z'
  };
  const timeoutTask = {
    taskId: 'cmd-timeout',
    command: 'mvn test',
    status: 'TIMED_OUT',
    exitCode: null,
    workdir: '/workspace/pilot'
  };
  const okTask = {
    taskId: 'cmd-ok',
    command: 'npm run build',
    status: 'COMPLETED',
    exitCode: 0,
    workdir: '/workspace/pilot'
  };
  const runningTask = {
    taskId: 'cmd-run',
    command: 'npm run dev',
    status: 'RUNNING',
    exitCode: null,
    workdir: '/workspace/pilot'
  };

  const sampleLog = [
    '[12:34:56] starting test suite',
    '\u001b[31mFAIL\u001b[0m at TestContext (file:///workspace/pilot/pricing.test.js:10:10)',
    '\u001b[96msrc/App.tsx\u001b[0m:\u001b[93m28\u001b[0m:\u001b[93m5\u001b[0m - error TS2322',
    '[ERROR] /workspace/pilot/pilot-core/src/Foo.java:[42,15] missing semicolon',
    '  File "/workspace/pilot/app/main.py", line 19, in calc',
    '    at Module._load (node:internal/modules/cjs/loader.js:900:12)',
    '    at render (/workspace/pilot/node_modules/react/index.js:12:3)',
    '    at ext (/outside/repo/secret.ts:7:1)',
    '    see https://example.com/src/App.tsx:99:1 and ../../outside.ts:4'
  ].join('\n');

  try {
    // 1) FAILED 任务：渲染诊断修复 + 引用报错按钮，以及精准的源码定位链接
    useStore.setState({
      sessionId: 's-pair',
      workspace: '/workspace/pilot',
      commandTasks: [failedTask],
      commandDetail: failedTask,
      commandLog: { text: sampleLog, offset: sampleLog.length, trimmed: 0, truncated: false, eof: true },
      commandTasksError: '',
      commandLogError: ''
    });

    const failedHtml = renderToStaticMarkup(React.createElement(CommandsPanel));
    assert.match(failedHtml, /id="command-fix-with-pilot"/);
    assert.match(failedHtml, /pilot-btn--primary/);
    assert.match(failedHtml, />诊断修复</);
    assert.match(failedHtml, /id="command-quote-error"/);
    assert.match(failedHtml, /pilot-btn--secondary/);
    assert.match(failedHtml, />引用报错</);

    // 4 处工作区源码路径应渲染为语义链接（零裸 <button>）
    assert.match(failedHtml, /<a href="#open-file" role="button" class="command-log-file-link" title="点击在文件面板定位 pricing\.test\.js:10"[^>]*data-file-path="pricing\.test\.js" data-file-line="10"/);
    assert.match(failedHtml, /<a href="#open-file" role="button" class="command-log-file-link" title="点击在文件面板定位 src\/App\.tsx:28"[^>]*data-file-path="src\/App\.tsx" data-file-line="28"/);
    assert.match(failedHtml, /<a href="#open-file" role="button" class="command-log-file-link" title="点击在文件面板定位 pilot-core\/src\/Foo\.java:42"[^>]*data-file-path="pilot-core\/src\/Foo\.java" data-file-line="42"/);
    assert.match(failedHtml, /<a href="#open-file" role="button" class="command-log-file-link" title="点击在文件面板定位 app\/main\.py:19"[^>]*data-file-path="app\/main\.py" data-file-line="19"/);

    // 链接数量严格等于 4（不误链时间戳、node:internal、node_modules、外部路径、URL、.. 穿越）
    const linkMatches = failedHtml.match(/class="command-log-file-link"/g) || [];
    assert.equal(linkMatches.length, 4, `应严格渲染 4 个工作区源码链接，实际 ${linkMatches.length}`);

    // 2) TIMED_OUT 任务同样属于 danger 终态：显示诊断按钮
    useStore.setState({ commandTasks: [timeoutTask], commandDetail: timeoutTask });
    const timeoutHtml = renderToStaticMarkup(React.createElement(CommandsPanel));
    assert.match(timeoutHtml, /id="command-fix-with-pilot"/);
    assert.match(timeoutHtml, /id="command-quote-error"/);

    // 3) COMPLETED(0) 与 RUNNING 任务不得显示诊断按钮
    useStore.setState({ commandTasks: [okTask], commandDetail: okTask });
    const okHtml = renderToStaticMarkup(React.createElement(CommandsPanel));
    assert.doesNotMatch(okHtml, /id="command-fix-with-pilot"/);
    assert.doesNotMatch(okHtml, /id="command-quote-error"/);

    useStore.setState({ commandTasks: [runningTask], commandDetail: runningTask });
    const runHtml = renderToStaticMarkup(React.createElement(CommandsPanel));
    assert.doesNotMatch(runHtml, /id="command-fix-with-pilot"/);
    assert.doesNotMatch(runHtml, /id="command-quote-error"/);

    // 4) 交互行为验证：空闲直发 / 规划模式强制 act / 运行中安全填入草稿 / 引用报错聚焦
    const submittedCalls = [];
    const notices = [];
    let draft = '';
    let focusCount = 0;
    const composerMock = {
      getText: () => draft,
      setText: (text) => { draft = text; },
      appendText: (text) => { draft += text; },
      focus: () => { focusCount += 1; }
    };

    useStore.setState({
      running: false,
      ui: { ...useStore.getState().ui, executionMode: 'plan' },
      composerApi: composerMock,
      submitInput: async (text, attachments, imagePositions, options) => {
        submittedCalls.push({ text, options });
        return true;
      },
      showNotice: (msg) => { notices.push(msg); }
    });

    const fixIdleRes = await fixCommandWithPilot(failedTask, sampleLog);
    assert.equal(fixIdleRes, 'submitted');
    assert.equal(submittedCalls.length, 1);
    assert.match(submittedCalls[0].text, /node --test pricing\.test\.js/);
    assert.deepEqual(submittedCalls[0].options, { mode: 'act' });
    assert.ok(notices.some((n) => n.includes('诊断修复')));

    // 运行中：不直接 submitInput，而是填入输入框并聚焦、给提示
    useStore.setState({ running: true });
    draft = '已有草稿';
    const fixBusyRes = await fixCommandWithPilot(failedTask, sampleLog);
    assert.equal(fixBusyRes, 'drafted');
    assert.equal(submittedCalls.length, 1, '会话运行中不应强制 submitInput');
    assert.ok(draft.startsWith('已有草稿\n\n'), '应保留已有草稿并追加诊断指令');
    assert.match(draft, /node --test pricing\.test\.js/);
    assert.equal(focusCount, 1);
    assert.ok(notices.some((n) => n.includes('正在运行') && n.includes('输入框')));

    // 引用报错：填入干净引用并聚焦
    draft = '';
    const quoteOk = quoteCommandFailureToComposer(failedTask, sampleLog);
    assert.equal(quoteOk, true);
    assert.match(draft, /^> 命令报错引用：`node --test pricing\.test\.js`/);
    assert.equal(focusCount, 2);

    // composerApi 缺失时给出明确提示而不抛错
    useStore.setState({ composerApi: null });
    assert.equal(quoteCommandFailureToComposer(failedTask, sampleLog), false);
    assert.ok(notices.some((n) => n.includes('无法引用')));
  } finally {
    React.useSyncExternalStore = origSyncStore;
    useStore.setState(prev);
  }
});

test('CommandsPanel.tsx 与 commands.css 严格遵守无裸按钮、零硬编码色、零 !important 与窄屏换行约束', () => {
  const tsx = readFileSync(resolve(root, 'src/components/inspector/CommandsPanel.tsx'), 'utf8');
  const css = readFileSync(resolve(root, 'src/components/inspector/commands.css'), 'utf8');
  const cleanCss = css.replace(/\/\*[\s\S]*?\*\//g, '');

  assert.equal(/<button\b/.test(tsx), false, 'CommandsPanel.tsx 禁止出现裸 <button>');
  assert.equal(/!important/i.test(cleanCss), false, 'commands.css 禁止使用 !important');
  assert.equal(/(#[0-9a-f]{3,8}\b|rgba?\s*\(|hsla?\s*\()/i.test(cleanCss), false, 'commands.css 禁止硬编码颜色');
  assert.match(cleanCss, /\.command-detail-head\s*\{[^}]*flex-wrap:\s*wrap;/s, '详情头必须支持窄屏自动换行');
  assert.match(cleanCss, /\.command-terminal-actions\s*\{[^}]*flex-wrap:\s*wrap;/s, '操作栏必须支持窄屏自动换行');
  assert.match(cleanCss, /\.command-log-file-link\s*\{[^}]*color:\s*var\(--accent-primary\);/s, '源码定位链接必须使用语义 Token');
});
