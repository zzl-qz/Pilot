// Run from the checkout with the frontend dependencies and a local Chromium installed.
// No model, user profile, remote browser or Pilot server is involved.
import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import { createHash } from 'node:crypto';
import { once } from 'node:events';
import { existsSync, mkdirSync, mkdtempSync, readFileSync, writeFileSync } from 'node:fs';
import { createServer } from 'node:http';
import { basename, dirname, join, resolve } from 'node:path';
import { createInterface } from 'node:readline';
import { fileURLToPath } from 'node:url';

const root = resolve(dirname(fileURLToPath(import.meta.url)), '..');
const modules = join(root, 'pilot-web/frontend/node_modules');
assert.ok(existsSync(join(modules, 'playwright-core')), '请先安装 pilot-web/frontend 的依赖');
mkdirSync(join(root, 'target'), { recursive: true });
const output = mkdtempSync(join(root, 'target/browser-evidence-'));
const blocked = join(output, 'not-a-directory');
writeFileSync(blocked, '模拟截图无法写入');
const posts = [];
const timeline = [];
const captures = [];

const server = createServer((req, res) => {
  if (req.method === 'POST') {
    posts.push(req.url);
    res.writeHead(req.url === '/retry' ? 204 : 503).end();
    return;
  }
  const done = req.url === '/done';
  res.setHeader('Content-Type', 'text/html; charset=utf-8');
  res.end(`<!doctype html><html lang="zh"><meta charset="utf-8">
    <title>发布预览</title><link rel="icon" href="data:,">
    <style>
      *{box-sizing:border-box} body{margin:0;padding:28px 20px;background:#f3f5f8;color:#142a42;font:16px/1.6 sans-serif}
      main{max-width:580px;margin:6vh auto;background:white;border:1px solid #d7dfe8;padding:26px;border-radius:14px}
      h1{margin:8px 0;font-size:26px} small{color:#415c74} p{padding:12px 14px;background:#e7f0fa;border-radius:8px}
      button{font:inherit;color:white;background:#154793;border:0;border-radius:8px;padding:10px 20px}
      .failed{color:#8b1e22;background:#ffeded;width:120vw}.done{background:#d9f5e6;color:#0d5234}
    </style><main><small>发布预览 / 本地演示</small><h1>本周更新</h1>
    ${done ? '' : '<span hidden class="pending">等待发布</span>'}
    <p role="status" class="${done ? 'done' : 'pending'}">${done ? '已发布，版本 17' : '等待发布'}</p>
    ${done ? '' : '<button id="save">发布更新</button>'}</main>
    <script>
      const button = document.querySelector('button');
      if (button) button.onclick = async () => {
        const response = await fetch(button.id === 'save' ? '/save' : '/retry', {method:'POST'});
        if (response.ok) { location.assign('/done'); return; }
        console.error('本地发布失败');
        const status = document.querySelector('p');
        status.textContent = '发布失败，请重试';
        status.className = 'failed';
        button.id = 'retry';
        button.textContent = '重试发布';
      };
    </script></html>`);
});
server.listen(0, '127.0.0.1');
await once(server, 'listening');
const base = 'http://127.0.0.1:' + server.address().port;
const env = Object.fromEntries(Object.entries(process.env).filter(([key]) =>
  /^(PATH|HOME|TMP|TMPDIR|TEMP|WINDIR|SYSTEMROOT|USERPROFILE|LOCALAPPDATA|PROGRAMFILES(?:\(X86\))?|LANG|PLAYWRIGHT_BROWSERS_PATH|PILOT_BROWSER_PATH)$/i.test(key)));
const child = spawn(process.execPath, [join(root, 'pilot-core/src/main/resources/browser/browser-sidecar.mjs')], {
  cwd: output, stdio: ['pipe', 'pipe', 'inherit'], windowsHide: true,
  env: {
    ...env, NODE_PATH: modules, PILOT_BROWSER_HEADLESS: 'true', PILOT_BROWSER_PREFER_BUNDLED: 'false',
    PILOT_DESKTOP_ENDPOINT: join(output, 'no-desktop.json')
  }
});
const lines = createInterface({ input: child.stdout });
const closed = once(child, 'close');
let sequence = 0;

function send(op, args = {}) {
  const id = ++sequence;
  return new Promise((resolve, reject) => {
    const timer = setTimeout(() => finish(new Error('浏览器超时 ' + op)), 25000);
    const onClose = () => finish(new Error('浏览器进程已退出 ' + op));
    function finish(error, reply) {
      clearTimeout(timer);
      lines.off('line', onLine);
      lines.off('close', onClose);
      if (error) reject(error);
      else resolve(reply);
    }
    function onLine(line) {
      const reply = JSON.parse(line);
      if (reply.id !== id) return;
      timeline.push({ id, op, at: new Date().toISOString(), tabId: reply.tabId, url: reply.url,
        selector: args.selector, expectedText: args.text, observationFailed: reply.observationFailed,
        consoleErrors: reply.consoleErrors, failedRequests: reply.failedRequests, sensitive: reply.sensitive,
        summary: reply.layoutSummary || reply.text?.slice(0, 320), error: reply.error });
      finish(reply.ok ? null : new Error(op + ' ' + reply.error), reply);
    }
    lines.on('line', onLine);
    lines.once('close', onClose);
    child.stdin.write(JSON.stringify({ id, session: 'local-check', op, ...args }) + '\n');
  });
}

