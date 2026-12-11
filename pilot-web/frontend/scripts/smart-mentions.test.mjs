import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import test from 'node:test';
import {
  SMART_CONTEXT_SPECS,
  expandSmartContextMentions,
  extractSmartContextIds,
  filterServerReferenceMentions,
  filterSmartContextMentions,
  isSmartContextMention
} from '../src/lib/mention.ts';

const ROOT = new URL('..', import.meta.url);

function ensureNodeBrowserGlobals() {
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
  globalThis.document ??= { title: '', hidden: false, querySelector: () => null };
  globalThis.requestAnimationFrame ??= () => 1;
  globalThis.cancelAnimationFrame ??= () => {};
}

const RICH_SNAPSHOT = {
  changeReport: {
    files: [
      { path: 'src\\App.tsx', status: 'M', added: 24, removed: 6 },
      { path: 'src/lib/mention.ts', status: 'A', added: 118, removed: 0 },
      { path: 'assets/icon.bin', status: 'M', added: 0, removed: 0, countsKnown: false }
    ]
  },
  commandTasks: [
    {
      taskId: 'cmd-old',
      command: 'mvn test',
      status: 'FAILED',
      exitCode: 2,
      finishedAt: '2026-12-09T10:00:00.000Z'
    },
    {
      taskId: 'cmd-cancel',
      command: 'vite dev',
      status: 'CANCELLED',
      exitCode: 143,
      finishedAt: '2026-12-09T10:05:00.000Z'
    },
    {
      taskId: 'cmd-latest',
      command: 'npm test',
      status: 'FAILED',
      exitCode: 1,
      reason: 'AssertionError',
      finishedAt: '2026-12-09T10:10:00.000Z'
    },
    {
      taskId: 'cmd-run',
      command: 'npm run dev',
      status: 'RUNNING',
      exitCode: null,
      startedAt: '2026-12-09T10:11:00.000Z'
    }
  ],
  commandLogTaskId: 'cmd-latest',
  commandLog: {
    text: '\u001b[31mFAIL\u001b[0m scripts/demo.test.mjs\nAssertionError: expected 2 to equal 3\n'
  },
  ui: {
    mirror: {
      mode: 'live',
      url: 'http://localhost:5173/dashboard',
      title: '控制台'
    }
  },
  planItems: [
    { step: '定义智能上下文数据结构', status: 'completed' },
    { step: '接入菜单渲染与键盘导航', status: 'in_progress', note: '兼容无工作区' },
    { step: '补充单测与回归验证', status: 'pending' }
  ]
};

test('SMART_CONTEXT_SPECS 定义四个核心智能上下文令牌及预期中英文关键词', () => {
  assert.deepEqual(
    SMART_CONTEXT_SPECS.map((item) => item.token),
    ['@diff', '@errors', '@browser', '@plan']
  );
  assert.deepEqual(
    SMART_CONTEXT_SPECS.map((item) => item.label),
    ['当前改动', '最近报错', '当前网页', '当前计划']
  );
});

