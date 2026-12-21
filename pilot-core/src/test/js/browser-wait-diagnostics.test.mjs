import test from 'node:test';
import assert from 'node:assert/strict';
import { existsSync } from 'node:fs';
import { join } from 'node:path';
import { handlers, scopedDiagnosticEntries, sessionDiagnostics } from '../../main/resources/browser/browser-sidecar.mjs';
import { resolveBrowserDataDir } from '../../main/resources/browser/browser-policy.mjs';
import { PAGE_TEXT_FN } from '../../main/resources/browser/control-overlay.mjs';
import { probeOsClipboardAdapter, resolveWindowsPowerShell } from '../../main/resources/browser/input-clipboard.mjs';
import { createReceiptTracker } from '../../main/resources/browser/script-runner.mjs';
import { buildDiagnosticTail } from '../../main/resources/browser/settle-engine.mjs';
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

test('buildDiagnosticTail 聚合前 5 条 consoleErrors/pageErrors/failedRequests、活跃 tab 与最近弹窗', () => {
  const pageA = { isClosed: () => false };
  const pageB = { isClosed: () => false };
  const session = {
    page: pageA,
    activeTabId: 'tab-1',
    tabs: new Map([['tab-1', pageA], ['tab-2', pageB]]),
    console: [
      ...Array.from({ length: 7 }, (_, i) => ({ type: 'error', text: `err-${i}`, page: pageA, ts: 100 + i })),
      { type: 'pageerror', text: 'TypeError: boom', page: pageA, ts: 120 },
      { type: 'error', text: 'other-tab-err', page: pageB, ts: 130 }
    ],
    network: [
      { method: 'POST', url: 'http://127.0.0.1:5173/api/save', status: 500, page: pageA, ts: 125 },
      { method: 'GET', url: 'http://127.0.0.1:5173/api/ok', status: 200, page: pageA, ts: 126 }
    ],
    dialogs: [
      { type: 'confirm', handled: 'dismissed', message: '确认删除？', page: pageA, ts: 128 },
      { type: 'alert', handled: 'accepted', message: '其他标签弹窗', page: pageB, ts: 129 }
    ]
  };

  const tail = buildDiagnosticTail(session);
  assert.equal(tail.summary.consoleErrors.length, 5);
  assert.equal(tail.summary.consoleErrors[0], 'err-2');
  assert.deepEqual(tail.summary.pageErrors, ['TypeError: boom']);
  assert.equal(tail.summary.failedRequests.length, 1);
  assert.equal(tail.summary.tabCount, 2);
  assert.equal(tail.summary.recentDialogs.length, 1);
  assert.match(tail.text, /\[诊断摘要\]/);
  assert.match(tail.text, /控制台错误\(5\)/);
  assert.match(tail.text, /页面异常\(1\)/);
  assert.match(tail.text, /失败请求\(1\)/);
  assert.match(tail.text, /最近弹窗/);
  assert.doesNotMatch(tail.text, /other-tab-err|其他标签弹窗/);
});

test('assert_value 与 assert_selector 校验输入值、select 标签与元素计数并拦截敏感字段', async () => {
  const page = {
    url: () => 'http://127.0.0.1:5173/form',
    isClosed: () => false,
    once: () => {},
    off: () => {},
    locator: (sel) => {
      const node = {
        count: async () => (sel === '.row' ? 3 : 1),
        evaluate: async () => {
          if (sel === '#pwd') return { sensitive: true, value: '', labels: [] };
          if (sel === '#region') return { sensitive: false, value: 'cn-east', labels: ['华东区'] };
          return { sensitive: false, value: '草稿标题', labels: [] };
        },
        waitFor: async () => {}
      };
      return { ...node, first: () => node, filter: () => ({ first: () => node }) };
    }
  };
  const session = { page, console: [], network: [] };

  const okText = await handlers.assert_value({ selector: '#title', value: '草稿标题' }, session);
  assert.match(okText.text, /assert_value 通过/);

  const okSelectLabel = await handlers.assert_value({ selector: '#region', value: '华东区' }, session);
  assert.match(okSelectLabel.text, /assert_value 通过/);

  await assert.rejects(() => handlers.assert_value({ selector: '#pwd', value: 'secret' }, session), /敏感字段/);

  const okCount = await handlers.assert_selector({ selector: '.row', count: 3 }, session);
  assert.match(okCount.text, /匹配 3 个/);
  await assert.rejects(() => handlers.assert_selector({ selector: '.row', count: 5 }, session), /匹配 3 个，预期等于 5/);
});

