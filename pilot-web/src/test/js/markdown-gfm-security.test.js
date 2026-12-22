import test from 'node:test';
import assert from 'node:assert/strict';

import { loadMarkdownModules } from '../../../frontend/scripts/markdown-test-dom.mjs';
import {
  resolveMarkdownRelativePath,
  sanitizeHref,
  sanitizeImageSrc
} from '../../../frontend/src/lib/content/gfm-html.js';

const { FakeNode } = await loadMarkdownModules();
const { renderMarkdown } = await import('../../../frontend/src/lib/content/markdown-render.js');

function collectElements(root, predicate = () => true, out = []) {
  for (const child of root.childNodes || []) {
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

test('resolveMarkdownRelativePath 正常归一化相对路径并拦截越界与危险协议', () => {
  assert.equal(resolveMarkdownRelativePath('README.md', 'docs-public/images/pilot-icon.png'), 'docs-public/images/pilot-icon.png');
  assert.equal(resolveMarkdownRelativePath('README.md', './docs-public/images/pilot-icon.png?raw=1#top'), 'docs-public/images/pilot-icon.png');
  assert.equal(resolveMarkdownRelativePath('docs/guide/intro.md', '../images/diagram.png'), 'docs/images/diagram.png');
  assert.equal(resolveMarkdownRelativePath('docs\\guide\\intro.md', '..\\images\\win.png'), 'docs/images/win.png');

  assert.equal(resolveMarkdownRelativePath('README.md', '../secret.png'), null);
  assert.equal(resolveMarkdownRelativePath('docs/guide.md', '../../etc/passwd'), null);
  assert.equal(resolveMarkdownRelativePath('README.md', '/etc/passwd'), null);
  assert.equal(resolveMarkdownRelativePath('README.md', 'C:\\Windows\\System32\\cmd.exe'), null);
  assert.equal(resolveMarkdownRelativePath('README.md', 'file:///etc/passwd'), null);
  assert.equal(resolveMarkdownRelativePath('README.md', 'javascript:alert(1)'), null);
  assert.equal(resolveMarkdownRelativePath('README.md', 'data:text/html,<h1>x</h1>'), null);
});

test('GFM HTML 安全白名单正确渲染 README 结构并解析相对路径图片', () => {
  const basePath = 'docs/README.md';
  const resolveImageUrl = (raw) => {
    const resolved = resolveMarkdownRelativePath(basePath, raw);
    return resolved ? `/api/sessions/s1/file/raw?path=${encodeURIComponent(resolved)}` : null;
  };
  const resolveLinkFile = (raw) => resolveMarkdownRelativePath(basePath, raw);

  const readmeSample = [
    '<div align="center">',
    '',
    '<img src="../docs-public/images/pilot-icon.png" alt="Pilot" width="88" height="88" />',
    '',
    '<h1>Pilot</h1>',
    '',
    '<p><strong>Engineering Agent</strong> · <kbd>Cmd+K</kbd> · <sup>v5</sup></p>',
    '',
    '<p>',
    '  <a href="LICENSE"><img src="https://img.shields.io/badge/license-MIT-blue.svg" alt="License" /></a>',
    '  <a href="https://example.com/docs" title="Docs"><img src="../docs-public/images/badge.png" alt="Docs" /></a>',
    '</p>',
    '',
    '</div>',
    '',
    '<p align="center">',
    '  <img src="../docs-public/images/explorer.png" alt="Explorer" width="49%" />',
    '  <img src="../docs-public/images/preview.png" alt="Preview" width="49%" />',
    '</p>',
    '',
    '![diagram](../docs-public/images/arch.png)',
    '',
    '<details open>',
    '<summary>架构细节</summary>',
    '',
    '- 支持 **Markdown** 嵌套与 <em>内联 HTML</em>',
    '',
    '</details>',
    '',
    '<table><thead><tr><th align="center">阶段</th><th align="right">耗时</th></tr></thead><tbody><tr><td align="left">Build</td><td align="right">1.2s</td></tr></tbody></table>'
  ].join('\n');

  const host = renderToHost(readmeSample, { resolveImageUrl, resolveLinkFile, openFile: () => {} });
  const text = host.textContent;
  assert.ok(!text.includes('<div'), '不应将 <div 转义成裸文本');
  assert.ok(!text.includes('<img'), '不应将 <img 转义成裸文本');
  assert.ok(!text.includes('<h1>'), '不应将 <h1> 转义成裸文本');
  assert.ok(!text.includes('<strong>'), '不应将 <strong> 转义成裸文本');
  assert.ok(text.includes('Pilot'));
  assert.ok(text.includes('Engineering Agent'));
  assert.ok(text.includes('架构细节'));

  const centerDivs = collectElements(host, (n) => n.tag === 'div' && n.classList.contains('md-align-center'));
  assert.ok(centerDivs.length >= 1, '应生成带 md-align-center 的 div 容器');

  const imgs = collectElements(host, (n) => n.tag === 'img');
  assert.equal(imgs.length, 6, '5 张 HTML 图片 + 1 张 Markdown 图片均应渲染');
  assert.equal(
    imgs[0].getAttribute('src'),
    '/api/sessions/s1/file/raw?path=docs-public%2Fimages%2Fpilot-icon.png'
  );
  assert.equal(imgs[0].getAttribute('width'), '88');
  assert.equal(imgs[0].getAttribute('height'), '88');
  assert.equal(imgs[1].getAttribute('src'), 'https://img.shields.io/badge/license-MIT-blue.svg');
  assert.equal(imgs[3].style.width, '49%');
  assert.equal(
    imgs[5].getAttribute('src'),
    '/api/sessions/s1/file/raw?path=docs-public%2Fimages%2Farch.png'
  );

  const links = collectElements(host, (n) => n.tag === 'a');
  assert.equal(links.length, 2);
  assert.equal(links[0].getAttribute('data-md-file'), 'docs/LICENSE');
  assert.equal(links[1].getAttribute('target'), '_blank');
  assert.equal(links[1].getAttribute('rel'), 'noopener noreferrer');

  const details = collectElements(host, (n) => n.tag === 'details');
  assert.equal(details.length, 1);
  assert.ok('open' in details[0].attrs);
  const strongInDetails = collectElements(details[0], (n) => n.tag === 'strong');
  assert.equal(strongInDetails.length, 1);
  assert.equal(strongInDetails[0].textContent, 'Markdown');

  const thCenter = collectElements(host, (n) => n.tag === 'th' && n.classList.contains('md-align-center'));
  const tdRight = collectElements(host, (n) => n.tag === 'td' && n.classList.contains('md-align-right'));
  assert.equal(thCenter.length, 1);
  assert.equal(tdRight.length, 1);
});

test('单行嵌套块级与内联 GFM HTML 解析一致', () => {
  const oneLine = '<div align="center"><img src="docs-public/images/pilot-icon.png" width="88"><h1>Pilot</h1><p><a href="LICENSE"><img src="https://img.shields.io/badge/a-b-c.svg"></a></p></div>';
  const host = renderToHost(oneLine, {
    resolveImageUrl: (raw) => {
      const resolved = resolveMarkdownRelativePath('README.md', raw);
      return resolved ? `/raw?p=${resolved}` : null;
    }
  });
  assert.equal(collectElements(host, (n) => n.tag === 'div' && n.classList.contains('md-align-center')).length, 1);
  assert.equal(collectElements(host, (n) => n.tag === 'h1')[0]?.textContent, 'Pilot');
  assert.equal(collectElements(host, (n) => n.tag === 'img').length, 2);
  assert.equal(collectElements(host, (n) => n.tag === 'img')[0].getAttribute('src'), '/raw?p=docs-public/images/pilot-icon.png');
  assert.equal(collectElements(host, (n) => n.tag === 'a').length, 1);
});

test('严格防 XSS：剥离危险标签、事件属性、style 及恶意 URL 协议', () => {
  const xssVectors = [
    '<script>window.__xss=1</script>',
    '<ScRiPt src="https://evil.test/x.js"></ScRiPt>正文',
    '前置 <iframe src="https://evil.test"></iframe> 后置',
    '<svg onload="alert(1)"><circle/></svg>',
    '<svg/onload=alert(1)>',
    '文本中 <svg onload="window.__xss=2"></svg> 结束',
    '<style>body{background:red}</style>',
    '<object data="evil.swf"></object>',
    '<embed src="evil.swf">',
    '<form action="https://evil.test"><input type="password" value="secret"></form>',
    '<div align="center" onclick="alert(1)" style="position:fixed;inset:0">safe</div>',
    '<div align="center;evil">bad-align</div>',
    '<img src="docs-public/images/pilot-icon.png" onerror="alert(1)" ONLOAD = "xss()" style="width:999px" />',
    '<img/src="docs-public/images/pilot-icon.png"/onerror="alert(1)">',
    '<img src="javascript:alert(1)" alt="bad" />',
    '<img src="java&#x09;script:alert(1)" alt="bad2" />',
    '<img src="data:image/svg+xml;base64,PHN2Zz4=" alt="svgdata" />',
    '<img src="../../etc/passwd" alt="escape" />',
    '<a href="javascript:alert(1)" onclick="bad()">click</a>',
    '<a href="  &#106;&#97;vascript:alert(1)">encoded</a>',
    '<a href="vbscript:msgbox(1)">vb</a>',
    '<a href="data:text/html,<script>alert(1)</script>">datahtml</a>',
    '[md-js](javascript:alert(1))',
    '![md-escape](../../../secret.png)'
  ].join('\n\n');

  const resolveImageUrl = (raw) => {
    const resolved = resolveMarkdownRelativePath('README.md', raw);
    return resolved ? `/api/raw/${resolved}` : null;
  };
  const host = renderToHost(xssVectors, { resolveImageUrl });

  const bannedTags = new Set(['script', 'iframe', 'svg', 'style', 'object', 'embed', 'form', 'input']);
  const foundBanned = collectElements(host, (n) => bannedTags.has(n.tag));
  assert.equal(foundBanned.length, 0, `不得存在危险元素，实际发现: ${foundBanned.map((n) => n.tag).join(',')}`);

  assert.ok(!host.textContent.includes('window.__xss'), '不得泄露 <script> 体内脚本');
  assert.ok(!host.textContent.includes('background:red'), '不得泄露 <style> 内容');
  assert.ok(host.textContent.includes('正文'));
  assert.ok(host.textContent.includes('后置'));
  assert.ok(host.textContent.includes('safe'));

  const allNodes = collectElements(host);
  for (const el of allNodes) {
    for (const attr of Object.keys(el.attrs || {})) {
      assert.ok(!attr.toLowerCase().startsWith('on'), `禁止残留事件属性 ${attr} 于 <${el.tag}>`);
      assert.notEqual(attr.toLowerCase(), 'style', `禁止残留 style 属性于 <${el.tag}>`);
    }
  }

  const badAlignDivs = collectElements(host, (n) => n.tag === 'div' && n.textContent.trim() === 'bad-align');
  assert.equal(badAlignDivs.length, 1);
  assert.ok(!badAlignDivs[0].className.includes('evil'), '恶意 align 不得生成 class');

  const imgs = collectElements(host, (n) => n.tag === 'img');
  assert.equal(imgs.length, 2, '仅有 2 张合法相对路径图片允许保留，恶意/越界图片应被拦截');
  for (const img of imgs) {
    assert.ok(img.getAttribute('src').startsWith('/api/raw/docs-public/'));
  }

  const links = collectElements(host, (n) => n.tag === 'a');
  assert.equal(links.length, 0, '所有危险 href 的 <a> 均应被剥离');

  assert.equal(sanitizeHref('JaVaScRiPt:alert(1)'), null);
  assert.equal(sanitizeHref('java&#x0a;script:alert(1)'), null);
  assert.equal(sanitizeImageSrc('data:text/html,<script>1</script>'), null);
  assert.equal(sanitizeImageSrc('data:image/png;base64,iVBORw0KGgo='), 'data:image/png;base64,iVBORw0KGgo=');
});

test('反引号行内代码中的 HTML 保持代码字面转义展示', () => {
  const host = renderToHost('使用 `<script>alert(1)</script>` 示例。');
  const codes = collectElements(host, (n) => n.tag === 'code');
  assert.equal(codes.length, 1);
  assert.equal(codes[0].textContent, '<script>alert(1)</script>');
  assert.equal(collectElements(host, (n) => n.tag === 'script').length, 0);
});

test('预览模式 resolveLinkFile 优先于全局工作区解析，并透传行号且拦截恶意链接', () => {
  const opened = [];
  const basePath = 'docs/guide/intro.md';
  const resolveLinkFile = (raw) => resolveMarkdownRelativePath(basePath, raw);
  const openFile = (resolved, line) => opened.push({ resolved, line });
  const md = [
    '[下一节](./next.md)',
    '[架构](../arch.md#L25)',
    '[实现](../src/App.ts:42-50)',
    '[邮件](mailto:dev@example.com)',
    '[章节](#overview)',
    '[越界](../../../secret.txt)',
    '[恶意](javascript:alert(1))'
  ].join(' ');
  const host = renderToHost(md, { workspace: '/Users/smt/Desktop/pilot', resolveLinkFile, openFile });
  const anchors = collectElements(host, (n) => n.tag === 'a');
  assert.equal(anchors.length, 5, '应仅渲染 3 个合法文档内相对链接 + mailto + #anchor');
  assert.equal(anchors[0].getAttribute('data-md-file'), 'docs/guide/next.md');
  assert.equal(anchors[1].getAttribute('data-md-file'), 'docs/arch.md');
  assert.equal(anchors[1].getAttribute('data-md-line'), '25');
  assert.equal(anchors[2].getAttribute('data-md-file'), 'docs/src/App.ts');
  assert.equal(anchors[2].getAttribute('data-md-line'), '42');
  assert.equal(anchors[3].getAttribute('href'), 'mailto:dev@example.com');
  assert.equal(anchors[4].getAttribute('href'), '#overview');

  for (let i = 0; i < 3; i += 1) {
    for (const handler of anchors[i].listeners.click || []) {
      handler({ preventDefault() {} });
    }
  }
  assert.deepEqual(opened, [
    { resolved: 'docs/guide/next.md', line: null },
    { resolved: 'docs/arch.md', line: 25 },
    { resolved: 'docs/src/App.ts', line: 42 }
  ]);
  assert.equal(collectElements(host, (n) => n.tag === 'button').length, 0, '越界路径不得降级为按钮');
});
