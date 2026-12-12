import assert from 'node:assert/strict';
import test from 'node:test';
import { mkdtempSync, readFileSync, realpathSync, rmSync } from 'node:fs';
import { join } from 'node:path';
import { tmpdir } from 'node:os';

import {
  buildSubtreeHashes,
  fnv1a32,
  formatFoldHint,
  pickDeterministicReanchor,
  scoreReanchorCandidate,
  textSimilarity
} from '../../main/resources/browser/trimodal-anchor.mjs';
import {
  countBusinessInflight,
  isBusinessInflight,
  resilientEvaluate,
  resilientGoto
} from '../../main/resources/browser/settle-engine.mjs';
import {
  checkCdpCommandSafety,
  createReceiptTracker,
  executePageFetch,
  formatReceiptSummary,
  resolveSafeSavePath,
  runSandboxedBrowserScript
} from '../../main/resources/browser/script-runner.mjs';
import {
  buildWindowsCfHtml,
  computeMinimumJerkPath,
  nativePasteShortcut,
  transactionalPaste
} from '../../main/resources/browser/input-clipboard.mjs';
import {
  buildStealthUserAgentMetadata,
  normalizeStealthUserAgent,
  StealthCdpSession
} from '../../main/resources/browser/cdp-stealth-engine.mjs';

test('Tri-Modal 重锚定：同位置文本重渲染后高置信度唯一命中', () => {
  const expected = {
    role: 'button', tag: 'button', label: '提交审核', testId: 'submit-review',
    landmark: 'form:review', cx: 820, cy: 620, w: 96, h: 36
  };
  const candidates = [
    { index: 0, role: 'button', tag: 'button', label: '取消', testId: 'cancel-btn', landmark: 'form:review', cx: 700, cy: 620, w: 72, h: 36 },
    // 页面顶部插入横幅，按钮下移 48px 且文案微调为「提交审核中」
    { index: 1, role: 'button', tag: 'button', label: '提交审核', testId: 'submit-review', landmark: 'form:review', cx: 820, cy: 668, w: 96, h: 36 }
  ];
  const decision = pickDeterministicReanchor(expected, candidates);
  assert.ok(decision.match, '应确定性重锚定到偏移后的同一按钮');
  assert.equal(decision.match.index, 1);
  assert.ok(decision.score >= 0.9, `期望高置信度，实际 ${decision.score}`);
  assert.ok(decision.margin >= 0.3, `期望明显分差，实际 ${decision.margin}`);
  assert.equal(decision.ambiguous, false);
});

test('Tri-Modal 重锚定：同列相邻双相似按钮 Margin 不足时严格判歧义拒绝乱点', () => {
  const expected = { role: 'button', tag: 'button', label: '删除', landmark: 'main', cx: 600, cy: 300, w: 60, h: 30 };
  const candidates = [
    { index: 0, role: 'button', tag: 'button', label: '删除', landmark: 'main', cx: 600, cy: 290, w: 60, h: 30 },
    { index: 1, role: 'button', tag: 'button', label: '删除', landmark: 'main', cx: 600, cy: 310, w: 60, h: 30 }
  ];
  const decision = pickDeterministicReanchor(expected, candidates);
  assert.equal(decision.match, null, '两个几乎对称的同类按钮绝不能盲猜重锚定');
  assert.equal(decision.ambiguous, true);
});

test('Tri-Modal 重锚定：跨角色硬排斥与无强锚点文本替换防误点', () => {
  const expected = { role: 'button', tag: 'button', label: '保存草稿', cx: 400, cy: 200, w: 88, h: 32 };
  const linkAtSameSpot = { role: 'link', tag: 'a', label: '保存草稿', cx: 400, cy: 200, w: 88, h: 32 };
  const diffLabelAtSameSpot = { role: 'button', tag: 'button', label: '彻底销毁账户', cx: 400, cy: 200, w: 88, h: 32 };
  assert.equal(scoreReanchorCandidate(expected, linkAtSameSpot), 0);
  assert.ok(scoreReanchorCandidate(expected, diffLabelAtSameSpot) < 0.6);
  assert.ok(textSimilarity('保存草稿', '保存草稿') === 1);
});

