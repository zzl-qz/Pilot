import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { dirname, resolve } from 'node:path';
import test from 'node:test';
import { fileURLToPath } from 'node:url';
import { loadMarkdownModules } from './markdown-test-dom.mjs';

const { FakeNode } = await loadMarkdownModules();
const {
  renderMarkdown,
  setMarkdownContext,
  setMarkdownNotifier
} = await import('../src/lib/content/markdown-render.js');
const { resolveMarkdownRelativePath } = await import('../src/lib/content/gfm-html.js');

const root = resolve(dirname(fileURLToPath(import.meta.url)), '..');

function collectElements(rootNode, predicate = () => true, out = []) {
  for (const child of rootNode.childNodes || []) {
    if (child.tag && child.tag !== '#text') {
      if (predicate(child)) out.push(child);
      collectElements(child, predicate, out);
    }
  }
  return out;
}

function renderToHost(md, options) {
  const host = new FakeNode('div');
  host.append(renderMarkdown(md, options));
  return host;
}

async function clickNode(node) {
  for (const handler of node.listeners?.click || []) {
    await handler({ preventDefault() {} });
  }
}

test('用户截图精确文本：反引号标签 + 工作区绝对路径 + 行号正确渲染为可点击 file-ref', async () => {
  const opened = [];
  setMarkdownContext({
    getWorkspace: () => '/Users/smt/Desktop/pilot',
    openFile: (path, line) => opened.push({ path, line })
  });

  const md = '核心逻辑在 [`ContextCompactor.java:1178`](/Users/smt/Desktop/pilot/pilot-core/src/main/java/com/pilot/core/session/ContextCompactor.java:1178) 处触发。';
  const host = renderToHost(md);
  const buttons = collectElements(host, (n) => n.tag === 'button' && n.classList.contains('file-ref'));
  assert.equal(buttons.length, 1);
  assert.equal(buttons[0].classList.contains('is-external-path'), false);
  assert.equal(buttons[0].querySelector('.file-ref-name')?.textContent, 'ContextCompactor.java');
  assert.equal(buttons[0].querySelector('.file-ref-line')?.textContent, 'L1178');
  assert.equal(buttons[0].title, 'pilot-core/src/main/java/com/pilot/core/session/ContextCompactor.java:1178');
  assert.ok(!host.textContent.includes('](/Users/smt/Desktop/pilot'), '不得原样吐出 Markdown 链接源码');

  await clickNode(buttons[0]);
  assert.deepEqual(opened, [
    { path: 'pilot-core/src/main/java/com/pilot/core/session/ContextCompactor.java', line: 1178 }
  ]);
});