test('filterSmartContextMentions 裸 `@` 优先展示有实时内容的项，全空时回退展示 @diff 与 @errors', () => {
  // 1. 全空状态：回退展示 @diff 和 @errors 便于发现
  const emptyBare = filterSmartContextMentions('', {});
  assert.deepEqual(emptyBare.map((item) => item.token), ['@diff', '@errors']);
  assert.equal(emptyBare[0].active, false);
  assert.equal(emptyBare[0].status, '暂无改动');
  assert.equal(emptyBare[1].active, false);
  assert.equal(emptyBare[1].status, '暂无失败命令');

  // 2. 空白与单独 `@` 也等价于裸查询
  assert.deepEqual(filterSmartContextMentions('   ', null).map((item) => item.token), ['@diff', '@errors']);
  assert.deepEqual(filterSmartContextMentions('@', undefined).map((item) => item.token), ['@diff', '@errors']);

  // 3. 仅部分上下文有实时内容时，优先展示有内容的项
  const partial = filterSmartContextMentions('', {
    mirror: { mode: 'live', url: 'https://pilot.local/preview', title: '预览页' }
  });
  assert.deepEqual(partial.map((item) => item.token), ['@browser']);
  assert.equal(partial[0].active, true);
  assert.match(partial[0].status, /预览页/);

  // 4. about:blank 与 closed 不算有效打开网页；已取消命令不算失败命令
  const inactiveEdge = filterSmartContextMentions('', {
    mirror: { mode: 'live', url: 'about:blank', title: '' },
    commandTasks: [{ taskId: 'c1', command: 'vite', status: 'CANCELLED', exitCode: 143 }]
  });
  assert.deepEqual(inactiveEdge.map((item) => item.token), ['@diff', '@errors']);
  assert.equal(inactiveEdge.every((item) => !item.active), true);

  // 5. 全量实时内容时全部展示并带有准确动态副标
  const richBare = filterSmartContextMentions('', RICH_SNAPSHOT);
  assert.deepEqual(richBare.map((item) => item.token), ['@diff', '@errors', '@browser', '@plan']);
  assert.equal(richBare[0].status, '3 个文件');
  assert.equal(richBare[1].status, 'npm test · exit 1');
  assert.match(richBare[2].status, /控制台.*localhost:5173\/dashboard/);
  assert.equal(richBare[3].status, '剩余 2 步');
});

test('filterSmartContextMentions 带查询按令牌名、中文标题与中英文关键词不区分大小写匹配且不误伤文件名查询', () => {
  assert.deepEqual(filterSmartContextMentions('DIFF', {}).map((item) => item.token), ['@diff']);
  assert.deepEqual(filterSmartContextMentions('git', {}).map((item) => item.token), ['@diff']);
  assert.deepEqual(filterSmartContextMentions('改动', {}).map((item) => item.token), ['@diff']);
  assert.deepEqual(filterSmartContextMentions('err', {}).map((item) => item.token), ['@errors']);
  assert.deepEqual(filterSmartContextMentions('失败', {}).map((item) => item.token), ['@errors']);
  assert.deepEqual(filterSmartContextMentions('LOG', {}).map((item) => item.token), ['@errors']);
  assert.deepEqual(filterSmartContextMentions('url', {}).map((item) => item.token), ['@browser']);
  assert.deepEqual(filterSmartContextMentions('网页', {}).map((item) => item.token), ['@browser']);
  assert.equal(filterSmartContextMentions('网页', {})[0].status, '未打开页面');
  assert.deepEqual(filterSmartContextMentions('todo', {}).map((item) => item.token), ['@plan']);
  assert.deepEqual(filterSmartContextMentions('步骤', {}).map((item) => item.token), ['@plan']);
  assert.equal(filterSmartContextMentions('步骤', {})[0].status, '暂无计划');

  // 普通文件名查询不应误命中智能上下文
  for (const fileQuery of ['App', '组件', 'fresh', 'space', 'package.json']) {
    assert.deepEqual(filterSmartContextMentions(fileQuery, RICH_SNAPSHOT), [], `查询 "${fileQuery}" 不应误命中智能上下文`);
  }
});