test('Tri-Modal Merkle 子树哈希与视口折叠提示', () => {
  const h1 = buildSubtreeHashes([{ frame: 'main', landmark: 'nav', ref: 'e1', role: 'link', label: '首页' }]);
  const h2 = buildSubtreeHashes([{ frame: 'main', landmark: 'nav', ref: 'e1', role: 'link', label: '设置' }]);
  assert.notEqual(h1['main::nav'], h2['main::nav']);
  assert.equal(fnv1a32('pilot'), fnv1a32('pilot'));

  const hint = formatFoldHint({ scroll: { y: 0, viewportHeight: 800, height: 2200 }, offscreenInteractive: 18 });
  assert.match(hint, /下方还有 1400px/);
  assert.match(hint, /18 个视口外可交互节点/);
  assert.equal(formatFoldHint({ scroll: { y: 0, viewportHeight: 800, height: 2200 }, scope: 'full_page' }), '');
});

test('5 信号收敛引擎：过滤埋点/心跳/长连接，仅统计短周期业务请求', () => {
  const now = 100_000;
  const map = new Map([
    ['r1', { type: 'fetch', url: 'http://127.0.0.1:8080/api/orders', startedAt: now - 400 }],
    ['r2', { type: 'fetch', url: 'https://www.google-analytics.com/g/collect', startedAt: now - 200 }],
    ['r3', { type: 'fetch', url: 'http://127.0.0.1:5173/__vite_ping', startedAt: now - 100 }],
    ['r4', { type: 'eventsource', url: 'http://127.0.0.1:8080/api/stream', startedAt: now - 100 }],
    ['r5', { type: 'xhr', url: 'http://127.0.0.1:8080/api/longpoll', startedAt: now - 12_000 }]
  ]);
  assert.equal(isBusinessInflight(map.get('r1'), now), true);
  assert.equal(isBusinessInflight(map.get('r2'), now), false);
  assert.equal(countBusinessInflight(map, now), 1);
  assert.equal(map.has('r5'), false, '超时长连接应被惰性清理');
});

test('5 信号收敛引擎：resilientGoto 超时自动 stopLoading 保留旧文档并返回结构化错误', async () => {
  let stopCalled = 0;
  const fakePage = {
    url: () => 'http://127.0.0.1:3000/previous',
    goto: async () => { throw new Error('page.goto: Timeout 1000ms exceeded'); },
    evaluate: async (expr) => { if (expr === 'window.stop()') stopCalled += 1; }
  };
  await assert.rejects(
    () => resilientGoto(fakePage, 'http://127.0.0.1:3000/hang', null, { timeoutMs: 1000 }),
    (err) => err.code === 'PILOT_PAGE_UNRESPONSIVE' && err.stopped === true && err.currentUrl === 'http://127.0.0.1:3000/previous'
  );
  assert.ok(stopCalled >= 1);
});

test('5 信号收敛引擎：resilientEvaluate 超时标记 executionStopped 与 mayHaveLateEffects', async () => {
  const fakePage = {
    evaluate: (arg) => arg === 'window.stop()' ? Promise.resolve() : new Promise(() => {})
  };
  await assert.rejects(
    () => resilientEvaluate(fakePage, 'while(true){}', undefined, null, { timeoutMs: 500 }),
    (err) => err.code === 'PILOT_EVAL_TIMEOUT' && err.mayHaveLateEffects === true
  );
});

test('CDP 安全守卫：拦下整档清空 cookies/cache、禁止 sessionId 注入与危险命令', () => {
  assert.match(checkCdpCommandSafety('Network.clearBrowserCookies'), /已拦截整档破坏性命令/);
  assert.match(checkCdpCommandSafety('Network.clearBrowserCache'), /已拦截整档破坏性命令/);
  assert.match(checkCdpCommandSafety('Storage.clearCookies', {}), /browserContextId/);
  assert.equal(checkCdpCommandSafety('Storage.clearCookies', { browserContextId: 'ctx-1' }), null);
  assert.equal(checkCdpCommandSafety('Storage.clearDataForOrigin', { origin: 'http://127.0.0.1:3000' }), null);
  assert.match(checkCdpCommandSafety('Page.reload', { sessionId: 'bad' }), /sessionId/);
  assert.match(checkCdpCommandSafety('Browser.close'), /禁止调用/);
  assert.equal(checkCdpCommandSafety('Network.clearBrowserCookies', {}, { allowProfileClear: true }), null);
});

