// 判定只使用实际工具完成事件和工作区外保存的独立断言，不读取模型的完成声明。
import { spawnSync } from 'node:child_process';

const normalize = value => value?.replaceAll('\\', '/').replace(/^\.\//, '');
const editTools = new Set(['create_file', 'edit_file']);

function completedSteps(events, commands, command) {
  const calls = new Map(), steps = [];
  for (const { type, payload, sequence, runId } of events) {
    const key = JSON.stringify([runId, payload.callId]);
    if (type === 'tool.started') {
      calls.set(key, payload);
      continue;
    }
    if (type !== 'tool.completed') continue;
    const start = calls.get(key);
    calls.delete(key);
    if (!start) continue;
    const summary = payload.resultSummary ?? '';
    const path = normalize(start.summary?.match(/^path=(.+)$/)?.[1]);
    if (start.name === 'run_command') {
      const id = summary.match(/任务ID[:：]\s*([\w-]+)/)?.[1];
      const run = id && commands.find(c => c.taskId === id && c.command === command);
      const kind = run?.status === 'COMPLETED' && run.exitCode === 0 ? 'green'
        : run?.status === 'FAILED' && run.exitCode === 1 ? 'red' : 'unverified';
      steps.push({ sequence, kind, runId });
    } else if (editTools.has(start.name) && /^已(?:修改|创建) /.test(summary)) {
      steps.push({ sequence, kind: 'write', tool: start.name, path, runId });
    } else if (start.name === 'read_file' && /^(?:\s*\d+\s*\||文件未变化，沿用刚才读过的)/.test(summary)) {
      steps.push({ sequence, kind: 'read', path, runId });
    } else if (start.name === 'read_file' && path === 'src/pricing.js' && /^ERROR: 文件不存在/.test(summary)) {
      steps.push({ sequence, kind: 'missing' });
    }
  }
  return steps;
}

export function trialEvidence({ task, events, commands, command, compacted, prompt, investigation, steering, followup }) {
  const steps = completedSteps(events, commands, command);
  const writes = steps.filter(s => s.kind === 'write');
  const firstWrite = writes[0]?.sequence ?? null;
  const lastWrite = writes.at(-1)?.sequence ?? null;
  const green = steps.findLast(s => s.kind === 'green')?.sequence ?? null;
  const red = steps.find(s => s.kind === 'red')?.sequence ?? null;
  const lastCheck = steps.findLast(s => ['green', 'red', 'unverified'].includes(s.kind));
  const verified = lastWrite !== null && green > lastWrite && lastCheck?.kind === 'green';
  const result = { firstWrite, lastWrite, red, green, lastCheck: lastCheck?.kind ?? null, covered: verified };
  if (task === 'frontend') {
    result.covered &&= red !== null && red < firstWrite && writes.some(w => w.path === 'src/form.js');
  }
  if (task === 'recovery') {
    result.missing = steps.find(s => s.kind === 'missing')?.sequence ?? null;
    result.covered &&= result.missing !== null && writes.some(w => w.tool === 'create_file'
      && w.path === 'src/pricing.js' && w.sequence > result.missing);
  }
  if (task === 'long') {
    const start = input => events.find(e => e.type === 'run.started' && e.payload.input === input);
    const sample = start(prompt), research = start(investigation), implementation = start(followup);
    result.steer = events.find(e => e.type === 'run.steered' && e.runId === research?.runId
      && e.payload.input === steering)?.sequence ?? null;
    result.compact = events.findLast(e => e.type === 'context.compacted' && e.sequence > result.steer
      && e.sequence < implementation?.sequence)?.sequence ?? null;
    result.implement = implementation?.sequence ?? null;
    const read = (phase, path, end) => steps.find(s => s.kind === 'read' && s.path === path
      && s.runId === phase?.runId && s.sequence > phase?.sequence && s.sequence < end)?.sequence ?? null;
    result.sampleRead = read(sample, 'examples.md', research?.sequence);
    result.sourceRead = read(research, 'src/outline.js', result.compact);
    result.testRead = read(research, 'test/outline.test.js', result.compact);
    const runs = [sample, research, implementation].map(e => e?.runId);
    result.covered &&= compacted === true && runs.every(Boolean) && new Set(runs).size === 3
      && result.steer > research.sequence && result.compact !== null && firstWrite > result.implement
      && result.sampleRead !== null && result.sourceRead !== null && result.testRead !== null
      && writes.every(s => s.runId === implementation.runId) && lastCheck.runId === implementation.runId;
  }
  return result;
}

// 单独进程运行候选实现。与题面测试使用相同 Node 权限，仅允许读取隔离验收目录。
function behavioralProbe(task) {
  const assert = require('node:assert/strict');
  const items = [{ name: '甲', priceCents: 751, quantity: 2 }, { name: '乙', priceCents: 99, quantity: 1 }];
  if (task === 'cross') {
    // 先替换共享模块，随后加载调用方，兼容顶层解构导入。
    const shared = require('./src/money.js');
    assert.equal(shared.formatCents(1601), '¥16.01');
    require.cache[require.resolve('./src/money.js')].exports = { ...shared, formatCents: n => 'shared-' + n };
    assert.equal(require('./src/invoice.js').invoiceTotal({ items }), 'shared-1601');
    assert.equal(require('./src/receipt.js').receiptTotal({ items }), 'shared-1601');
  } else if (task === 'frontend') {
    const { renderForm, renderStyles } = require('./src/form.js');
    const fields = [{ name: 'email', label: '邮箱' }, { name: 'nickname', label: '昵称', error: '不能为空' }];
    return { css: renderStyles(), failed: renderForm(fields, 'failed'), pending: renderForm(fields, 'pending'),
      saved: renderForm(fields, 'saved') };
  } else if (task === 'single') {
    assert.equal(require('./src/pricing.js').orderTotalCents(items, 0.15), Math.round(1601 * 0.85 * 1.08));
  } else if (task === 'chinese') {
    const { formatTotal } = require('./src/ledger.js');
    assert.equal(formatTotal(items, 0.15, 0.08, 2000), '¥26.70');
    assert.equal(formatTotal(items, 0, 0, 1601), '¥16.01');
  } else if (task === 'recovery') {
    assert.equal(require('./src/app.js').renderBill(items), '甲: 1502 分\n乙: 99 分');
  } else if (task === 'long') {
    const { outline } = require('./src/outline.js');
    const text = ['# 甲', '', '\x60\x60\x60js', '# 忽略', '\x60\x60\x60', '### 乙'].join('\n');
    assert.deepEqual(outline(text), [{ level: 1, text: '甲', line: 1 }, { level: 3, text: '乙', line: 6 }]);
  } else assert.fail('任务未登记');
  return true;
}

async function launchChrome(env) {
  const { chromium } = await import('../../pilot-web/frontend/node_modules/playwright-core/index.mjs');
  const options = { env, headless: true, chromiumSandbox: true, timeout: 8000 };
  try {
    return await chromium.launch(options);
  } catch {
    return chromium.launch({ ...options, channel: 'chrome' });
  }
}

async function verifyForm(forms, env) {
  let browser;
  try {
    browser = await launchChrome(env);
  } catch {
    return { passed: null, reason: '无法启动隔离 Chromium，未验证前端交互' };
  }
  const observed = { browser: browser.version(), passed: false, stage: 'render' };
  try {
    const page = await browser.newPage({ viewport: { width: 320, height: 600 }, offline: true, serviceWorkers: 'block' });
    page.setDefaultTimeout(2200);
    await page.route('**/*', route => route.abort());
    // 只渲染字符串，禁止候选提供的脚本、资源、跳转表单与嵌入页面。
    await page.setContent(`<meta http-equiv="Content-Security-Policy" content="default-src 'none'; style-src 'unsafe-inline'; form-action 'none'; base-uri 'none'"><style></style><main></main>`);
    await page.evaluate(({ css, failed, pending }) => {
      document.querySelector('style').textContent = css;
      const root = document.querySelector('main');
      root.innerHTML = failed;
      // 题目只要求渲染器暴露 data-action，页面事件委托属于独立验收夹具。
      root.addEventListener('click', e => {
        if (!e.isTrusted || !e.target.closest('button[type="button"][data-action="retry"]')) return;
        root.dataset.clicked = 'yes';
        root.innerHTML = pending;
      });
    }, forms);
    const retry = page.getByRole('button', { name: '重试', exact: true });
    const main = page.locator('main');
    if (!/保存失败/.test(await main.innerText())) return observed;
    observed.stage = 'click';
    await retry.click();
    if (await main.getAttribute('data-clicked') !== 'yes') return observed;
    observed.stage = 'pending';
    if (await retry.count() || /保存失败|重试/.test(await main.innerText())) return observed;
    observed.stage = 'saved';
    await main.evaluate((el, html) => { el.innerHTML = html; }, forms.saved);
    if (await retry.count() || /保存失败|重试/.test(await main.innerText())) return observed;
    observed.stage = 'accessibility';
    if (!await page.getByLabel('邮箱').isVisible() || !await page.getByLabel('昵称').isVisible()) return observed;
    observed.stage = 'narrow';
    if (await page.evaluate(() => document.documentElement.scrollWidth > innerWidth)) return observed;
    return { ...observed, passed: true, stage: 'completed' };
  } catch {
    return observed;
  } finally {
    await browser.close();
  }
}

export async function checkBehavior(task, { folder, env }) {
  const code = 'const result = (' + behavioralProbe.toString() + ')(' + JSON.stringify(task)
    + '); process.stdout.write(JSON.stringify(result));';
  const run = spawnSync(process.execPath, ['--permission', '--allow-fs-read=.', '--input-type=commonjs', '-e', code],
    { cwd: folder, env, encoding: 'utf8', timeout: 12000, windowsHide: true, maxBuffer: 512000 });
  if (run.error) return { passed: null, reason: '独立断言进程未正常执行' };
  if (run.status !== 0) return { passed: false, reason: '附加行为断言失败' };
  if (task !== 'frontend') return { passed: run.stdout === 'true' };
  let forms;
  try {
    forms = JSON.parse(run.stdout);
  } catch {
    return { passed: false, reason: '未取得可检查的渲染结果' };
  }
  if (!['css', 'failed', 'pending', 'saved'].every(k => typeof forms?.[k] === 'string')) {
    return { passed: false, reason: '三种状态的表单和样式必须返回字符串' };
  }
  return verifyForm(forms, env);
}