test('extractSmartContextIds 与 expandSmartContextMentions 精准匹配独立令牌，不误伤邮箱与路径且保留原文', () => {
  // 1. 零副作用：无智能令牌、普通文件引用、邮箱、路径、衍生标识符均原样返回
  const untouchedCases = [
    '',
    '请帮我检查 @src/App.tsx 的渲染逻辑',
    '联系邮箱 a@diff.com 或 ops@errors.io 以及 team@plan.org',
    '文件路径 src/@diff/a.ts 与 src\\@browser\\page.tsx',
    '不要误伤 @diff/index.ts、@plan.md、@errors.log、@browser.tsx',
    '也不要误伤 @planner、@diffs、@errors_2、foo-@diff、@@diff'
  ];
  for (const text of untouchedCases) {
    assert.deepEqual(extractSmartContextIds(text), [], `"${text}" 不应提取智能上下文令牌`);
    assert.equal(expandSmartContextMentions(text, RICH_SNAPSHOT), text, `"${text}" 应原样返回零副作用`);
  }

  // 2. 独立令牌识别：首尾、空格、中文标点、英文句点、括号、大小写与去重
  assert.deepEqual(extractSmartContextIds('@diff'), ['diff']);
  assert.deepEqual(extractSmartContextIds('先看@diff，再修@errors。最后核对(@BROWSER)和@PLAN'), ['diff', 'errors', 'browser', 'plan']);
  assert.deepEqual(extractSmartContextIds('Please check @diff. Also verify @diff again'), ['diff']);

  // 3. 完整结构化扩展：保留原文不变，末尾追加 [已附加实时上下文]
  const prompt = '结合 @diff 和 @errors 定位问题，并核对 @browser 与 @plan';
  const expanded = expandSmartContextMentions(prompt, RICH_SNAPSHOT);
  assert.equal(expanded.startsWith(prompt), true, '扩展结果必须原样保留用户原文');
  assert.match(expanded, /\n\n\[已附加实时上下文\]\n/);
  assert.match(expanded, /- @diff（当前改动）：共 3 个未提交文件/);
  assert.match(expanded, /M src\/App\.tsx \(\+24 -6\)/);
  assert.match(expanded, /A src\/lib\/mention\.ts \(\+118 -0\)/);
  assert.match(expanded, /M assets\/icon\.bin（行数未知）/);
  assert.match(expanded, /- @errors（最近报错）：npm test（exit 1）/);
  assert.match(expanded, /失败原因：AssertionError/);
  assert.match(expanded, /FAIL scripts\/demo\.test\.mjs/);
  assert.doesNotMatch(expanded, /\u001b\[/, '命令日志摘要必须剥离 ANSI 控制序列');
  assert.match(expanded, /- @browser（当前网页）：控制台 · http:\/\/localhost:5173\/dashboard/);
  assert.match(expanded, /- @plan（当前计划）：已完成 1\/3 步，剩余 2 步/);
  assert.match(expanded, /\[进行中\] 接入菜单渲染与键盘导航（兼容无工作区）/);
  assert.match(expanded, /\[待办\] 补充单测与回归验证/);
  assert.doesNotMatch(expanded, /定义智能上下文数据结构/, '已完成步骤无需重复塞入待完成清单');

  // 4. 空状态显式提及与日志任务不匹配时的安全降级
  const emptyExpanded = expandSmartContextMentions('@diff @errors @browser @plan', {
    commandTasks: [{ taskId: 'c1', command: 'npm run build', status: 'FAILED', exitCode: 1 }],
    commandLogTaskId: 'other-task',
    commandLog: { text: '不应该泄露其他任务的日志' }
  });
  assert.match(emptyExpanded, /当前工作区暂无未提交改动/);
  assert.match(emptyExpanded, /npm run build（exit 1）/);
  assert.doesNotMatch(emptyExpanded, /不应该泄露其他任务的日志/);
  assert.match(emptyExpanded, /当前未打开浏览器页面/);
  assert.match(emptyExpanded, /当前会话暂无任务计划/);
});

test('ComposerSuggestions 融合智能上下文与工作区文件，支持无工作区边界并保持可访问性与接线契约', async () => {
  ensureNodeBrowserGlobals();
  const React = (await import('react')).default;
  const { renderToStaticMarkup } = await import('react-dom/server');
  const {
    ComposerSuggestions,
    buildRefSuggestionItems
  } = await import('../src/components/composer/ComposerSuggestions.tsx');

  // 1. 命中的智能上下文排在工作区文件之前
  const mixed = buildRefSuggestionItems('diff', ['src/lib/diff.ts', 'src/App.tsx'], RICH_SNAPSHOT);
  assert.equal(isSmartContextMention(mixed[0]), true);
  assert.equal(mixed[0].token, '@diff');
  assert.equal(mixed[1], 'src/lib/diff.ts');

  const mixedHtml = renderToStaticMarkup(React.createElement(ComposerSuggestions, {
    open: true,
    refMenu: { items: mixed },
    items: mixed,
    menuIndex: 0,
    onHoverIndex: () => {},
    onPickRef: () => {},
    onPickSlash: () => {}
  }));
  assert.match(mixedHtml, /id="composer-suggestions"[^>]*role="listbox"/);
  assert.match(mixedHtml, /composer-suggestions-group-label[^>]*>实时上下文</);
  assert.match(mixedHtml, /composer-suggestions-group-label[^>]*>工作区文件</);
  assert.match(mixedHtml, /id="composer-option-0"[^>]*aria-selected="true"/);
  assert.match(mixedHtml, /composer-context-token[^>]*>@diff</);
  assert.match(mixedHtml, /composer-context-title[^>]*>当前改动</);
  assert.match(mixedHtml, /composer-context-status is-live[^>]*>3 个文件</);
  assert.match(mixedHtml, /id="composer-option-1"[^>]*aria-label="src\/lib\/diff\.ts"/, '文件项必须保留精确路径作为 option 可访问名称');

  // 2. 工作区未打开/文件列表为空时依然能选智能上下文与服务端引用（@rules / @history）并给出温和提示
  const noWorkspaceItems = buildRefSuggestionItems('', [], {});
  assert.deepEqual(noWorkspaceItems.map((item) => item.token), ['@diff', '@errors', '@rules', '@history']);
  assert.deepEqual(filterServerReferenceMentions('').map((item) => item.token), ['@rules', '@history']);
  assert.deepEqual(filterServerReferenceMentions('rules').map((item) => item.token), ['@rules']);
  assert.deepEqual(filterServerReferenceMentions('历史').map((item) => item.token), ['@history']);
  const noWorkspaceHtml = renderToStaticMarkup(React.createElement(ComposerSuggestions, {
    open: true,
    refMenu: { items: noWorkspaceItems, fileNotice: '先选择工作区，再引用文件' },
    items: noWorkspaceItems,
    menuIndex: 1,
    onHoverIndex: () => {},
    onPickRef: () => {},
    onPickSlash: () => {}
  }));
  assert.match(noWorkspaceHtml, /id="composer-option-1"[^>]*aria-selected="true"/);
  assert.match(noWorkspaceHtml, /composer-ref-footer[^>]*>先选择工作区，再引用文件</);
  assert.doesNotMatch(noWorkspaceHtml, /工作区文件/);

  // 3. 纯文件查询不显示多余的实时上下文分组
  const filesOnly = buildRefSuggestionItems('App', ['src/App.tsx', 'README.md'], RICH_SNAPSHOT);
  assert.deepEqual(filesOnly, ['src/App.tsx']);
  const filesOnlyHtml = renderToStaticMarkup(React.createElement(ComposerSuggestions, {
    open: true,
    refMenu: { items: filesOnly },
    items: filesOnly,
    menuIndex: 0,
    onHoverIndex: () => {},
    onPickRef: () => {},
    onPickSlash: () => {}
  }));
  assert.doesNotMatch(filesOnlyHtml, /实时上下文/);
  assert.match(filesOnlyHtml, /aria-label="src\/App\.tsx"/);

  // 4. 源码接线契约检查
  const suggestionsSrc = await readFile(new URL('src/components/composer/ComposerSuggestions.tsx', ROOT), 'utf8');
  const composerSrc = await readFile(new URL('src/components/Composer.tsx', ROOT), 'utf8');
  assert.doesNotMatch(suggestionsSrc, /\bstyle=/, 'ComposerSuggestions.tsx 不得包含内联 style');
  assert.match(composerSrc, /expandSmartContextMentions\(/, 'Composer.tsx 发送路径必须接入 expandSmartContextMentions');
});