test('单轮脚本沙箱：隔离 Node 宿主权限、支持多步编排、日志采集与 Stop 即时抢占', async () => {
  const calls = [];
  const fakePage = {
    async click(ref) { calls.push(['click', ref]); return { ok: true }; },
    async fill(ref, value) { calls.push(['fill', ref, value]); return { ok: true }; }
  };
  const out = await runSandboxedBrowserScript({
    script: `
      await page.fill('e1', 'pilot');
      await page.click('e2');
      console.log('hasProcess=', typeof process, 'hasRequire=', typeof require);
      return { done: true, steps: 2 };
    `,
    task: { spaceId: 's1' },
    page: fakePage
  });
  assert.equal(out.ok, true);
  assert.deepEqual(calls, [['fill', 'e1', 'pilot'], ['click', 'e2']]);
  assert.match(out.text, /hasProcess= undefined hasRequire= undefined/);
  assert.deepEqual(out.result, { done: true, steps: 2 });

  // Stop 抢占中断正在等待中的脚本
  let aborted = false;
  setTimeout(() => { aborted = true; }, 60);
  await assert.rejects(
    () => runSandboxedBrowserScript({
      script: 'await sleep(5000); return "unreachable";',
      task: {},
      page: fakePage,
      isAborted: () => aborted
    }),
    (err) => err.code === 'PILOT_SCRIPT_ABORTED'
  );

  // 阻断通过宿主对象/Promise/Error 的 constructor 链逃逸到宿主 Function/process
  const boomPage = {
    ...fakePage,
    async fail() { throw new Error('boom'); }
  };
  const escapeOut = await runSandboxedBrowserScript({
    script: `
      const u = new URL('https://example.com/a?b=1');
      let errEscapeBlocked = false;
      try {
        await page.fail();
      } catch (e) {
        try {
          e.constructor.constructor('return process')();
        } catch (_blocked) {
          errEscapeBlocked = true;
        }
      }
      let promiseEscapeBlocked = false;
      try {
        page.click('e1').constructor.constructor('return process')();
      } catch (_blocked) {
        promiseEscapeBlocked = true;
      }
      return {
        taskCtor: typeof task.constructor,
        pageClickCtor: typeof page.click.constructor,
        urlCtor: typeof u.constructor,
        urlHost: u.hostname,
        errEscapeBlocked,
        promiseEscapeBlocked
      };
    `,
    task: { spaceId: 's1' },
    page: boomPage
  });
  assert.deepEqual(escapeOut.result, {
    taskCtor: 'undefined',
    pageClickCtor: 'undefined',
    urlCtor: 'undefined',
    urlHost: 'example.com',
    errEscapeBlocked: true,
    promiseEscapeBlocked: true
  });
});

test('Action Receipts 与 page.fetch saveAs 路径白名单校验', async () => {
  const listeners = new Set();
  const popup = { url: () => 'http://127.0.0.1:3000/popup', title: async () => '弹出页', isClosed: () => false };
  const current = {
    page: { url: () => 'http://127.0.0.1:3000/start', isClosed: () => false },
    context: { on: (_e, fn) => listeners.add(fn), off: (_e, fn) => listeners.delete(fn) },
    tabs: new Map([['tab-2', popup]]),
    dialogs: []
  };
  const tracker = createReceiptTracker(current, { consoleErrors: 0, failedRequests: 0 });
  for (const fn of listeners) fn(popup);
  current.dialogs.push({ type: 'confirm', message: '确认提交？', handled: 'accepted' });
  const receipt = await tracker.finish({ reanchored: { from: 'e3', score: 0.93 }, afterConsoleErrors: 1, afterFailedRequests: 0 });
  assert.equal(receipt.popups.length, 1);
  assert.equal(receipt.popups[0].tabId, 'tab-2');
  assert.equal(receipt.dialog.type, 'confirm');
  const summary = formatReceiptSummary(receipt);
  assert.match(summary, /重锚定/);
  assert.match(summary, /弹出新标签/);
  assert.match(summary, /对话框/);

  const root = mkdtempSync(join(tmpdir(), 'pilot-fetch-test-'));
  const realRoot = realpathSync(root);
  try {
    const okPath = resolveSafeSavePath(join(root, 'sub', 'img.bin'), [root]);
    assert.ok(okPath.startsWith(realRoot));
    const relPath = resolveSafeSavePath('sub/rel.bin', [root]);
    assert.ok(relPath.startsWith(realRoot));
    assert.throws(() => resolveSafeSavePath('/etc/passwd', [root]), /超出允许范围/);
    assert.throws(() => resolveSafeSavePath('../escape.bin', [root]), /超出允许范围/);
    const fetchPage = {
      evaluate: async () => ({
        ok: true, status: 200, statusText: 'OK', url: 'http://127.0.0.1:3000/file.bin',
        headers: { 'content-type': 'application/octet-stream' },
        base64: Buffer.from('PILOT-BIN').toString('base64'),
        sizeBytes: 9
      })
    };
    const res = await executePageFetch(fetchPage, '/file.bin', { saveAs: join(root, 'out.bin') }, [root]);
    assert.equal(res.sizeBytes, 9);
    assert.equal(readFileSync(join(root, 'out.bin'), 'utf8'), 'PILOT-BIN');
  } finally {
    rmSync(root, { recursive: true, force: true });
  }
});

