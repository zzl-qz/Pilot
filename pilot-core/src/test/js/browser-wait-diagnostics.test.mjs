import test from 'node:test';
import assert from 'node:assert/strict';
import { handlers } from '../../main/resources/browser/browser-sidecar.mjs';
import { PAGE_TEXT_FN } from '../../main/resources/browser/control-overlay.mjs';
import { collectVisibleTextDeep, queryAllDeep } from '../../main/resources/browser/trimodal-anchor.mjs';

function makeMockPage({
  url = 'http://127.0.0.1:5173/demo',
  onEvaluate = async () => ({ matched: false }),
  onGetByTextWaitFor = async () => {
    throw new Error('Timeout 8000ms exceeded');
  },
  onLocatorWaitFor = async () => {},
  frameScopes = {}
} = {}) {
  const calls = [];
  const makeScope = (scopeName, evalFn, textWaitFn, locWaitFn) => ({
    evaluate: async (fn, arg) => {
      calls.push({ scope: scopeName, op: 'evaluate', arg });
      return evalFn(fn, arg);
    },
    getByText: (val) => ({
      filter: (opts) => ({
        first: () => ({
          waitFor: async (w) => {
            calls.push({ scope: scopeName, op: 'getByText.filter.waitFor', val, opts, w });
            return textWaitFn(val, w);
          }
        })
      }),
      first: () => ({
        waitFor: async (w) => {
          calls.push({ scope: scopeName, op: 'getByText.first.waitFor', val, w });
          return textWaitFn(val, w);
        }
      })
    }),
    locator: (sel) => ({
      filter: (opts) => ({
        first: () => ({
          waitFor: async (w) => {
            calls.push({ scope: scopeName, op: 'locator.filter.waitFor', sel, opts, w });
            return locWaitFn(sel, w);
          }
        })
      }),
      first: () => ({
        waitFor: async (w) => {
          calls.push({ scope: scopeName, op: 'locator.first.waitFor', sel, w });
          return locWaitFn(sel, w);
        }
      }),
      evaluate: async (fn, arg) => {
        calls.push({ scope: scopeName, op: 'locator.evaluate', sel, arg });
        return evalFn(fn, arg);
      }
    }),
    frameLocator: (sel) => {
      const m = sel.match(/data-pilot-frame="([^"]+)"/);
      const fid = m ? m[1] : sel;
      return frameScopes[fid] || makeScope(`frame:${fid}`, evalFn, textWaitFn, locWaitFn);
    }
  });

  const mainScope = makeScope('main', onEvaluate, onGetByTextWaitFor, onLocatorWaitFor);
  return {
    ...mainScope,
    calls,
    url: () => url,
    isClosed: () => false,
    once: () => {},
    off: () => {},
    waitForTimeout: async () => {}
  };
}

test('wait(text) 在关闭 <select><option> 文本上立即命中，不再等待 8.7s 超时', async () => {
  const startedAt = Date.now();
  const page = makeMockPage({
    onEvaluate: async (_fn, arg) => {
      if (arg?.needle === '华东区-生产') {
        return { matched: true, source: 'select_option', selected: true };
      }
      return { matched: false };
    },
    onGetByTextWaitFor: () => new Promise(() => {})
  });
  const session = { page, console: [], network: [] };
  const res = await handlers.wait({ text: '华东区-生产', state: 'visible', ms: 8000 }, session);
  const elapsed = Date.now() - startedAt;
  assert.match(res.text, /命中可见 <select> 选项/);
  assert.ok(elapsed < 1000, `期望快速返回，实际耗时 ${elapsed}ms`);
});

test('wait(text) 支持异步加载的 <select><option> 与可见 <input>.value 轮询命中', async () => {
  let evalCount = 0;
  const page = makeMockPage({
    onEvaluate: async (_fn, arg) => {
      evalCount += 1;
      if (evalCount >= 2 && arg?.needle === '已同步草稿') {
        return { matched: true, source: 'input_value' };
      }
      return { matched: false };
    },
    onGetByTextWaitFor: () => new Promise(() => {})
  });
  const session = { page, console: [], network: [] };
  const res = await handlers.wait({ text: '已同步草稿', state: 'visible', ms: 2000 }, session);
  assert.match(res.text, /命中可见输入框值/);
  assert.ok(evalCount >= 2);
});

