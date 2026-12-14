import test from 'node:test';
import assert from 'node:assert/strict';
import { readCssBundle } from './css-test-utils.mjs';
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
  globalThis.requestAnimationFrame ??= () => 1;
  globalThis.cancelAnimationFrame ??= () => {};
}

register(
  'data:text/javascript,export async function load(url,context,nextLoad){if(url.endsWith(".css"))return{shortCircuit:true,format:"module",source:""};return nextLoad(url,context);}'
);

const {
  buildPreviewComposerQuote,
  buildPreviewPairPrompt,
  extractSelectedCodeSnippet,
  formatLineSelectionLabel,
  formatPathLineReference,
  nextLineSelection,
  normalizeLineSelection
} = await import('../src/components/inspector/preview-pair.js');
const { PreviewPairBar, PreviewPanel } = await import('../src/components/inspector/PreviewPanel.js');
const { useStore } = await import('../src/store.js');

test('normalizeLineSelection 正确执行 1-based 钳制、起止交换与空文件边界保护', () => {
  assert.deepEqual(normalizeLineSelection(42, 42, 100), { start: 42, end: 42, count: 1 });
  assert.deepEqual(normalizeLineSelection(42, 68, 100), { start: 42, end: 68, count: 27 });
  assert.deepEqual(normalizeLineSelection(68, 42, 100), { start: 42, end: 68, count: 27 });
  assert.deepEqual(normalizeLineSelection(-5, 999, 50), { start: 1, end: 50, count: 50 });
  assert.deepEqual(normalizeLineSelection(0, 0, 12), { start: 1, end: 1, count: 1 });
  assert.deepEqual(normalizeLineSelection(3.9, 5.1, 10), { start: 3, end: 5, count: 3 });
  assert.deepEqual(normalizeLineSelection(1, 5, 0), { start: 0, end: 0, count: 0 });
  assert.deepEqual(normalizeLineSelection(1, 5, -3), { start: 0, end: 0, count: 0 });
});

test('nextLineSelection 覆盖单选、重复点击取消、Shift 双向延展与划词复制防冲突', () => {
  const s1 = nextLineSelection(null, 12, { totalLines: 100 });
  assert.deepEqual(s1, { anchor: 12, focus: 12 });

  // 再次点击同一单行取消选中
  assert.equal(nextLineSelection(s1, 12, { totalLines: 100 }), null);

  // Shift+点击向前与向后延展均保持初始 anchor
  const s2 = nextLineSelection(s1, 28, { shiftKey: true, totalLines: 100 });
  assert.deepEqual(s2, { anchor: 12, focus: 28 });
  const s3 = nextLineSelection(s2, 5, { shiftKey: true, totalLines: 100 });
  assert.deepEqual(s3, { anchor: 12, focus: 5 });

  // 划词复制时 window.getSelection 非空，保持原有选区不变
  assert.deepEqual(nextLineSelection(s2, 40, { totalLines: 100, hasTextSelection: true }), s2);
  assert.equal(nextLineSelection(null, 40, { totalLines: 100, hasTextSelection: true }), null);

  // 多行选区中普通点击某行收敛为该单行
  assert.deepEqual(nextLineSelection(s2, 15, { totalLines: 100 }), { anchor: 15, focus: 15 });

  // 空文件返回 null
  assert.equal(nextLineSelection(null, 1, { totalLines: 0 }), null);
});

test('formatLineSelectionLabel 与 formatPathLineReference 兼容单行/多行及 Windows/POSIX 路径', () => {
  assert.equal(formatLineSelectionLabel('src/pricing/Foo.java', 42, 42), 'Foo.java:L42');
  assert.equal(formatLineSelectionLabel('src/pricing/Foo.java', 42, 68), 'Foo.java:L42–L68（27 行）');
  assert.equal(formatLineSelectionLabel('src\\pricing\\PricingService.java', 68, 42), 'PricingService.java:L42–L68（27 行）');
  assert.equal(formatLineSelectionLabel('', 7, 7), '当前文件:L7');

  assert.equal(formatPathLineReference('src\\pricing\\Foo.java', 42, 42), 'src/pricing/Foo.java:L42');
  assert.equal(formatPathLineReference('src/pricing/Foo.java', 68, 42), 'src/pricing/Foo.java:L42-L68');
});