test('物理拟真轨迹与事务型原生剪贴板（含异常后必定还原用户原剪贴板）', async () => {
  const path = computeMinimumJerkPath(100, 100, 500, 300, { steps: 8 });
  assert.equal(path.length, 8);
  assert.deepEqual(path[path.length - 1], { x: 500, y: 300 });
  assert.equal(nativePasteShortcut('darwin'), 'Meta+v');
  assert.equal(nativePasteShortcut('win32'), 'Control+v');
  assert.equal(nativePasteShortcut('linux'), 'Control+v');
  const cf = buildWindowsCfHtml('<b>Pilot</b>');
  assert.match(cf, /^Version:0\.9\r\nStartHTML:\d{10}\r\nEndHTML:\d{10}\r\n/);
  assert.ok(cf.includes('<!--StartFragment--><b>Pilot</b><!--EndFragment-->'));

  let board = { text: '用户原来的剪贴板内容', html: '' };
  const pressed = [];
  const desktopClipboard = {
    read: async () => ({ ...board }),
    write: async (next) => { board = { ...next }; },
    restore: async (saved) => { board = { ...saved }; }
  };
  const res = await transactionalPaste({
    page: { keyboard: { press: async (k) => pressed.push(k) } },
    text: '新粘贴文本',
    html: '<strong>新粘贴文本</strong>',
    desktopClipboard,
    platform: 'darwin'
  });
  assert.equal(res.mode, 'electron-native-clipboard');
  assert.equal(res.restoredClipboard, true);
  assert.deepEqual(pressed, ['Meta+v']);
  assert.equal(board.text, '用户原来的剪贴板内容', '粘贴后必须原样还原用户剪贴板');
});

test('自研零 Runtime.enable 隐身 CDP 适配层：隔离世界求值、阻止主世界 Runtime.enable 与 UA 去指纹', async () => {
  assert.equal(
    normalizeStealthUserAgent('Mozilla/5.0 HeadlessChrome/136.0.0.0 Electron/45.2.1 Safari/537.36'),
    'Mozilla/5.0 Chrome/136.0.0.0 Safari/537.36'
  );
  const meta = buildStealthUserAgentMetadata('Mozilla/5.0 Chrome/136.0.7103.48 Safari/537.36', 'darwin');
  assert.equal(meta.platform, 'macOS');
  assert.ok(meta.brands.some((b) => b.brand === 'Google Chrome' && b.version === '136'));

  const sent = [];
  const fakeCdp = {
    listeners: new Map(),
    on(event, fn) { this.listeners.set(event, fn); },
    async send(method, params) {
      sent.push([method, params]);
      if (method === 'Page.getFrameTree') return { frameTree: { frame: { id: 'F1' } } };
      if (method === 'Page.createIsolatedWorld') return { executionContextId: 42 };
      if (method === 'Runtime.evaluate') return { result: { value: { ok: true, ctx: params.contextId } } };
      return {};
    },
    async detach() {}
  };
  const fakePage = { isClosed: () => false, once: () => {} };
  const fakeContext = { newCDPSession: async () => fakeCdp };
  const stealth = new StealthCdpSession(fakePage, fakeContext);

  const val = await stealth.evaluateIsolated('({ ok: true })');
  assert.deepEqual(val, { ok: true, ctx: 42 });
  assert.equal(sent.some(([m]) => m === 'Runtime.enable'), false, '隐身模式下绝不能调用 Runtime.enable');

  await assert.rejects(() => stealth.sendCdp('Runtime.enable'), /Stealth 隐身模式/);
  await stealth.sendCdp('pilotStealth.disable');
  await stealth.sendCdp('Runtime.enable');
  assert.equal(stealth.runtimeEnabled, true);
  await stealth.sendCdp('pilotStealth.enable');
  assert.equal(stealth.runtimeEnabled, false);
});