test('冷启动 workspace 延迟补齐：options.workspace 覆盖全局空工作区，且 MarkdownBody/SplitSessionPane 正确订阅与透传', () => {
  const opened = [];
  setMarkdownContext({
    getWorkspace: () => '',
    openFile: (path, line) => opened.push({ path, line })
  });

  const md = '[`ContextCompactor.java:1178`](/Users/smt/Desktop/pilot/pilot-core/src/main/java/com/pilot/core/session/ContextCompactor.java:1178)';

  // 1. workspace 尚未回填时优雅降级为外部路径按钮，绝不吐原始 Markdown 源码
  const coldHost = renderToHost(md, { workspace: '' });
  const coldBtn = collectElements(coldHost, (n) => n.tag === 'button' && n.classList.contains('file-ref'))[0];
  assert.ok(coldBtn);
  assert.equal(coldBtn.classList.contains('is-external-path'), true);
  assert.equal(coldBtn.querySelector('.file-ref-name')?.textContent, 'ContextCompactor.java');
  assert.equal(coldBtn.querySelector('.file-ref-line')?.textContent, 'L1178');

  // 2. snapshot 回填 workspace 后重渲染升级为工作区内可打开按钮
  const hydratedHost = renderToHost(md, { workspace: '/Users/smt/Desktop/pilot' });
  const hydratedBtn = collectElements(hydratedHost, (n) => n.tag === 'button' && n.classList.contains('file-ref'))[0];
  assert.ok(hydratedBtn);
  assert.equal(hydratedBtn.classList.contains('is-external-path'), false);
  assert.equal(hydratedBtn.title, 'pilot-core/src/main/java/com/pilot/core/session/ContextCompactor.java:1178');

  // 3. 校验 MarkdownBody.tsx 订阅 store workspace 并在变化时 reset 重渲染，SplitSessionPane 透传 compareWorkspace
  const mdBodySrc = readFileSync(resolve(root, 'src/components/MarkdownBody.tsx'), 'utf8');
  assert.match(mdBodySrc, /useStore\(\(s\)\s*=>\s*s\.workspace\s*\|\|\s*s\.draftSession\?\.workspace\s*\|\|\s*''\)/);
  assert.match(mdBodySrc, /appliedOptionsRef\.current\.workspace\s*!==\s*nextOptions\.workspace/);
  assert.match(mdBodySrc, /renderer\.current\.reset\(\)/);

  const splitSrc = readFileSync(resolve(root, 'src/components/SplitSessionPane.tsx'), 'utf8');
  assert.match(splitSrc, /<MarkdownBody\s+text=\{turn\.text\}\s+workspace=\{workspace\}\s*\/>/);
  assert.match(splitSrc, /<MarkdownBody\s+text=\{liveReply\}\s+streaming\s+workspace=\{workspace\}\s*\/>/);
});

test('平衡括号扫描器支持 file://、行号范围、嵌套方括号、圆括号路径、含空格路径、可选标题与误插换行', async () => {
  const opened = [];
  setMarkdownContext({
    getWorkspace: () => '/Users/smt/Desktop/pilot',
    openFile: (path, line) => opened.push({ path, line })
  });

  const md = [
    '[`a.java:1178-1190`](file:///Users/smt/Desktop/pilot/src/a.java:1178-1190)',
    '[arr[0]](src/arr.ts:12:1-15:5)',
    '[login](src/app/(auth)/login.tsx:10)',
    '[spec](<My Docs/spec v2.md:8>)',
    '[space](My Docs/readme.md:4)',
    '[Wiki](https://en.wikipedia.org/wiki/Foo_(bar) "Wikipedia")',
    '[邮件](mailto:pilot@example.com "Contact")',
    '[锚点](#section-2)',
    '<https://example.com/auto>',
    '<mailto:auto@example.com>',
    '',
    '[`ContextCompactor.java:1178`]',
    '(/Users/smt/Desktop/pilot/pilot-core/ContextCompactor.java:1178)',
    '',
    '[普通标注]',
    '(这只是普通括号说明)'
  ].join('\n');

  const host = renderToHost(md, { workspace: '/Users/smt/Desktop/pilot' });
  const fileRefs = collectElements(host, (n) => n.tag === 'button' && n.classList.contains('file-ref'));
  assert.equal(fileRefs.length, 6, '应渲染 6 个工作区文件链接（含跨单个换行链接）');
  assert.equal(fileRefs[0].querySelector('.file-ref-name')?.textContent, 'a.java');
  assert.equal(fileRefs[0].querySelector('.file-ref-line')?.textContent, 'L1178');
  assert.equal(fileRefs[1].querySelector('.file-ref-name')?.textContent, 'arr[0]');
  assert.equal(fileRefs[2].title, 'src/app/(auth)/login.tsx:10');
  assert.equal(fileRefs[3].title, 'My Docs/spec v2.md:8');
  assert.equal(fileRefs[4].title, 'My Docs/readme.md:4');
  assert.equal(fileRefs[5].title, 'pilot-core/ContextCompactor.java:1178');

  for (const btn of fileRefs) await clickNode(btn);
  assert.deepEqual(opened, [
    { path: 'src/a.java', line: 1178 },
    { path: 'src/arr.ts', line: 12 },
    { path: 'src/app/(auth)/login.tsx', line: 10 },
    { path: 'My Docs/spec v2.md', line: 8 },
    { path: 'My Docs/readme.md', line: 4 },
    { path: 'pilot-core/ContextCompactor.java', line: 1178 }
  ]);

  const anchors = collectElements(host, (n) => n.tag === 'a');
  assert.equal(anchors.length, 5);
  assert.equal(anchors[0].getAttribute('href'), 'https://en.wikipedia.org/wiki/Foo_(bar)');
  assert.equal(anchors[0].getAttribute('title'), 'Wikipedia');
  assert.equal(anchors[1].getAttribute('href'), 'mailto:pilot@example.com');
  assert.equal(anchors[2].getAttribute('href'), '#section-2');
  assert.equal(anchors[3].getAttribute('href'), 'https://example.com/auto');
  assert.equal(anchors[4].getAttribute('href'), 'mailto:auto@example.com');

  // 普通括号说明不得被误拼成链接
  assert.ok(host.textContent.includes('[普通标注]'));
  assert.ok(host.textContent.includes('(这只是普通括号说明)'));
});