test('extractSelectedCodeSnippet 产出对齐行号前缀并在超过 maxLines 时智能截断标注省略行数', () => {
  const sample = Array.from({ length: 12 }, (_, idx) => `const v${idx + 1} = ${idx + 1};\r`);
  const exact = extractSelectedCodeSnippet(sample, 9, 11);
  assert.equal(
    exact,
    [' 9 | const v9 = 9;', '10 | const v10 = 10;', '11 | const v11 = 11;'].join('\n')
  );

  // 默认 120 行上限，选 250 行应保留 120 行代码并标注省略 130 行
  const big = Array.from({ length: 300 }, (_, idx) => `line(${idx + 1});`);
  const truncated = extractSelectedCodeSnippet(big, 11, 260);
  const rows = truncated.split('\n');
  assert.equal(rows.length, 121, '120 行代码 + 1 行省略说明');
  assert.match(rows[0], /^ 11 \| line\(11\);$/);
  assert.match(rows.at(-1), /^260 \| line\(260\);$/);
  assert.ok(truncated.includes('已省略中间 130 行'), '必须精确标注省略行数');
  assert.ok(truncated.includes('L111–L240'), '应标注被省略的起止行号');

  // 极小上限 (maxLines = 2) 退化为保留头部并标注省略后续行数
  const tiny = extractSelectedCodeSnippet(big, 1, 10, 2);
  assert.equal(tiny.split('\n').length, 3);
  assert.ok(tiny.includes('已省略后续 8 行'));
  assert.equal(extractSelectedCodeSnippet([], 1, 5), '');
});

test('buildPreviewPairPrompt 与 buildPreviewComposerQuote 覆盖讲解/审阅/提问/引用与安全围栏转义', () => {
  const snippet = '42 | public Money calc(Order order) {\n43 |   return order.total();\n44 | }';

  const explain = buildPreviewPairPrompt('explain', {
    path: 'src/PricingService.java',
    start: 42,
    end: 44,
    snippet
  });
  assert.ok(explain.includes('src/PricingService.java:L42-L44'));
  assert.ok(explain.includes('高级架构师'));
  assert.ok(explain.includes('设计意图'));
  assert.ok(explain.includes('数据流转'));
  assert.ok(explain.includes('边界条件'));
  assert.ok(explain.includes('踩坑点'));
  assert.ok(explain.includes('```java\n42 | public Money calc'));

  const review = buildPreviewPairPrompt('review', {
    path: 'src/PricingService.java',
    start: 42,
    end: 44,
    snippet
  });
  assert.ok(review.startsWith('/pair '), '审阅提示词必须以 /pair 开头以接入结对审阅协议');
  assert.ok(review.includes('src/PricingService.java:L42-L44'));
  assert.ok(review.includes('P0') && review.includes('P1') && review.includes('P2'));
  assert.ok(review.includes('工程原则'));

  const ask = buildPreviewPairPrompt('ask', {
    path: 'src/PricingService.java',
    start: 42,
    end: 44,
    snippet,
    question: '这里并发扣减库存会不会出现竞态？'
  });
  assert.ok(ask.includes('src/PricingService.java:L42-L44'));
  assert.ok(ask.includes('这里并发扣减库存会不会出现竞态？'));
  assert.ok(ask.includes('43 |   return order.total();'));

  // 代码片段本身包含 ``` 时自动升级围栏长度，防止提前闭合
  const mdSnippet = '1 | ```ts\n2 | const x = 1;\n3 | ```';
  const quote = buildPreviewComposerQuote({
    path: 'docs/guide.md',
    start: 1,
    end: 3,
    snippet: mdSnippet
  });
  assert.ok(quote.includes('docs/guide.md:L1-L3'));
  assert.ok(quote.includes('````md\n1 | ```ts'), '含三反引号时应升级为四反引号围栏');
  assert.ok(quote.endsWith('\n'));
});