test('wait 统一遵守 frameScopeFor 并支持 attached/detached 状态', async () => {
  const frameCalls = [];
  const subFrame = {
    first: () => subFrame,
    locator: (sel) => ({
      first: () => ({
        waitFor: async (w) => {
          frameCalls.push({ sel, w });
        }
      }),
      evaluate: async () => ({ matched: false })
    }),
    getByText: (val) => ({
      first: () => ({
        waitFor: async (w) => {
          frameCalls.push({ text: val, w });
        }
      })
    })
  };
  const page = makeMockPage({ frameScopes: { f1: subFrame } });
  const session = { page, console: [], network: [] };

  const resAttached = await handlers.wait({ selector: '#mounted-node', frame: 'f1', state: 'attached', ms: 1500 }, session);
  assert.match(resAttached.text, /attached/);
  assert.equal(frameCalls.length, 1);
  assert.equal(frameCalls[0].sel, '#mounted-node');
  assert.equal(frameCalls[0].w.state, 'attached');

  const resDetached = await handlers.wait({ selector: '.spinner', frame: 'f1', state: 'detached', ms: 1500 }, session);
  assert.match(resDetached.text, /detached/);
  assert.equal(frameCalls.length, 2);
  assert.equal(frameCalls[1].w.state, 'detached');
});

test('collectVisibleTextDeep 与 queryAllDeep 穿透 open Shadow DOM、采集可见 select 选项并跳过密码框', () => {
  const mkText = (text) => ({ nodeType: 3, nodeValue: text });
  const mkEl = (tag, opts = {}) => ({
    nodeType: 1,
    tagName: tag.toUpperCase(),
    hidden: Boolean(opts.hidden),
    type: opts.type || '',
    name: opts.name || '',
    id: opts.id || '',
    value: opts.value ?? '',
    options: opts.options || [],
    selectedOptions: opts.selectedOptions || [],
    childNodes: opts.childNodes || [],
    children: (opts.childNodes || []).filter((n) => n.nodeType === 1),
    shadowRoot: opts.shadowRoot || null,
    hasAttribute: (k) => Boolean(opts.attrs?.[k]),
    getAttribute: (k) => opts.attrs?.[k] ?? null,
    matches: (sel) => sel.split(',').some((s) => s.trim().toLowerCase() === tag.toLowerCase()),
    querySelectorAll: (sel) => {
      const out = [];
      const visit = (n) => {
        for (const ch of (n.children || [])) {
          if (sel === '*' || ch.matches(sel)) out.push(ch);
          visit(ch);
        }
      };
      visit({ children: (opts.childNodes || []).filter((n) => n.nodeType === 1) });
      return out;
    }
  });

  const shadowText = mkEl('span', { childNodes: [mkText('Shadow 内部标题')] });
  const shadowInput = mkEl('input', { type: 'text', value: '工单-9527' });
  const shadowSecret = mkEl('input', { type: 'password', value: 'TopSecret123' });
  const shadowSelect = mkEl('select', {
    options: [{ textContent: '北京机房' }, { textContent: '上海机房' }],
    selectedOptions: [{ textContent: '上海机房' }]
  });
  const shadowRoot = {
    nodeType: 11,
    childNodes: [shadowText, shadowInput, shadowSecret, shadowSelect],
    children: [shadowText, shadowInput, shadowSecret, shadowSelect],
    querySelectorAll: (sel) => [shadowText, shadowInput, shadowSecret, shadowSelect]
      .filter((el) => sel === '*' || el.matches(sel))
  };
  const host = mkEl('my-panel', { shadowRoot });
  const overlay = mkEl('div', { attrs: { 'data-pilot-agent-overlay': 'true' }, childNodes: [mkText('停止控制')] });
  const hiddenDiv = mkEl('div', { hidden: true, childNodes: [mkText('隐藏文本')] });
  const body = mkEl('body', { childNodes: [mkEl('h1', { childNodes: [mkText('主页面')] }), host, overlay, hiddenDiv] });

  const deepSelects = queryAllDeep(body, 'select');
  assert.equal(deepSelects.length, 1);

  const text = collectVisibleTextDeep(body);
  assert.match(text, /主页面/);
  assert.match(text, /Shadow 内部标题/);
  assert.match(text, /工单-9527/);
  assert.match(text, /上海机房/);
  assert.match(text, /北京机房/);
  assert.doesNotMatch(text, /TopSecret123/, '密码框值绝不能泄漏到页面文本');
  assert.doesNotMatch(text, /停止控制/, '覆盖层文本不应混入页面文本');
  assert.doesNotMatch(text, /隐藏文本/, 'hidden 元素不应混入可见文本');

  // 同时验证 PAGE_TEXT_FN 绑定到 document 后同样生效
  const prevDoc = globalThis.document;
  globalThis.document = {
    body,
    documentElement: body,
    querySelectorAll: () => []
  };
  try {
    const pageText = PAGE_TEXT_FN();
    assert.match(pageText, /Shadow 内部标题/);
    assert.match(pageText, /上海机房/);
  } finally {
    globalThis.document = prevDoc;
  }
});