async function inspect(name, width, height, expectedPass) {
  const path = join(output, name + '.png');
  const reply = await send('inspect', { layout: true, observeAfter: true, observePath: path });
  const { layoutAudit, viewport } = JSON.parse(reply.text);
  assert.equal(reply.layoutPass, expectedPass, reply.text);
  assert.equal(layoutAudit.pass, expectedPass);
  assert.equal(reply.observationFailed, false);
  assert.match(reply.layoutSummary, /未做视觉核验/);
  assert.equal(reply.screenshot, path);
  const image = readFileSync(path);
  assert.equal(image.toString('hex', 0, 8), '89504e470d0a1a0a');
  assert.deepEqual([image.readUInt32BE(16), image.readUInt32BE(20)], [width, height]);
  assert.deepEqual([viewport.width, viewport.height], [width, height]);
  assert.ok(reply.tabId);
  if (captures.length) assert.equal(reply.tabId, captures[0].tabId);
  captures.push({ id: reply.id, tabId: reply.tabId, url: reply.url, viewport, layoutAudit,
    screenshot: basename(path), sha256: createHash('sha256').update(image).digest('hex'), visualReview: 'pending' });
  return reply;
}

let completed = false;
try {
  await send('probe');
  await send('navigate', { url: base + '/' });
  await send('resize', { width: 1280, height: 800 });
  for (const target of [{ text: '等待发布' }, { selector: '.pending' }]) {
    await assert.rejects(send('wait', { ...target, state: 'hidden', ms: 250 }), /hidden.*超时/);
    await send('wait', { ...target, state: 'visible', ms: 1500 });
  }
  await inspect('desktop', 1280, 800, true);
  await send('resize', { width: 390, height: 844 });
  await inspect('mobile', 390, 844, true);
  const click = await send('click', { selector: '#save', observeAfter: true, observePath: join(blocked, 'click.png') });
  assert.equal(click.observationFailed, true, click.text);
  assert.match(click.text, /不要重放/);
  await send('wait', { text: '发布失败，请重试' });
  await send('wait', { text: '等待发布', state: 'hidden', ms: 1500 });
  await send('wait', { text: '等待发布', state: 'attached', ms: 1500 });
  await assert.rejects(send('wait', { selector: '.pending', state: 'detached', ms: 250 }), /detached.*超时/);
  assert.deepEqual(posts, ['/save']);
  const failure = await inspect('failed', 390, 844, false);
  assert.ok(failure.consoleErrors >= 1 && failure.failedRequests === 1, failure.layoutSummary);
  assert.ok(captures.at(-1).layoutAudit.counts.overflow > 0);
  assert.deepEqual(posts, ['/save'], '复查不能重复提交');
  await send('click', { selector: '#retry' });
  await send('wait', { text: '已发布，版本 17' });
  await send('wait', { text: '等待发布', state: 'detached', ms: 1500 });
  const fixed = await inspect('corrected', 390, 844, true);
  assert.equal(fixed.url, base + '/done');
  assert.equal(fixed.failedRequests, 0);
  assert.equal(fixed.consoleErrors, 0);
  assert.deepEqual(posts, ['/save', '/retry']);
  const noShot = await send('inspect', { layout: true, observeAfter: true, observePath: join(blocked, 'inspect.png') });
  assert.equal(noShot.observationFailed, true);
  assert.equal(noShot.screenshot, undefined);
  assert.match(noShot.layoutSummary, /截图失败/);
  await send('navigate', { url: base + '/login' });
  const hiddenPath = join(output, 'sensitive.png');
  const hidden = await send('inspect', { layout: true, observeAfter: true, observePath: hiddenPath });
  assert.equal(hidden.sensitive, true);
  assert.equal(hidden.layoutPass, undefined);
  assert.equal(hidden.screenshot, undefined);
  assert.equal(existsSync(hiddenPath), false);
  assert.doesNotMatch(hidden.text, /layoutAudit|等待发布/);
  completed = true;
} finally {
  child.stdin.end();
  server.close();
  server.closeAllConnections();
  const timeout = setTimeout(() => child.kill(), 5000);
  await closed.finally(() => clearTimeout(timeout));
  const report = join(output, 'report.json');
  writeFileSync(report, JSON.stringify({ completed, platform: process.platform, posts, timeline, captures }, null, 2));
  console.log(report);
}