test('工作区外本地路径优雅降级为复制路径按钮，严守安全边界不调用 openFile 且拦截路径穿越与 XSS', async () => {
  const opened = [];
  const notices = [];
  const copied = [];
  const prevNavigator = globalThis.navigator;
  Object.defineProperty(globalThis, 'navigator', {
    value: { clipboard: { writeText: async (txt) => { copied.push(txt); } } },
    configurable: true
  });
  try {
    setMarkdownNotifier((msg) => notices.push(msg));
    setMarkdownContext({
      getWorkspace: () => '/Users/smt/Desktop/pilot',
      openFile: (path, line) => opened.push({ path, line })
    });

    const md = [
      '[`Other.java:42`](/Users/alice/other-repo/Other.java:42)',
      '[`Win.ts:8`](C:\\Users\\alice\\other\\Win.ts:8)',
      '[`FileUrl.py:3`](file:///home/alice/other/FileUrl.py:3)',
      '[越界](../secret.txt)',
      '[绝对越界](/Users/smt/Desktop/pilot/../secret.txt)',
      '[恶意](javascript:alert(1))',
      '[数据](data:text/html,<script>alert(1)</script>)'
    ].join(' ');

    const host = renderToHost(md, { workspace: '/Users/smt/Desktop/pilot' });
    const buttons = collectElements(host, (n) => n.tag === 'button' && n.classList.contains('file-ref'));
    assert.equal(buttons.length, 3, '仅 3 个合法工作区外绝对路径应降级为 is-external-path 按钮');
    for (const btn of buttons) {
      assert.equal(btn.classList.contains('is-external-path'), true);
      await clickNode(btn);
    }

    assert.equal(opened.length, 0, '工作区外路径绝不得触发 openFile 读取');
    assert.deepEqual(copied, [
      '/Users/alice/other-repo/Other.java:42',
      'C:/Users/alice/other/Win.ts:8',
      '/home/alice/other/FileUrl.py:3'
    ]);
    assert.deepEqual(notices, [
      '文件不在当前工作区内，已复制路径',
      '文件不在当前工作区内，已复制路径',
      '文件不在当前工作区内，已复制路径'
    ]);
    assert.equal(collectElements(host, (n) => n.tag === 'a').length, 0);
    assert.ok(host.textContent.includes('[越界](../secret.txt)'));
    assert.ok(host.textContent.includes('[恶意](javascript:alert(1))'));
  } finally {
    Object.defineProperty(globalThis, 'navigator', { value: prevNavigator, configurable: true });
  }
});

