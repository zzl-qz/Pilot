import { once } from 'node:events';
import assert from 'node:assert/strict';
import { createServer } from 'vite';
import { chromium } from 'playwright-core';
import { browserOptions } from './browser-options.mjs';
import { mkdtemp, writeFile } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { fileURLToPath } from 'node:url';

const root = process.env.PILOT_MIGRATION_BASELINE_ROOT || fileURLToPath(new URL('..', import.meta.url));
const output = await mkdtemp(join(tmpdir(), 'pilot-markdown-'));
const fixture = `<html lang="zh-CN" data-theme="light"><meta charset="utf-8"><link rel="stylesheet" href="/src/components/thread/markdown-prose.css"><div id="target" class="bubble-md"></div><div id="stream" class="bubble-md"></div><div id="react-root" style="width:390px;max-width:390px;overflow:hidden"></div><script type="module">
import React from 'react';
import {createRoot} from 'react-dom/client';
import {renderMarkdown,markdownBlockRecords,setMarkdownContext,setMarkdownNotifier} from '/src/lib/content/markdown-render.js';
import {createBlockStreamRenderer} from '/src/lib/content/markdown-stream.js';
import {MarkdownBody} from '/src/components/MarkdownBody.tsx';
import {useStore} from '/src/store.ts';
window.opens=[];window.notices=[];window.copies=[];window.copyFails=false;
Object.defineProperty(navigator,'clipboard',{value:{writeText:async text=>{if(window.copyFails)throw Error('denied');window.copies.push(text);}},configurable:true});document.execCommand=()=>false;
setMarkdownNotifier(text=>notices.push(text));setMarkdownContext({getWorkspace:()=>'/workspace/pilot',openFile:(path,line)=>opens.push({path,line})});
window.render=text=>document.getElementById('target').replaceChildren(renderMarkdown(text));
window.stream=createBlockStreamRenderer(document.getElementById('stream'),{parse:markdownBlockRecords});
const reactRoot=createRoot(document.getElementById('react-root'));
window.mountMarkdownBody=(props)=>reactRoot.render(React.createElement(MarkdownBody,props));
window.setStoreWorkspace=(ws)=>useStore.setState({workspace:ws});
window.ready=true;
</script></html>`;
const server = await createServer({ root, server: { host: '127.0.0.1', port: 0, hmr: false, proxy: {} }, plugins: [{ name: 'markdown-fixture', configureServer(server) {
  server.middlewares.use('/__markdown', async (_request, response) => { response.setHeader('Content-Type', 'text/html;charset=utf-8'); response.end(await server.transformIndexHtml('/__markdown', fixture)); });
} }] });
let browser, desktop;
async function run(page, name, url) {
  const errors = []; page.on('pageerror', error => errors.push(error.message));
  await page.route('**/vendor/**', route => route.fulfill({ status: 404, body: '' }));
  await page.goto(url); await page.waitForFunction(() => window.ready);
  await page.evaluate(() => render('# 标题\n\n**粗体** *斜体* ~~删除~~ `代码`\n\n> [!NOTE]\n> 提示\n\n3. 第三项\n4. 第四项\n\n- [x] 完成\n\n| 列一 | 列二 |\n| --- | ---: |\n| 中文 | 12 |'));
  assert.equal(await page.locator('h1').innerText(), '标题');
  assert.equal(await page.locator('ol').getAttribute('start'), '3');
  assert.equal(await page.locator('ol li').count(), 2);
  assert.equal(await page.locator('input[type=checkbox]').isChecked(), true);
  assert.equal(await page.locator('input[type=checkbox]').isDisabled(), true);
  assert.equal(await page.locator('tbody td').last().innerText(), '12');
  assert.equal(await page.locator('.md-callout-label').innerText(), '说明');
  await page.evaluate(() => render('| 项 | 公式 | 结果 |\n| --- | --- | --- |\n| 暗色纯中性 | `\\|B - R\\| <= 4` | 通过 |'));
  assert.deepEqual(await page.locator('tbody td').allInnerTexts(), ['暗色纯中性', '|B - R| <= 4', '通过']);
  await page.evaluate(() => render('[源文件](/workspace/pilot/src/a.ts:12) [外部](https://example.invalid/) [拒绝](javascript:alert(1))'));
  await page.locator('.file-ref').click();
  assert.deepEqual(await page.evaluate(() => opens), [{ path: 'src/a.ts', line: 12 }]);
  assert.equal(await page.locator('a').count(), 1);
  assert.match(await page.locator('a').getAttribute('rel'), /noopener/);
  await page.evaluate(() => {
    window.opens = [];
    render('[docs/pilot-overview-interactive.html](docs/pilot-overview-interactive.html) [SourceEnvironment.java](pilot-core/src/main/java/com/pilot/core/env/SourceEnvironment.java:285) [vite.config.js](./pilot-web/frontend/vite.config.js:24) [越界](../secret.txt) [坏协议](javascript:alert(1))');
  });
  assert.equal(await page.locator('.file-ref').count(), 3);
  for (let i = 0; i < 3; i += 1) await page.locator('.file-ref').nth(i).click();
  assert.deepEqual(await page.evaluate(() => opens), [
    { path: 'docs/pilot-overview-interactive.html', line: null },
    { path: 'pilot-core/src/main/java/com/pilot/core/env/SourceEnvironment.java', line: 285 },
    { path: 'pilot-web/frontend/vite.config.js', line: 24 }
  ]);
  assert.equal(await page.locator('a').count(), 0);
  // 验证截图精确链接、工作区外本地路径降级复制、高频 LLM Markdown 语法与冷启动 workspace 延迟补齐重渲染
  await page.evaluate(() => {
    window.opens = [];
    window.copies = [];
    window.notices = [];
    window.copyFails = false;
    render([
      '定位 [`ContextCompactor.java:1178`](/workspace/pilot/pilot-core/src/main/java/com/pilot/core/session/ContextCompactor.java:1178) 与 [`Other.java:42`](/Users/other/repo/Other.java:42)',
      '',
      '中文**「重要」**中文、**匹配 `*.java` 文件**、src/*.ts 和 lib/*.ts、$HOME/foo_bar and $PATH',
      '',
      '| 表达式 | 值 |',
      '| --- | --- |',
      '| `a | b` | 联合 |',
      '',
      '- 顶层',
      '  - 子项'
    ].join('\n'));
  });
  assert.equal(await page.locator('#target .file-ref').count(), 2);
  assert.equal(await page.locator('#target .file-ref.is-external-path').count(), 1);
  await page.locator('#target .file-ref').first().click();
  assert.deepEqual(await page.evaluate(() => opens), [{ path: 'pilot-core/src/main/java/com/pilot/core/session/ContextCompactor.java', line: 1178 }]);
  await page.locator('#target .file-ref.is-external-path').click();
  await page.waitForFunction(() => notices.includes('文件不在当前工作区内，已复制路径'));
  assert.deepEqual(await page.evaluate(() => copies), ['/Users/other/repo/Other.java:42']);
  assert.equal(await page.locator('#target strong').count(), 2);
  assert.equal(await page.locator('#target em').count(), 0);
  assert.equal(await page.locator('#target .md-math').count(), 0);
  assert.deepEqual(await page.locator('#target tbody td').allInnerTexts(), ['a | b', '联合']);
  assert.equal(await page.locator('#target ul ul li').count(), 1);
  // 验证冷启动 MarkdownBody 先以空 workspace 挂载，随后 snapshot 补齐 workspace 后自动升级为工作区文件链接且在 390px 容器内不溢出
  await page.evaluate(() => {
    window.opens = [];
    setStoreWorkspace('');
    mountMarkdownBody({ text: '检查 [`ContextCompactorWithVeryLongFileNameForNarrowPaneCheck.java:1178`](/workspace/pilot/pilot-core/src/main/java/com/pilot/core/session/ContextCompactorWithVeryLongFileNameForNarrowPaneCheck.java:1178)' });
  });
  await page.locator('#react-root .file-ref.is-external-path').waitFor();
  await page.evaluate(() => setStoreWorkspace('/workspace/pilot'));
  await page.waitForFunction(() => {
    const btn = document.querySelector('#react-root .file-ref');
    return Boolean(btn && !btn.classList.contains('is-external-path'));
  });
  const overflowCheck = await page.evaluate(() => {
    const host = document.getElementById('react-root');
    const btn = host.querySelector('.file-ref');
    return btn.getBoundingClientRect().width <= host.getBoundingClientRect().width + 1;
  });
  assert.equal(overflowCheck, true, '390px 窄容器内长文件名 .file-ref 不得撑破容器');
  await page.locator('#react-root .file-ref').click();
  assert.deepEqual(await page.evaluate(() => opens), [{ path: 'pilot-core/src/main/java/com/pilot/core/session/ContextCompactorWithVeryLongFileNameForNarrowPaneCheck.java', line: 1178 }]);
  await page.evaluate(() => { window.copies = []; render('```js\nconst text = "中文";\n```'); });
  await page.getByRole('button', { name: '复制代码', exact: true }).click();
  assert.deepEqual(await page.evaluate(() => copies), ['const text = "中文";']);
  await page.evaluate(() => { copyFails = true; render('```js\ncopy failure\n```'); });
  await page.getByRole('button', { name: '复制代码', exact: true }).click();
  await page.waitForFunction(() => notices.includes('复制失败'));
  await page.evaluate(() => render('```svg\n<svg xmlns="http://www.w3.org/2000/svg"><script>bad()</script><foreignObject>bad</foreignObject><rect onclick="bad()" width="10" height="10"/></svg>\n```'));
  assert.equal(await page.locator('.md-preview script,.md-preview foreignObject,.md-preview [onclick]').count(), 0);
  assert.equal(await page.locator('.md-preview svg rect').count(), 1);
  await page.evaluate(() => render('```svg\n<svg onload="bad()" viewBox="0 0 10 10"><defs><linearGradient id="paint"><stop offset="0" stop-color="red"/></linearGradient></defs><rect width="10" height="10" fill="url(#paint)"/></svg>\n```'));
  assert.equal(await page.locator('.md-preview svg').getAttribute('onload'), null);
  assert.equal(await page.locator('.md-preview svg rect').getAttribute('fill'), 'url(#paint)');
  assert.equal(await page.locator('.md-preview svg linearGradient').count(), 1);
  await page.evaluate(() => render('```svg\n<svg><style>body{position:fixed;inset:0}</style><rect width="10" height="10"/></svg>\n```'));
  assert.equal(await page.locator('.md-preview svg style').count(), 0);
  assert.equal(await page.locator('.md-preview svg rect').count(), 1);
  await page.evaluate(() => render('```svg\n<svg><rect></svg>\n```'));
  assert.equal(await page.locator('.md-preview svg').count(), 0);
  assert.equal(await page.locator('#target pre').isVisible(), true);
  await page.evaluate(() => render('```html\n<html><body><script>parent.__escaped = true</script>预览</body></html>\n```'));
  assert.equal(await page.locator('iframe').getAttribute('sandbox'), 'allow-scripts');
  assert.equal(await page.locator('iframe').getAttribute('referrerpolicy'), 'no-referrer');
  assert.equal(await page.evaluate(() => window.__escaped), undefined);
  await page.getByRole('button', { name: '源码', exact: true }).click();
  assert.equal(await page.locator('#target pre').isVisible(), true);
  await page.evaluate(() => { window.mermaid = { initialize() {}, async render() { return { svg: '<svg><text>图表成功</text></svg>' }; } }; window.katex = { render(text, host) { host.textContent = '公式成功:' + text; } }; render('```mermaid\ngraph TD; A-->B\n```\n\n$$\nx^2\n$$'); });
  await page.getByText('图表成功', { exact: true }).waitFor();
  await page.getByText('公式成功:x^2', { exact: true }).waitFor();
  await page.evaluate(() => { delete window.mermaid; delete window.katex; render('```mermaid\ngraph TD; fail\n```\n\n$$\nfallback^2\n$$'); });
  await page.waitForFunction(() => document.querySelector('#target pre')?.hidden === false && document.querySelector('.md-math')?.textContent === 'fallback^2');
  await page.evaluate(() => render('```ts title="a"\nconst x = 1\n```\n\n| A | B |\n| --- | --- |\n' + Array.from({length: 205}, (_, i) => `| ${i} | x |`).join('\n')));
  assert.equal(await page.locator('#target figure pre').innerText(), 'const x = 1');
  assert.match(await page.locator('.md-table-truncated').innerText(), /200 行/);
  assert.equal(await page.evaluate(() => { const start = performance.now(); render('$' + '\\'.repeat(60) + '未闭合'); return performance.now() - start; }) < 100, true);
  await page.evaluate(() => render('> '.repeat(5000) + '深层引用'));
  assert.equal(await page.locator('#target').count(), 1);
  await page.evaluate(() => { stream.update('# 稳定标题\n\n增长的内容'); window.stableNode = document.querySelector('#stream h1'); stream.update('# 稳定标题\n\n增长的内容，第二段'); });
  assert.equal(await page.evaluate(() => stableNode === document.querySelector('#stream h1')), true);
  await page.evaluate(() => {
    stream.reset();
    stream.update('1. **建立');
    stream.update('1. **建立\n\n1. **建立真实任务质量');
    stream.update('1. **建立\n\n1. **建立真实任务质量\n\n1. **建立真实任务质量基线');
  });
  assert.equal(await page.locator('#stream ol').count(), 1, '流式列表必须持续复用同一个有序列表');
  assert.equal(await page.locator('#stream ol li').count(), 3, '追加列表项不能把旧尾块留成另一个 1.');
  assert.equal(await page.locator('#stream ol li').nth(2).innerText(), '**建立真实任务质量基线');
  await page.evaluate(() => {
    stream.reset();
    const text = '1. ALPHA\n2. BRAVO\n3. CHARLIE\n4. DELTA';
    for (let index = 1; index <= text.length; index += 1) stream.update(text.slice(0, index));
  });
  assert.equal(await page.locator('#stream ol').count(), 1, '逐字增长的真实编号列表不能拆成多个 ol');
  assert.equal(await page.locator('#stream ol li').count(), 4, '逐字增长的编号列表必须恰好保留四项');
  assert.equal(await page.locator('#stream ol').innerText(), 'ALPHA\nBRAVO\nCHARLIE\nDELTA');
  await page.evaluate(() => {
    stream.reset();
    const text = '前言\n\n## 一句话：这套东西防的是“张冠李戴”\n\n---\n\n## 一句话：这套东西防的是“张冠李戴”\n\n结尾段落';
    for (let index = 1; index <= text.length; index += 1) stream.update(text.slice(0, index));
  });
  assert.equal(await page.locator('#stream h2').count(), 2, '逐字增长的标题不能残留半截 h2 或重复整块');
  assert.equal(await page.locator('#stream h2').first().innerText(), '一句话：这套东西防的是“张冠李戴”');
  assert.equal(await page.locator('#stream hr').count(), 1, '分隔线逐字出现时不能重复');
  assert.equal(await page.evaluate(() => stream.repairs), 0, '正常流式不该触发兜底重建');
  await page.evaluate(() => stream.update('# 稳定标题'));
  assert.equal(await page.locator('#stream p').count(), 0);
  await page.evaluate(() => stream.reset());
  assert.equal(await page.locator('#stream > *').count(), 0);
  assert.deepEqual(errors, []);
  await page.screenshot({ path: join(output, `${name}.png`) });
  console.log(`${name}: PASS Markdown grammar, links, copy/failure, SVG sanitizing, sandboxed HTML, math/diagram/fallback, streaming list, node reuse/reset`);
}
try {
  const listening = once(server.httpServer, 'listening');
  server.httpServer.listen(0, '127.0.0.1');
  await listening;
  const url = `http://127.0.0.1:${server.httpServer.address().port}/__markdown`;
  browser = await chromium.launch(browserOptions({ headless: true })); await run(await browser.newPage(), 'chromium', url); await browser.close(); browser = null;
  console.log('Screenshots:', output);
} finally { await browser?.close(); await server.close(); }
