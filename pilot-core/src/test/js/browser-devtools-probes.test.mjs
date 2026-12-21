// 已遵守 Clean Code 规范版本：v1.0
import assert from 'node:assert/strict';
import test from 'node:test';

import {
  INSPECT_ELEMENT_FN, MAX_NETWORK_DETAIL_TOTAL_CHARS, formatNetworkDetail,
  normalizeElementProbe, sanitizeNetworkHeaders
} from '../../main/resources/browser/devtools-probes.mjs';
import { handlers } from '../../main/resources/browser/browser-sidecar.mjs';

const REQUEST_HEADERS_SAMPLE = {
  'Content-Type': 'application/json', Authorization: 'Bearer super-secret-bearer-token-value',
  Cookie: 'JSESSIONID=top-secret-session-cookie', 'X-Auth-Token': 'custom-token-abc123',
  'X-API-Key': 'secret-api-key-value', 'X-Request-Id': 'trace-9527',
  Referer: 'http://user:pass@192.168.1.130:8008/checkout?token=ref-secret'
};
const RESPONSE_HEADERS_SAMPLE = {
  'Content-Type': 'application/json', 'Set-Cookie': 'session=very-secret-cookie; HttpOnly',
  'X-CSRF-Token': 'csrf-secret-xyz', 'X-Trace-Id': 'srv-trace-88'
};
const FORBIDDEN_SECRETS = [
  'super-secret-bearer-token-value', 'top-secret-session-cookie', 'custom-token-abc123',
  'secret-api-key-value', 'very-secret-cookie', 'csrf-secret-xyz', 'tok_secret_999',
  'ref-secret', 'signatureSecret123456', 'sk-supersecretapikey1234567890'
];

function buildSensitiveNetworkEntry(page) {
  const hugeBody = JSON.stringify({
    token: 'eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9.eyJzdWIiOiIxMjM0NTY3ODkwIn0.signatureSecret123456',
    apiKey: 'sk-supersecretapikey1234567890', payload: 'A'.repeat(12000)
  });
  const entry = {
    id: 'req-7', method: 'POST', status: 500, durationMs: 42, type: 'fetch', failure: null, page, ts: Date.now(),
    url: 'http://192.168.1.130:8008/api/v1/orders?page=1&access_token=tok_secret_999',
    contentType: 'application/json; charset=utf-8', responseBody: '', bodyPreview: '',
    requestHeaders: REQUEST_HEADERS_SAMPLE, responseHeaders: RESPONSE_HEADERS_SAMPLE
  };
  entry.__bodyPromise = new Promise((resolve) => {
    setTimeout(() => { entry.responseBody = hugeBody; entry.__bodyPromise = null; resolve(); }, 15);
  });
  return entry;
}

test('network_detail 与 network(requestId) 强制脱敏凭据并等待未决响应体', async () => {
  const page = { url: () => 'http://192.168.1.130:8008/orders', isClosed: () => false };
  const session = { id: 'dev-lan', page, console: [], network: [buildSensitiveNetworkEntry(page)] };
  assert.match((await handlers.network({}, session)).text, /\[req-7\] POST/);
  const detailReply = await handlers.network_detail({ requestId: 'req-7', maxBodyChars: 600 }, session);
  const aliasReply = await handlers.network({ requestId: 'req-7', maxBodyChars: 600 }, session);
  assert.equal(detailReply.text, aliasReply.text);
  assert.ok(detailReply.text.length <= MAX_NETWORK_DETAIL_TOTAL_CHARS);
  const parsed = JSON.parse(detailReply.text);
  assert.equal(parsed.requestHeaders.authorization, '[已遮挡]');
  assert.equal(parsed.requestHeaders.cookie, '[已遮挡]');
  assert.equal(parsed.responseHeaders['set-cookie'], '[已遮挡]');
  assert.equal(parsed.requestHeaders['x-request-id'], 'trace-9527');
  assert.equal(parsed.bodyTruncated, true);
  for (const secret of FORBIDDEN_SECRETS) {
    assert.equal(detailReply.text.includes(secret), false, `敏感凭据泄漏: ${secret}`);
  }
});

test('network_detail 严格遵守总输出上限与请求头脱敏', () => {
  const hugeHeaders = Object.fromEntries(Array.from({ length: 40 }, (_, index) => [`x-h-${index}`, 'V'.repeat(400)]));
  const capped = formatNetworkDetail({
    id: 'req-big', method: 'GET', url: 'http://192.168.1.130:8008/' + 'p'.repeat(500), status: 200,
    requestHeaders: hugeHeaders, responseHeaders: hugeHeaders, responseBody: 'B'.repeat(10000)
  }, { maxBodyChars: 2000, maxTotalChars: 2000 });
  assert.ok(capped.text.length <= 2000);
  assert.deepEqual(
    sanitizeNetworkHeaders({ Cookie: 'a=1', Authorization: 'Basic dXNlcjpwYXNz', Accept: 'application/json' }),
    { accept: 'application/json', authorization: '[已遮挡]', cookie: '[已遮挡]' }
  );
});