test('options.resolveLinkFile 优先于全局工作区解析，避免嵌套 Markdown 相对链接被劫持', async () => {
  const globalOpens = [];
  const previewOpens = [];
  setMarkdownContext({
    getWorkspace: () => '/Users/smt/Desktop/pilot',
    openFile: (path, line) => globalOpens.push({ path, line })
  });

  const host = renderToHost('[子文档](./sub.md:19) 与 [总览](../README.md#L5)', {
    workspace: '/Users/smt/Desktop/pilot',
    resolveLinkFile: (raw) => resolveMarkdownRelativePath('docs/guide/index.md', raw),
    openFile: (path, line) => previewOpens.push({ path, line })
  });

  const anchors = collectElements(host, (n) => n.tag === 'a');
  assert.equal(anchors.length, 2);
  assert.equal(anchors[0].getAttribute('data-md-file'), 'docs/guide/sub.md');
  assert.equal(anchors[1].getAttribute('data-md-file'), 'docs/README.md');
  for (const a of anchors) await clickNode(a);
  assert.equal(globalOpens.length, 0);
  assert.deepEqual(previewOpens, [
    { path: 'docs/guide/sub.md', line: 19 },
    { path: 'docs/README.md', line: 5 }
  ]);
});

test('高频 LLM Markdown 语法：中文加粗、反引号含星号、粗斜体、词边界下划线、转义、多反引号、嵌套斜体删除线、通配符守卫', () => {
  const md = [
    '中文**「重要」**中文，以及**（说明）**与 **匹配 `*.java` 文件**。',
    '***粗斜体***、_斜体_、__粗体__、保留 foo_bar_baz 与 MAX_RETRY_COUNT。',
    '转义：\\*不是斜体\\* \\`不是代码\\` \\[不是链接\\](https://a.com) \\$100。',
    '多反引号：``a ` b`` 与 `` `inner` ``。',
    '递归嵌套：*`code`*、~~**bold**~~、*[link](https://example.com)*。',
    '通配符不误判：src/*.ts 和 lib/*.ts，*.ts 和 *.js，2 * 3 + 4 * 5。'
  ].join('\n\n');

  const host = renderToHost(md);
  const strongs = collectElements(host, (n) => n.tag === 'strong');
  assert.deepEqual(
    strongs.map((n) => n.textContent),
    ['「重要」', '（说明）', '匹配 *.java 文件', '粗斜体', '粗体', 'bold']
  );
  // 确认 `*.java` 在 strong 内是真正的 <code> 元素
  assert.equal(strongs[2].querySelector('code')?.textContent, '*.java');
  // 确认 ***粗斜体*** 是 strong > em
  assert.equal(strongs[3].querySelector('em')?.textContent, '粗斜体');

  const ems = collectElements(host, (n) => n.tag === 'em');
  assert.deepEqual(ems.map((n) => n.textContent), ['粗斜体', '斜体', 'code', 'link']);
  assert.equal(ems[2].querySelector('code')?.textContent, 'code');
  assert.equal(ems[3].querySelector('a')?.getAttribute('href'), 'https://example.com');

  const dels = collectElements(host, (n) => n.tag === 'del');
  assert.equal(dels.length, 1);
  assert.equal(dels[0].querySelector('strong')?.textContent, 'bold');

  const codes = collectElements(host, (n) => n.tag === 'code');
  assert.deepEqual(codes.map((n) => n.textContent), ['*.java', 'a ` b', '`inner`', 'code']);

  assert.ok(host.textContent.includes('foo_bar_baz'));
  assert.ok(host.textContent.includes('MAX_RETRY_COUNT'));
  assert.ok(host.textContent.includes('*不是斜体*'));
  assert.ok(host.textContent.includes('`不是代码`'));
  assert.ok(host.textContent.includes('[不是链接](https://a.com)'));
  assert.ok(host.textContent.includes('$100'));
  assert.ok(host.textContent.includes('src/*.ts 和 lib/*.ts'));
});

