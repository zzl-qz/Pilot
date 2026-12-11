import assert from 'node:assert/strict';
import { EventEmitter } from 'node:events';
import { existsSync, mkdtempSync, readFileSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import test from 'node:test';

import {
  THROTTLE_PRESETS,
  createPerfHandlers,
  evaluateCwvRatings,
  gradeCoreWebVital,
  handleEmulateThrottle,
  handleHeapSnapshot,
  handleLighthouseAudit,
  handlePerfAudit
} from '../../main/resources/browser/actions-perf.mjs';

function createMockCdp(responder) {
  const emitter = new EventEmitter();
  const calls = [];
  return {
    calls,
    on: (ev, fn) => emitter.on(ev, fn),
    off: (ev, fn) => emitter.off(ev, fn),
    emit: (ev, payload) => emitter.emit(ev, payload),
    listenerCount: (ev) => emitter.listenerCount(ev),
    async send(method, params = {}) {
      calls.push({ method, params });
      return responder ? responder(method, params, emitter) : {};
    }
  };
}

function createMockPage({ url = 'http://localhost:5173/app', title = 'Demo App', evalResult = {} } = {}) {
  let evalIndex = 0;
  const results = Array.isArray(evalResult) ? evalResult : [evalResult];
  return {
    url: () => url,
    title: async () => title,
    isClosed: () => false,
    once: () => {},
    async evaluate() {
      const value = results[Math.min(evalIndex, results.length - 1)];
      evalIndex += 1;
      return typeof value === 'function' ? value() : value;
    }
  };
}

test('gradeCoreWebVital 与 evaluateCwvRatings 精确匹配 Google Core Web Vitals 阈值', () => {
  assert.equal(gradeCoreWebVital('lcp', 2500), 'good');
  assert.equal(gradeCoreWebVital('lcp', 2501), 'needs-improvement');
  assert.equal(gradeCoreWebVital('lcp', 4000), 'needs-improvement');
  assert.equal(gradeCoreWebVital('lcp', 4001), 'poor');

  assert.equal(gradeCoreWebVital('cls', 0.1), 'good');
  assert.equal(gradeCoreWebVital('cls', 0.25), 'needs-improvement');
  assert.equal(gradeCoreWebVital('cls', 0.26), 'poor');

  assert.equal(gradeCoreWebVital('inp', 200), 'good');
  assert.equal(gradeCoreWebVital('inp', 500), 'needs-improvement');
  assert.equal(gradeCoreWebVital('inp', 501), 'poor');

  assert.equal(gradeCoreWebVital('fcp', 1800), 'good');
  assert.equal(gradeCoreWebVital('fcp', 3000), 'needs-improvement');
  assert.equal(gradeCoreWebVital('fcp', 3001), 'poor');

  assert.equal(gradeCoreWebVital('ttfb', 800), 'good');
  assert.equal(gradeCoreWebVital('ttfb', 1800), 'needs-improvement');
  assert.equal(gradeCoreWebVital('ttfb', 1801), 'poor');

  assert.equal(gradeCoreWebVital('lcp', null), 'unknown');
  assert.equal(gradeCoreWebVital('lcp', -5), 'unknown');

  assert.deepEqual(
    evaluateCwvRatings({ lcpMs: 1200, cls: 0.15, inpMs: 650, fcpMs: 900, ttfbMs: null }),
    { lcp: 'good', cls: 'needs-improvement', inp: 'poor', fcp: 'good', ttfb: 'unknown' }
  );
});

test('handlePerfAudit 采集 CDP 性能指标、CWV 评级、诊断统计与可选 CDP Trace', async () => {
  const dir = mkdtempSync(join(tmpdir(), 'pilot-perf-audit-'));
  try {
    const cdp = createMockCdp((method, _params, emitter) => {
      if (method === 'Performance.getMetrics') {
        return {
          metrics: [
            { name: 'JSHeapUsedSize', value: 12_500_000 },
            { name: 'JSHeapTotalSize', value: 24_000_000 },
            { name: 'Nodes', value: 412 },
            { name: 'LayoutCount', value: 19 }
          ]
        };
      }
      if (method === 'Tracing.end') {
        emitter.emit('Tracing.dataCollected', { value: [{ name: 'Paint', ph: 'X', dur: 120 }] });
        emitter.emit('Tracing.tracingComplete', {});
      }
      return {};
    });
    const page = createMockPage({
      evalResult: {
        lcpMs: 1850.4,
        cls: 0.042,
        inpMs: 120,
        fcpMs: 920.2,
        ttfbMs: 310.7,
        domContentLoadedMs: 640,
        loadMs: 1450
      }
    });
    const ctx = {
      page,
      cdp,
      console: [{ type: 'error', text: 'boom', page, ts: 10 }],
      network: [{ status: 500, page, ts: 10 }, { status: 200, page, ts: 10 }]
    };

    const res = await handlePerfAudit(ctx, { trace: true, traceDurationMs: 5, evidenceDir: dir });
    assert.equal(res.ok, true);
    assert.equal(res.metrics.lcpMs, 1850.4);
    assert.equal(res.metrics.cls, 0.042);
    assert.equal(res.metrics.jsHeapUsedBytes, 12_500_000);
    assert.equal(res.metrics.nodes, 412);
    assert.equal(res.metrics.layoutCount, 19);
    assert.equal(res.metrics.consoleErrors, 1);
    assert.equal(res.metrics.failedRequests, 1);
    assert.equal(res.ratings.lcp, 'good');
    assert.equal(res.ratings.cls, 'good');
    assert.equal(res.ratings.ttfb, 'good');
    assert.ok(res.trace);
    assert.equal(res.trace.eventCount, 1);
    assert.equal(res.trace.truncated, false);
    assert.equal(existsSync(res.trace.path), true);
    const traceJson = JSON.parse(readFileSync(res.trace.path, 'utf8'));
    assert.equal(traceJson.traceEvents.length, 1);
    assert.equal(cdp.listenerCount('Tracing.dataCollected'), 0);
    assert.equal(JSON.parse(res.text).metrics.nodes, 412);
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});

test('handleLighthouseAudit 无官方 CLI 时执行内置 CDP 审计并明确标注 engine=builtin-cdp-audit', async () => {
  const cdp = createMockCdp((method) => {
    if (method === 'Performance.getMetrics') {
      return { metrics: [{ name: 'Nodes', value: 120 }] };
    }
    if (method === 'Accessibility.getFullAXTree') {
      return {
        nodes: [
          { role: { value: 'button' }, name: { value: '' } },
          { role: { value: 'link' }, name: { value: '文档' } },
          { role: { value: 'button' }, name: { value: '' } }
        ]
      };
    }
    return {};
  });
  const page = createMockPage({
    url: 'http://localhost:3000/dashboard',
    title: '',
    evalResult: [
      { lcpMs: 4500, cls: 0.3, inpMs: 120, fcpMs: 1100, ttfbMs: 200, loadMs: 4600 },
      {
        protocol: 'http:',
        hostname: 'localhost',
        lang: '',
        title: '',
        metaDescription: '',
        metaViewport: '',
        hasMain: false,
        h1Count: 0,
        hasDoctype: true,
        imgCount: 3,
        missingAlt: 2,
        emptyLinks: 1,
        unsafeBlank: 1,
        mixedContent: 0
      }
    ]
  });
  const ctx = {
    page,
    cdp,
    console: [{ type: 'error', text: 'TypeError', page, ts: 1 }],
    network: [{ status: 404, page, ts: 1 }]
  };

  const res = await handleLighthouseAudit(ctx, { forceBuiltin: true });
  assert.equal(res.ok, true);
  assert.equal(res.engine, 'builtin-cdp-audit');
  assert.match(res.note, /非官方 Lighthouse/);
  assert.ok(res.scores.performance < 80);
  assert.ok(res.scores.accessibility < 70);
  assert.ok(res.scores.bestPractices < 85);
  assert.ok(res.scores.seo < 60);
  const diagIds = new Set(res.diagnostics.map((d) => d.id));
  assert.ok(diagIds.has('cwv-lcp'));
  assert.ok(diagIds.has('image-alt'));
  assert.ok(diagIds.has('ax-unlabeled'));
  assert.ok(diagIds.has('console-errors'));
  assert.ok(diagIds.has('document-title'));
});

test('handleLighthouseAudit 在官方 Lighthouse 钩子可用时返回 engine=lighthouse', async () => {
  const page = createMockPage({ url: 'http://localhost:5173/' });
  const ctx = {
    page,
    cdp: createMockCdp(),
    runLighthouse: async () => ({
      scores: { performance: 96, accessibility: 98, bestPractices: 100, seo: 92 },
      diagnostics: []
    })
  };
  const res = await handleLighthouseAudit(ctx, {});
  assert.equal(res.ok, true);
  assert.equal(res.engine, 'lighthouse');
  assert.equal(res.scores.performance, 96);
});

test('handleHeapSnapshot 分片收集堆快照并在超出上限时安全截断', async () => {
  const dir = mkdtempSync(join(tmpdir(), 'pilot-heap-'));
  try {
    const cdp = createMockCdp((method, _params, emitter) => {
      if (method === 'HeapProfiler.takeHeapSnapshot') {
        emitter.emit('HeapProfiler.addHeapSnapshotChunk', { chunk: 'A'.repeat(600) });
        emitter.emit('HeapProfiler.addHeapSnapshotChunk', { chunk: 'B'.repeat(600) });
        emitter.emit('HeapProfiler.addHeapSnapshotChunk', { chunk: 'C'.repeat(600) });
      }
      return {};
    });
    const page = createMockPage();
    const res = await handleHeapSnapshot({ page, cdp }, { evidenceDir: dir, maxBytes: 1024 });
    assert.equal(res.ok, true);
    assert.equal(res.truncated, true);
    assert.equal(res.sizeBytes, 1024);
    assert.match(res.filename, /^heap-\d+\.heapsnapshot$/);
    assert.equal(readFileSync(res.path).length, 1024);
    assert.equal(cdp.listenerCount('HeapProfiler.addHeapSnapshotChunk'), 0);

    // 敏感页禁止采集堆快照
    const sensitivePage = createMockPage({ url: 'https://checkout.stripe.com/pay/cs_test' });
    await assert.rejects(() => handleHeapSnapshot({ page: sensitivePage, cdp }, { evidenceDir: dir }), /敏感/);
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});

test('handleEmulateThrottle 支持全量预设、CPU 倍速区间裁剪与状态持久化', async () => {
  const cdp = createMockCdp();
  const page = createMockPage();
  const session = {
    page,
    context: { newCDPSession: async () => cdp }
  };

  const r1 = await handleEmulateThrottle(session, { cpuRate: 99, networkPreset: 'slow-3g' });
  assert.equal(r1.ok, true);
  assert.equal(r1.cpuRate, 20);
  assert.equal(r1.networkPreset, 'slow-3g');
  assert.deepEqual(session.throttle, { cpuRate: 20, networkPreset: 'slow-3g' });
  assert.deepEqual(cdp.calls[0], { method: 'Emulation.setCPUThrottlingRate', params: { rate: 20 } });
  assert.deepEqual(cdp.calls[2], { method: 'Network.emulateNetworkConditions', params: THROTTLE_PRESETS['slow-3g'] });

  const r2 = await handleEmulateThrottle(session, { cpuRate: -2, networkPreset: 'offline' });
  assert.equal(r2.cpuRate, 1);
  assert.equal(r2.networkPreset, 'offline');
  assert.equal(cdp.calls.at(-1).params.offline, true);

  const handlers = createPerfHandlers({});
  const r3 = await handlers.emulate_throttle({ cpuRate: 4, networkPreset: 'fast-3g' }, session);
  assert.equal(r3.cpuRate, 4);
  assert.equal(r3.networkPreset, 'fast-3g');

  await assert.rejects(() => handleEmulateThrottle(session, { networkPreset: '5g-ultra' }), /不支持的网络节流预设/);
});