test('network_detail 处理未知 ID 并对敏感支付页隐藏详情', async () => {
  const page = { url: () => 'http://192.168.1.130:8008/orders', isClosed: () => false };
  const missingReply = await handlers.network_detail({ requestId: 'req-404' },
    { id: 's1', page, console: [], network: [] });
  assert.match(missingReply.text, /未找到编号为 req-404/);
  const payPage = { url: () => 'https://checkout.stripe.com/c/pay/cs_123', isClosed: () => false };
  const hiddenReply = await handlers.network_detail({ requestId: 'req-7' },
    { id: 'pay', page: payPage, console: [], network: [] });
  assert.equal(hiddenReply.sensitive, true);
  assert.match(hiddenReply.text, /已隐藏网络请求详情/);
});

const VISIBLE_STYLE_MAP = {
  display: 'inline-flex', visibility: 'visible', opacity: '1', position: 'relative',
  color: 'rgb(255, 255, 255)', 'background-color': 'rgb(37, 99, 235)',
  'font-size': '14px', 'z-index': '10', overflow: 'hidden', 'text-overflow': 'ellipsis'
};
const HIDDEN_STYLE_MAP = {
  display: 'block', visibility: 'hidden', 'overflow-x': 'auto', 'overflow-y': 'hidden'
};

test('INSPECT_ELEMENT_FN 精确计算可见元素几何框与样式', () => {
  const prevGetComputedStyle = globalThis.getComputedStyle;
  globalThis.getComputedStyle = (element) => element.__style;
  try {
    const visibleEl = {
      tagName: 'BUTTON', getAttribute: (name) => (name === 'data-pilot-ref' ? 'e4' : null),
      getBoundingClientRect: () => ({ x: 120.456, y: 240.123, width: 160.5, height: 42 }),
      __style: { getPropertyValue: (css) => VISIBLE_STYLE_MAP[css] ?? '' }
    };
    assert.deepEqual(INSPECT_ELEMENT_FN(visibleEl), {
      tag: 'button', ref: 'e4', x: 120.46, y: 240.12, width: 160.5, height: 42, visible: true,
      display: 'inline-flex', position: 'relative', color: 'rgb(255, 255, 255)',
      backgroundColor: 'rgb(37, 99, 235)', fontSize: '14px', zIndex: '10',
      overflow: 'hidden', textOverflow: 'ellipsis'
    });
  } finally {
    globalThis.getComputedStyle = prevGetComputedStyle;
  }
});

test('INSPECT_ELEMENT_FN 识别隐藏元素并合成双轴 overflow', () => {
  const prevGetComputedStyle = globalThis.getComputedStyle;
  globalThis.getComputedStyle = (element) => element.__style;
  try {
    const hiddenEl = {
      tagName: 'DIV', getAttribute: () => 'e9',
      getBoundingClientRect: () => ({ x: 0, y: 0, width: 100, height: 20 }),
      __style: { getPropertyValue: (css) => HIDDEN_STYLE_MAP[css] ?? '' }
    };
    assert.equal(INSPECT_ELEMENT_FN(hiddenEl).visible, false);
    assert.equal(INSPECT_ELEMENT_FN(hiddenEl).overflow, 'auto hidden');
  } finally {
    globalThis.getComputedStyle = prevGetComputedStyle;
  }
});

const SAMPLE_PROBE = {
  tag: 'a', ref: 'e5', x: 12, y: 34, width: 96, height: 28, visible: true, display: 'block',
  position: 'sticky', color: 'rgb(17, 24, 39)', backgroundColor: 'rgba(0, 0, 0, 0)',
  fontSize: '16px', zIndex: '20', overflow: 'hidden', textOverflow: 'ellipsis'
};
const PROBE_FIELDS = [
  'x', 'y', 'width', 'height', 'visible', 'display', 'position',
  'color', 'backgroundColor', 'fontSize', 'zIndex', 'overflow', 'textOverflow'
];

test('handlers.inspect_element 返回全量只读字段并拒绝任意脚本与敏感页', async () => {
  const mockLocator = {
    first: () => mockLocator, filter: () => mockLocator,
    evaluate: async (fn) => (fn === INSPECT_ELEMENT_FN ? SAMPLE_PROBE : { ok: true, offscreen: false, occludedBy: '' })
  };
  const page = {
    url: () => 'http://192.168.1.130:8008/dashboard', title: async () => 'Dashboard',
    isClosed: () => false, locator: () => mockLocator
  };
  const session = { id: 'probe-s1', page, console: [], network: [], refFrames: {}, refFingerprints: {} };
  const parsed = JSON.parse((await handlers.inspect_element({ ref: 'e5' }, session)).text);
  for (const field of PROBE_FIELDS) assert.ok(Object.hasOwn(parsed, field), `缺少字段: ${field}`);
  assert.equal(parsed.hitTest.ok, true);
  await assert.rejects(() => handlers.inspect_element({ ref: 'e5', expression: 'alert(1)' }, session), /纯只读探针/);
  await assert.rejects(() => handlers.inspect_element({ ref: 'e5', script: 'return 1' }, session), /纯只读探针/);
  const authSession = { ...session, page: { ...page, url: () => 'https://accounts.google.com/signin' } };
  assert.equal((await handlers.inspect_element({ ref: 'e5' }, authSession)).sensitive, true);
  assert.equal(normalizeElementProbe({ x: '10', y: NaN, visible: 0 }, { fallbackRef: 'e1' }).x, 10);
});
