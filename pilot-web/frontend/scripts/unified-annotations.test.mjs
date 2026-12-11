import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { register } from 'node:module';
import { dirname, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import React from 'react';
import { renderToStaticMarkup } from 'react-dom/server';

const root = resolve(dirname(fileURLToPath(import.meta.url)), '..');

if (typeof globalThis.window === 'undefined') {
  const storage = new Map();
  const mockStorage = {
    getItem: (k) => (storage.has(k) ? storage.get(k) : null),
    setItem: (k, v) => storage.set(k, String(v)),
    removeItem: (k) => storage.delete(k),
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
  globalThis.requestAnimationFrame ??= (fn) => { fn(0); return 1; };
  globalThis.cancelAnimationFrame ??= () => {};
}

register(
  'data:text/javascript,export async function load(url,context,nextLoad){if(url.endsWith(".css"))return{shortCircuit:true,format:"module",source:""};return nextLoad(url,context);}'
);

const {
  formatUnifiedAnnotationPrompt,
  formatUnifiedAnnotationsBatch,
  parseNotebookJson,
  sanitizeRichHtml,
  sendUnifiedAnnotationToComposer,
  stripAnsi
} = await import('../src/lib/unified-annotations.ts');
const { NotebookViewer } = await import('../src/components/files/NotebookViewer.tsx');
const {
  buildSandboxInteractiveBridgeScript,
  injectSandboxInteractiveBridge,
  parseSandboxInteractiveMessage
} = await import('../src/components/SandboxFrame.tsx');
const {
  SANDBOX_CHANNEL,
  SANDBOX_IFRAME_ATTR,
  buildSandboxDocument,
  createSandboxWidgetId
} = await import('../src/lib/content/sandbox-widget.ts');
const { useStore } = await import('../src/store.ts');

test('formatUnifiedAnnotationPrompt 覆盖 webpage / pdf / html / notebook 四类锚点格式与控制字符清洗', () => {
  const webPrompt = formatUnifiedAnnotationPrompt({
    kind: 'webpage',
    url: 'https://docs.example.com/guide',
    title: '架构指南',
    selector: 'article > p:nth-of-type(2)',
    paragraph: '第 2 段',
    quote: '统一批注\u0007正文片段',
    comment: '请核对该段性能指标',
    mode: 'comment'
  });
  assert.match(webPrompt, /\[批注\] 网页正文：架构指南 \(https:\/\/docs\.example\.com\/guide\)/);
  assert.match(webPrompt, /选择器 `article > p:nth-of-type\(2\)`/);
  assert.match(webPrompt, /段落：第 2 段/);
  assert.match(webPrompt, /> 统一批注正文片段/);
  assert.match(webPrompt, /批注意见：请核对该段性能指标/);

  const pdfPrompt = formatUnifiedAnnotationPrompt({
    kind: 'pdf',
    path: 'reports/q4.pdf',
    page: 7,
    quote: '净利率提升 3.4 个百分点',
    mode: 'quote'
  });
  assert.match(pdfPrompt, /\[引用\] PDF 文档：`reports\/q4\.pdf` · PDF 第 7 页/);
  assert.match(pdfPrompt, /> 净利率提升 3\.4 个百分点/);
  assert.doesNotMatch(pdfPrompt, /批注意见：/);

  const htmlPrompt = formatUnifiedAnnotationPrompt({
    kind: 'html',
    title: '复利计算器',
    path: 'artifacts/calc.html',
    selector: '#result-card',
    quote: '10 年总收益 ¥184,200',
    comment: '补充年化波动率说明',
    mode: 'comment'
  });
  assert.match(htmlPrompt, /\[批注\] HTML 产物：复利计算器 \(`artifacts\/calc\.html`\) · 选择器 `#result-card`/);
  assert.match(htmlPrompt, /批注意见：补充年化波动率说明/);

  const nbPrompt = formatUnifiedAnnotationPrompt({
    kind: 'notebook',
    path: 'notebooks/eval.ipynb',
    cellIndex: 2,
    cellType: 'code',
    quote: 'df.describe()',
    comment: '过滤掉空值再统计',
    mode: 'comment'
  });
  assert.match(nbPrompt, /Notebook：`notebooks\/eval\.ipynb` · Notebook 单元格 #3 \(代码\)/);
  assert.match(nbPrompt, /> df\.describe\(\)/);
  assert.match(nbPrompt, /批注意见：过滤掉空值再统计/);
});

test('formatUnifiedAnnotationsBatch 支持空列表过滤、单条精简与多条编号组装', () => {
  assert.equal(formatUnifiedAnnotationsBatch([]), '');
  assert.equal(
    formatUnifiedAnnotationsBatch([{ kind: 'pdf', path: 'a.pdf', page: 1, quote: '   ', mode: 'quote' }]),
    ''
  );
  const batch = formatUnifiedAnnotationsBatch([
    { kind: 'pdf', path: 'a.pdf', page: 2, quote: '段落 A', comment: '改写措辞', mode: 'comment' },
    { kind: 'notebook', path: 'b.ipynb', cellIndex: 0, cellType: 'markdown', quote: '实验结论', mode: 'quote' }
  ]);
  assert.match(batch, /请结合以下 2 条正文锚点批注处理并回应/);
  assert.match(batch, /1\. \[批注\] PDF 文档：`a\.pdf` · PDF 第 2 页/);
  assert.match(batch, /2\. \[引用\] Notebook：`b\.ipynb` · Notebook 单元格 #1 \(Markdown\)/);
});

test('sendUnifiedAnnotationToComposer 正确追加到 composerApi、去重聚焦并支持 onSendToChat 回调', () => {
  let buffer = '已有草稿';
  let focused = 0;
  const prevComposer = useStore.getState().composerApi;
  useStore.setState({
    composerApi: {
      getText: () => buffer,
      setText: (text) => { buffer = text; },
      appendText: (text) => { buffer += text; },
      focus: () => { focused += 1; }
    }
  });
  try {
    const item = { kind: 'pdf', path: 'spec.pdf', page: 3, quote: '关键条款', mode: 'quote' };
    const r1 = sendUnifiedAnnotationToComposer(item);
    assert.equal(r1.sent, true);
    assert.equal(r1.count, 1);
    assert.ok(buffer.includes('已有草稿\n\n> [引用] PDF 文档：`spec.pdf` · PDF 第 3 页'));
    assert.equal(focused, 1);

    // 重复发送自动去重，不重复拼接相同内容
    const snapshot = buffer;
    const r2 = sendUnifiedAnnotationToComposer(item);
    assert.equal(r2.sent, true);
    assert.equal(buffer, snapshot);

    // onSendToChat 回调优先路径
    let received = '';
    const r3 = sendUnifiedAnnotationToComposer(item, { onSendToChat: (prompt) => { received = prompt; } });
    assert.equal(r3.sent, true);
    assert.match(received, /PDF 第 3 页/);
  } finally {
    useStore.setState({ composerApi: prevComposer });
  }
});

test('parseNotebookJson 完整解析 nbformat v4/v3、清洗恶意 HTML、校验图像 Base64 并剥离 ANSI 错误堆栈', () => {
  const tinyPngBase64 = 'iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=';
  const v4 = JSON.stringify({
    nbformat: 4,
    nbformat_minor: 5,
    metadata: {
      kernelspec: { display_name: 'Python 3', language: 'python', name: 'python3' },
      language_info: { name: 'python' }
    },
    cells: [
      { cell_type: 'markdown', source: ['# 实验报告\n', '包含 **关键指标**。'] },
      {
        cell_type: 'code',
        execution_count: 1,
        source: 'print("hello")\n1 / 0',
        outputs: [
          { output_type: 'stream', name: 'stdout', text: ['\u001b[32mhello\u001b[0m\n'] },
          {
            output_type: 'display_data',
            data: {
              'image/png': tinyPngBase64,
              'text/html': '<table><tr><td>OK</td></tr></table><script>alert(1)</script><img src=x onerror="alert(2)">',
              'text/plain': 'Table(1x1)'
            }
          },
          {
            output_type: 'display_data',
            data: {
              'image/png': 'javascript:alert(1)!!not-base64'
            }
          },
          {
            output_type: 'error',
            ename: 'ZeroDivisionError',
            evalue: 'division by zero',
            traceback: ['\u001b[0;31mZeroDivisionError\u001b[0m: division by zero']
          }
        ]
      }
    ]
  });

  const parsed = parseNotebookJson(v4);
  assert.equal(parsed.ok, true);
  assert.equal(parsed.nbformat, 4);
  assert.equal(parsed.language, 'python');
  assert.equal(parsed.kernelName, 'Python 3');
  assert.equal(parsed.cells.length, 2);
  assert.equal(parsed.cells[0].cellType, 'markdown');
  assert.match(parsed.cells[0].source, /# 实验报告/);

  const codeCell = parsed.cells[1];
  assert.equal(codeCell.executionCount, 1);
  // 第 3 条非法 image/png 被静默过滤，有效输出应为 3 条
  assert.equal(codeCell.outputs.length, 3);
  assert.equal(codeCell.outputs[0].kind, 'stream');
  assert.equal(codeCell.outputs[0].text, 'hello\n');
  assert.equal(codeCell.outputs[1].kind, 'rich');
  assert.equal(codeCell.outputs[1].imageDataUri, `data:image/png;base64,${tinyPngBase64}`);
  assert.ok(codeCell.outputs[1].html?.includes('<td>OK</td>'));
  assert.doesNotMatch(codeCell.outputs[1].html || '', /<script|onerror=/i);
  assert.equal(codeCell.outputs[2].kind, 'error');
  assert.equal(codeCell.outputs[2].traceback, 'ZeroDivisionError: division by zero');

  // nbformat v3 兼容
  const v3 = JSON.stringify({
    nbformat: 3,
    worksheets: [{
      cells: [
        { cell_type: 'heading', level: 2, source: '旧版章节' },
        { cell_type: 'code', prompt_number: 5, input: ['x = 42'], outputs: [{ output_type: 'pyout', text: '42' }] }
      ]
    }]
  });
  const parsedV3 = parseNotebookJson(v3);
  assert.equal(parsedV3.ok, true);
  assert.equal(parsedV3.nbformat, 3);
  assert.equal(parsedV3.cells[0].cellType, 'markdown');
  assert.equal(parsedV3.cells[0].source, '## 旧版章节');
  assert.equal(parsedV3.cells[1].executionCount, 5);
  assert.equal(parsedV3.cells[1].outputs[0].text, '42');

  // 无效 JSON 与缺失 cells 给出诚实错误
  const badJson = parseNotebookJson('{broken json');
  assert.equal(badJson.ok, false);
  assert.match(badJson.error || '', /JSON 解析失败/);

  const nonNotebook = parseNotebookJson('{"hello":"world"}');
  assert.equal(nonNotebook.ok, false);
  assert.match(nonNotebook.error || '', /cells/);

  assert.equal(stripAnsi('\u001b[31mERR\u001b[0m'), 'ERR');
  assert.doesNotMatch(sanitizeRichHtml('<a href="javascript:alert(1)">x</a><script>bad()</script>'), /<script|javascript:/i);
});

test('NotebookViewer SSR 正确渲染单元格、安全 HTML 输出与错误态，且全量文件零裸 <button>', () => {
  const nb = JSON.stringify({
    nbformat: 4,
    metadata: { kernelspec: { display_name: 'Python 3', language: 'python' } },
    cells: [
      { cell_type: 'markdown', source: '## 分析摘要\n- 第一条结论' },
      {
        cell_type: 'code',
        execution_count: 2,
        source: 'total = sum([1, 2, 3])\nprint(total)',
        outputs: [
          { output_type: 'stream', name: 'stdout', text: '6\n' },
          { output_type: 'display_data', data: { 'text/html': '<p>结果安全</p><script>evil()</script>' } }
        ]
      }
    ]
  });

  const html = renderToStaticMarkup(
    React.createElement(NotebookViewer, { content: nb, filePath: 'analysis/demo.ipynb' })
  );
  assert.match(html, /demo\.ipynb/);
  assert.match(html, /<h2>分析摘要<\/h2>/);
  assert.match(html, /In \[2\]:/);
  assert.match(html, /结果安全/);
  assert.doesNotMatch(html, /<script/i);
  assert.match(html, /批注单元格/);
  assert.match(html, /引用/);

  const errHtml = renderToStaticMarkup(
    React.createElement(NotebookViewer, { content: 'not-json', filePath: 'broken.ipynb' })
  );
  assert.match(errHtml, /Notebook JSON 解析失败/);

  // 源码级零裸 <button> 检查
  for (const rel of [
    'src/components/files/NotebookViewer.tsx',
    'src/components/files/PdfTextAnnotator.tsx',
    'src/components/SandboxFrame.tsx'
  ]) {
    const src = readFileSync(resolve(root, rel), 'utf8');
    assert.doesNotMatch(src, /<button\b/, `${rel} 不得包含裸 <button>`);
  }
});

test('SandboxFrame 交互桥接暴露 pilotEmitAction 与划选批注并保持 allow-scripts + CSP 最前不变量', () => {
  assert.equal(SANDBOX_IFRAME_ATTR, 'allow-scripts');
  const script = buildSandboxInteractiveBridgeScript();
  assert.match(script, /window\.pilotEmitAction\s*=/);
  assert.match(script, /type:'action'/);
  assert.match(script, /type:'annotate'/);
  assert.match(script, /mouseup/);

  const widgetId = createSandboxWidgetId();
  const rawHtml = '<!doctype html><html><head><title>表单</title></head><body><div id="app">测试正文</div></body></html>';
  const augmented = injectSandboxInteractiveBridge(rawHtml);
  const fullDoc = buildSandboxDocument(augmented, { widgetId, theme: 'light' });

  const cspPos = fullDoc.indexOf('http-equiv="Content-Security-Policy"');
  const bridgePos = fullDoc.indexOf('data-pilot-interactive-bridge');
  const bodyPos = fullDoc.indexOf('<div id="app">');
  assert.ok(cspPos > 0 && bridgePos > cspPos && bodyPos > bridgePos, 'CSP 必须严格位于交互桥接脚本与用户正文之前');

  // 注释包裹攻击仍保持 CSP 抢在最前
  const commentAttack = buildSandboxDocument(
    injectSandboxInteractiveBridge('<!-- <html><head> --><div>hi</div>'),
    { widgetId, theme: 'dark' }
  );
  assert.ok(
    commentAttack.indexOf('http-equiv="Content-Security-Policy"') < commentAttack.indexOf('data-pilot-interactive-bridge')
  );

  // parseSandboxInteractiveMessage 严格校验 source / origin / channel / 长度与控制字符
  const realWin = { id: 'real' };
  const fakeWin = { id: 'fake' };

  const okAction = parseSandboxInteractiveMessage(
    {
      source: realWin,
      origin: 'null',
      data: { channel: SANDBOX_CHANNEL, type: 'action', action: 'submit_form\u0007', label: '提交筛选', payload: { plan: 'pro\u0000' } }
    },
    realWin
  );
  assert.deepEqual(okAction, { type: 'action', action: 'submit_form', label: '提交筛选', payload: { plan: 'pro' } });

  const okAnnotate = parseSandboxInteractiveMessage(
    {
      source: realWin,
      origin: 'null',
      data: { channel: SANDBOX_CHANNEL, type: 'annotate', quote: 'A'.repeat(2500), selector: '#app > p', mode: 'comment' }
    },
    realWin
  );
  assert.equal(okAnnotate?.type, 'annotate');
  assert.equal(okAnnotate?.type === 'annotate' ? okAnnotate.quote.length : 0, 2000);
  assert.equal(okAnnotate?.type === 'annotate' ? okAnnotate.selector : '', '#app > p');

  // 伪造 source / 非 opaque origin / 错 channel / 超 16KB payload 全部拒绝
  assert.equal(
    parseSandboxInteractiveMessage({ source: fakeWin, origin: 'null', data: { channel: SANDBOX_CHANNEL, type: 'action', action: 'x', payload: {} } }, realWin),
    null
  );
  assert.equal(
    parseSandboxInteractiveMessage({ source: realWin, origin: 'http://127.0.0.1:5173', data: { channel: SANDBOX_CHANNEL, type: 'action', action: 'x', payload: {} } }, realWin),
    null
  );
  assert.equal(
    parseSandboxInteractiveMessage({ source: realWin, origin: 'null', data: { channel: 'wrong', type: 'action', action: 'x', payload: {} } }, realWin),
    null
  );
  assert.equal(
    parseSandboxInteractiveMessage({ source: realWin, origin: 'null', data: { channel: SANDBOX_CHANNEL, type: 'action', action: 'big', payload: { blob: 'x'.repeat(20_000) } } }, realWin),
    null
  );
  assert.equal(
    parseSandboxInteractiveMessage({ source: realWin, origin: 'null', data: { channel: SANDBOX_CHANNEL, type: 'annotate', quote: 'hi', mode: 'invalid' } }, realWin),
    null
  );
});