test('sessionDiagnostics 分离 consoleErrors 与 pageErrors，且 dialog 多标签隔离不串台', async () => {
  const pageA = { isClosed: () => false };
  const pageB = { isClosed: () => false };
  const session = {
    page: pageA,
    console: [
      { type: 'error', text: 'console fail', page: pageA, ts: 100 },
      { type: 'pageerror', text: 'Uncaught TypeError', page: pageA, ts: 101 },
      { type: 'pageerror', text: 'Uncaught RangeError', page: pageA, ts: 102 },
      { type: 'pageerror', text: 'Tab B crash', page: pageB, ts: 103 },
      { type: 'blocked', text: 'blocked A', page: pageA, ts: 104 },
      { type: 'blocked', text: 'blocked B', page: pageB, ts: 105 }
    ],
    network: [],
    dialogs: [
      { type: 'confirm', handled: 'accepted', message: 'A 确认删除', page: pageA, ts: 110 },
      { type: 'alert', handled: 'accepted', message: 'B 标签提醒', page: pageB, ts: 111 }
    ]
  };

  const diagA = sessionDiagnostics(session);
  assert.equal(diagA.consoleErrors, 1);
  assert.equal(diagA.pageErrors, 2);
  assert.equal(scopedDiagnosticEntries(session, session.console).filter((e) => e.type === 'blocked').length, 1);

  const dlgA = await handlers.dialog({}, session);
  assert.match(dlgA.text, /A 确认删除/);
  assert.doesNotMatch(dlgA.text, /B 标签提醒/);

  session.page = pageB;
  const diagB = sessionDiagnostics(session);
  assert.equal(diagB.consoleErrors, 0);
  assert.equal(diagB.pageErrors, 1);
});

test('network(includeBody=true) 等待未决 response.text() 响应体最多 300ms', async () => {
  const page = { url: () => 'http://127.0.0.1:5173/', isClosed: () => false };
  const entry = {
    method: 'POST',
    url: 'http://127.0.0.1:5173/api/orders',
    type: 'fetch',
    status: 201,
    durationMs: 12,
    bodyPreview: '',
    failure: null,
    page,
    ts: Date.now()
  };
  entry.__bodyPromise = new Promise((resolve) => {
    setTimeout(() => {
      entry.bodyPreview = '{"orderId":"ord_42"}';
      entry.__bodyPromise = null;
      resolve();
    }, 35);
  });
  const session = { id: 'net-body-race', page, console: [], network: [entry] };
  const res = await handlers.network({ includeBody: true }, session);
  assert.match(res.text, /ord_42/);
});

test('resolveBrowserDataDir 优先 PILOT_BROWSER_HOME 并回退 PILOT_DATA_DIR/browser，绝不落盘到 process.cwd()', () => {
  assert.equal(
    resolveBrowserDataDir('browser-states', { PILOT_BROWSER_HOME: '/srv/pilot-browser', PILOT_DATA_DIR: '/srv/data' }),
    join('/srv/pilot-browser', 'browser-states')
  );
  assert.equal(
    resolveBrowserDataDir('browser-logs', { PILOT_DATA_DIR: '/srv/data' }),
    join('/srv/data', 'browser', 'browser-logs')
  );
  const fallback = resolveBrowserDataDir('browser-recordings', {});
  assert.ok(!fallback.startsWith(process.cwd()), `无环境变量时不应写入 cwd: ${fallback}`);
});