test('PreviewPairBar 与 PreviewPanel SSR 渲染符合按钮契约、无裸 button 与选行态隔离', () => {
  const barHtml = renderToStaticMarkup(
    React.createElement(PreviewPairBar, {
      path: 'src/pricing/PricingService.java',
      start: 42,
      end: 68,
      onExplain: () => {},
      onReview: () => {},
      onQuote: () => {},
      onAsk: () => true,
      onClear: () => {}
    })
  );
  assert.match(barHtml, /id="preview-pair-bar"/);
  assert.match(barHtml, /title="src\/pricing\/PricingService\.java:L42-L68"/);
  assert.ok(barHtml.includes('PricingService.java:L42–L68（27 行）'));
  assert.match(barHtml, /id="preview-pair-explain"[^>]*>[\s\S]*架构师讲解/);
  assert.match(barHtml, /id="preview-pair-review"[^>]*>[\s\S]*审阅这段/);
  assert.match(barHtml, /id="preview-pair-quote"[^>]*>[\s\S]*引用到输入框/);
  assert.match(barHtml, /id="preview-pair-clear"[^>]*>[\s\S]*取消/);
  assert.match(barHtml, /id="preview-pair-input"/);
  assert.match(barHtml, /<button\b[^>]*\bdisabled=""[^>]*\bid="preview-pair-send"/);
  assert.ok(barHtml.includes('发送给 Pilot'));

  const sendingHtml = renderToStaticMarkup(
    React.createElement(PreviewPairBar, {
      path: 'src/pricing/PricingService.java',
      start: 10,
      end: 10,
      sending: true,
      onExplain: () => {},
      onReview: () => {},
      onQuote: () => {},
      onAsk: () => true,
      onClear: () => {}
    })
  );
  assert.ok(sendingHtml.includes('PricingService.java:L10'));
  assert.ok(sendingHtml.includes('发送中…'));
  assert.match(sendingHtml, /<button\b[^>]*\bdisabled=""[^>]*\bid="preview-pair-explain"/);
  assert.match(sendingHtml, /<button\b[^>]*\bdisabled=""[^>]*\bid="preview-pair-review"/);

  // PreviewPanel 在未选行时只渲染源码行与定位高亮，不误渲染 #preview-pair-bar
  const savedState = useStore.getState();
  const origSyncStore = React.useSyncExternalStore;
  React.useSyncExternalStore = (subscribe, getSnapshot) => origSyncStore(subscribe, getSnapshot, getSnapshot);
  try {
    useStore.setState({
      sessionId: 'sess-pair',
      workspace: '/workspace/pilot',
      _previewLoading: false,
      _previewLine: 2,
      _previewData: {
        path: 'src/demo.ts',
        size: 48,
        binary: false,
        truncated: false,
        content: 'const a = 1;\nconst b = 2;\nconst c = a + b;',
        kind: 'text',
        mimeType: 'text/plain',
        sha256: 'hash-demo'
      }
    });
    useStore.getState().setUi({ inspectorOpen: true, inspectorTab: 'preview', previewPath: 'src/demo.ts' });
    const panelHtml = renderToStaticMarkup(React.createElement(PreviewPanel));
    assert.match(panelHtml, /data-line="2"[^>]*aria-current="location"/);
    assert.doesNotMatch(panelHtml, /data-selected="true"/);
    assert.doesNotMatch(panelHtml, /id="preview-pair-bar"/);
  } finally {
    React.useSyncExternalStore = origSyncStore;
    useStore.setState(savedState);
  }
});

test('PreviewPanel.tsx 与 inspector.css 选行结对样式遵守零裸 button 与纯语义 Token 规范', () => {
  const tsx = readFileSync(resolve(root, 'src/components/inspector/PreviewPanel.tsx'), 'utf8');
  assert.equal(/<button\b/.test(tsx), false, 'PreviewPanel.tsx 严禁包含裸 <button>');
  assert.ok(tsx.includes('window.getSelection?.()?.toString()'), '点击选行前必须检查划词选区以免破坏复制');
  assert.ok(tsx.includes('isComposing'), '行内提问输入栏必须防止中文 IME 误触');

  const css = readCssBundle(resolve(root, 'src/components/inspector/inspector.css'));
  const startMarker = '/* 预览源码选行高亮与底部结对操作条 */';
  const endMarker = '/* === 3. 活动时间线与过滤器 === */';
  const startIdx = css.indexOf(startMarker);
  const endIdx = css.indexOf(endMarker);
  assert.ok(startIdx >= 0 && endIdx > startIdx, 'inspector.css 应包含预览源码选行结对样式区块');
  const slice = css.slice(startIdx, endIdx).replace(/\/\*[\s\S]*?\*\//g, '');

  assert.equal(/!important/i.test(slice), false, '新增样式严禁使用 !important');
  assert.equal(/(#[0-9a-f]{3,8}\b|rgba?\s*\(|hsla?\s*\()/i.test(slice), false, '新增样式严禁硬编码色值');
  assert.equal(/backdrop-filter|gradient\s*\(/i.test(slice), false, '新增样式严禁使用模糊滤镜或装饰渐变');
  for (const match of slice.matchAll(/font-size\s*:\s*([0-9.]+)px/gi)) {
    assert.ok(parseFloat(match[1]) >= 11, `新增样式禁止小于 11px 字号: ${match[0]}`);
  }
  assert.ok(slice.includes('.preview-source-line.is-selected'), '应包含选行高亮样式');
  assert.ok(slice.includes('.preview-pair-bar'), '应包含结对操作条样式');
  assert.ok(slice.includes('flex-wrap: wrap'), '窄面板下按钮与输入栏必须允许优雅折行');
  assert.ok(slice.includes('@media (max-width: 420px)'), '应包含 <=420px 窄面板适配规则');
});