test('表格反引号内管道符、代码围栏 meta 语法、嵌套缩进列表与收紧后的行内数学启发式', () => {
  const md = [
    '| 表达式 | 说明 |',
    '| --- | --- |',
    '| `a | b` | 联合类型 |',
    '| `` x | `y` `` | 多反引号 |',
    '',
    '```ts{1,3}',
    'const n = 1;',
    '```',
    '',
    '- 顶层一',
    '  - 二级甲',
    '    - 三级子项',
    '  1. 二级有序',
    '- 顶层二',
    '',
    '环境变量 $HOME/foo_bar and $PATH 以及 $USER_NAME and $HOME 与价格 $100 and $200。',
    '',
    '合法公式 $x^2$、$\\alpha + \\beta$、设 $a_i + b_i = c_i$，混合 $HOME and $y^2$。'
  ].join('\n');

  const host = renderToHost(md);

  // 1. 表格不误拆列
  const rows = collectElements(host, (n) => n.tag === 'tbody')[0].children;
  assert.equal(rows.length, 2);
  assert.deepEqual(rows[0].children.map((td) => td.textContent), ['a | b', '联合类型']);
  assert.deepEqual(rows[1].children.map((td) => td.textContent), ['x | `y`', '多反引号']);

  // 2. ```ts{1,3} 正常解析为 ts 代码块
  const fig = collectElements(host, (n) => n.tag === 'figure' && n.classList.contains('md-code'))[0];
  assert.ok(fig);
  assert.equal(fig.dataset.codeLang, 'ts');
  assert.ok(fig.textContent.includes('const n = 1;'));

  // 3. 嵌套列表正确嵌套为 ul > li > ul > li > ul 与 ul > li > ol
  const topUl = collectElements(host, (n) => n.tag === 'ul')[0];
  assert.equal(topUl.children.length, 2, '顶层列表应有 2 项');
  const firstLi = topUl.children[0];
  const nestedUl = firstLi.children.find((n) => n.tag === 'ul');
  const nestedOl = firstLi.children.find((n) => n.tag === 'ol');
  assert.ok(nestedUl, '2 空格子列表应嵌套为子 <ul>');
  assert.ok(nestedOl, '2 空格有序子列表应嵌套为子 <ol>');
  assert.ok(nestedUl.children[0].children.find((n) => n.tag === 'ul'), '4 空格子列表应继续嵌套');

  // 4. 数学启发式：环境变量与价格不误吞，合法公式全部保留
  const maths = collectElements(host, (n) => n.tag === 'span' && n.classList.contains('md-math'));
  assert.equal(maths.length, 4, '应仅有 4 个合法行内公式 ($x^2$, \\alpha+\\beta, a_i+b_i=c_i, y^2)');
  assert.ok(host.textContent.includes('$HOME/foo_bar and $PATH'));
  assert.ok(host.textContent.includes('$USER_NAME and $HOME'));
  assert.ok(host.textContent.includes('$100 and $200'));
});

test('markdown-prose.css 具备防溢出省略号约束且 100% 使用语义 Token（零硬编码颜色与渐变）', () => {
  const css = readFileSync(resolve(root, 'src/components/thread/markdown-prose.css'), 'utf8');
  const clean = css.replace(/\/\*[\s\S]*?\*\//g, '');
  assert.match(clean, /\.file-ref\s*\{[^}]*max-width:\s*100%/s);
  assert.match(clean, /\.file-ref\s*\{[^}]*overflow:\s*hidden/s);
  assert.match(clean, /\.file-ref-name[\s\S]*?text-overflow:\s*ellipsis/);
  assert.match(clean, /\.file-ref\.is-external-path/);
  assert.equal(/(#[0-9a-f]{3,8}\b|rgba?\s*\(|hsla?\s*\()/i.test(clean), false, '禁止硬编码颜色值');
  assert.equal(/(linear|radial|conic)-gradient\s*\(/i.test(clean), false, '禁止硬编码渐变');
});