test('跨平台剪贴板：Windows 优先 pwsh.exe 回退 powershell.exe 且 60KB 富文本走 stdin/临时文件无超长命令行', async () => {
  const bigHtml = `<p>${'富文本内容'.repeat(6000)}</p>`; // > 60KB
  assert.ok(Buffer.byteLength(bigHtml, 'utf8') > 60_000);

  // 1. Windows pwsh.exe 优先
  const winCalls = [];
  const winAdapter = await probeOsClipboardAdapter('win32', {
    execFileAsync: async (file) => {
      if (file === 'pwsh.exe') return { stdout: '7' };
      throw new Error('unexpected');
    },
    execWithStdin: async (file, args, stdinText) => {
      winCalls.push({ file, args, stdinBytes: Buffer.byteLength(String(stdinText ?? ''), 'utf8') });
      return '';
    }
  });
  assert.equal(winAdapter.kind, 'win32-pwsh');
  await winAdapter.write({ text: 'plain', html: bigHtml });
  assert.equal(winCalls[0].file, 'pwsh.exe');
  assert.ok(winCalls[0].args.join(' ').length < 600, 'Windows 命令行不得拼接 60KB 负载');
  assert.ok(winCalls[0].stdinBytes > 60_000, 'Windows 大富文本必须经 stdin 传递');

  // 2. Windows pwsh.exe 缺失时自动回退 powershell.exe
  const fallbackShell = await resolveWindowsPowerShell(async (file) => {
    if (file === 'pwsh.exe') throw new Error('ENOENT');
    return { stdout: '5' };
  });
  assert.equal(fallbackShell, 'powershell.exe');

  // 3. macOS 60KB 富文本通过临时文件 + JXA stdin 写入且用后立即清理临时文件
  let capturedTempPath = '';
  const darwinAdapter = await probeOsClipboardAdapter('darwin', {
    execWithStdin: async (file, args, stdinText) => {
      assert.equal(file, 'osascript');
      assert.ok(args.join(' ').length < 512, 'macOS osascript argv 不得包含整段 HTML hex');
      assert.match(String(stdinText), /NSPasteboardTypeHTML/);
      capturedTempPath = args[3];
      assert.ok(existsSync(capturedTempPath), '调用期间临时负载文件应存在');
      return '';
    }
  });
  await darwinAdapter.write({ text: 'plain', html: bigHtml });
  assert.ok(capturedTempPath.length > 0);
  assert.equal(existsSync(capturedTempPath), false, 'write 结束后必须清理临时文件');
});

test('batch 内非末步 click（_fastBatch=true）与 createReceiptTracker(null) 零报错通过', async () => {
  const clickedCoords = [];
  const clickedSelectors = [];
  const makeButtonLocator = (sel) => {
    const loc = {
      filter: () => loc,
      first: () => loc,
      count: async () => 1,
      isVisible: async () => true,
      waitFor: async () => {},
      scrollIntoViewIfNeeded: async () => {},
      boundingBox: async () => ({ x: 10, y: 20, width: 80, height: 32 }),
      click: async () => { clickedSelectors.push(sel); },
      evaluate: async () => ''
    };
    return loc;
  };
  const page = {
    url: () => 'http://127.0.0.1:3583/orders',
    title: async () => 'Order Inventory',
    isClosed: () => false,
    viewportSize: () => ({ width: 1280, height: 800 }),
    once: () => {},
    off: () => {},
    mouse: {
      move: async () => {},
      click: async (x, y) => { clickedCoords.push([x, y]); }
    },
    locator: (sel) => makeButtonLocator(sel),
    evaluate: async () => ({ hitSummary: 'button#submit-order' }),
    waitForTimeout: async () => {}
  };
  const session = {
    page,
    activeTabId: 'tab-1',
    tabs: new Map([['tab-1', page]]),
    console: [{ type: 'error', text: 'prior-err', page, ts: 1 }],
    network: [],
    dialogs: [],
    inflightRequests: new Set(),
    refs: new Map()
  };

  // 1. 直接验证 createReceiptTracker 与 finish 均可安全接收 null
  const nullTracker = createReceiptTracker(session, null);
  const nullReceipt = await nullTracker.finish(null);
  assert.equal(nullReceipt.consoleErrorsDelta, 0);
  assert.equal(nullReceipt.failedRequestsDelta, 0);

  // 2. batch 内连续非末步 click（坐标与选择器均触发 _fastBatch=true）不抛 TypeError 且正常执行完所有步骤
  const res = await handlers.batch({
    steps: [
      { op: 'click', x: 100, y: 120 },
      { op: 'click', selector: '#submit-order' },
      { op: 'assert_selector', selector: '#order-done', state: 'visible' }
    ]
  }, session);
  assert.match(res.text, /已完成批量操作 3 步/);
  assert.match(res.text, /1\. \[OK\]/);
  assert.match(res.text, /2\. \[OK\]/);
  assert.match(res.text, /3\. \[OK\]/);
  assert.deepEqual(clickedCoords, [[100, 120]]);
  assert.deepEqual(clickedSelectors, ['#submit-order']);
});
