import assert from 'node:assert/strict';
import test from 'node:test';

const calls = [];
let approvalAttempts = 0;

globalThis.window = {
  fetch: async (input, init = {}) => {
    const url = String(input);
    const method = String(init.method || 'GET').toUpperCase();
    calls.push({ url, method, accept: new Headers(init.headers || {}).get('accept') || '' });
    if (url === '/' && method === 'GET') {
      return new Response('<html>ok</html>', { status: 200, headers: { 'content-type': 'text/html' } });
    }
    if (url === '/api/approvals/call_restart_1' && method === 'POST') {
      approvalAttempts += 1;
      if (approvalAttempts === 1) {
        return new Response(
          JSON.stringify({
            message: '敏感权限控制接口需要有效的工作台会话令牌（请从 Pilot 工作台操作，或携带 X-Pilot-Control-Token）',
          }),
          { status: 403, headers: { 'content-type': 'application/json' } },
        );
      }
      return new Response(JSON.stringify({ ok: true }), {
        status: 200,
        headers: { 'content-type': 'application/json' },
      });
    }
    if (url === '/api/approvals/call_forbidden' && method === 'POST') {
      return new Response(JSON.stringify({ message: '该操作被工作区安全策略拒绝' }), {
        status: 403,
        headers: { 'content-type': 'application/json' },
      });
    }
    return new Response('{}', { status: 200 });
  },
  location: { origin: 'http://127.0.0.1:9999', pathname: '/', search: '', hash: '', href: 'http://127.0.0.1:9999/' },
  addEventListener: () => {},
  removeEventListener: () => {},
};
globalThis.document = { title: '', hidden: false, querySelector: () => null };

const { apiFetch } = await import('../src/api.js');

test('apiFetch 在服务端重启导致控制令牌 403 时自动通过 GET / 刷新 Cookie 并重试一次', async () => {
  calls.length = 0;
  approvalAttempts = 0;

  const res = await apiFetch('/api/approvals/call_restart_1', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ approved: true }),
  });

  assert.equal(res.status, 200);
  assert.equal(approvalAttempts, 2);
  assert.deepEqual(
    calls.map((c) => `${c.method} ${c.url}`),
    ['POST /api/approvals/call_restart_1', 'GET /', 'POST /api/approvals/call_restart_1'],
  );
  assert.equal(calls[1].accept, 'text/html');
});

test('apiFetch 对非控制令牌原因的普通 403 不做无意义刷新重试', async () => {
  calls.length = 0;
  const res = await apiFetch('/api/approvals/call_forbidden', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ approved: true }),
  });

  assert.equal(res.status, 403);
  assert.deepEqual(
    calls.map((c) => `${c.method} ${c.url}`),
    ['POST /api/approvals/call_forbidden'],
  );
});
