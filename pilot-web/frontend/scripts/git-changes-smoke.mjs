import assert from 'node:assert/strict';
import { createServer } from 'vite';
import { chromium, _electron } from 'playwright-core';
import { mkdtemp, writeFile } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { fileURLToPath } from 'node:url';
import { browserOptions } from './browser-options.mjs';
import { electronBinary } from '../../../pilot-desktop/brand-host.mjs';

const root = fileURLToPath(new URL('..', import.meta.url));
const output = await mkdtemp(join(tmpdir(), 'pilot-git-changes-'));
const entry = `/__git_changes_${process.pid}`;

const fixture = `<html lang="zh-CN"><head><meta charset="UTF-8"><meta name="viewport" content="width=device-width,initial-scale=1"></head><body style="margin:0;height:100vh;display:flex;flex-direction:column;"><div id="root" style="flex:1;min-height:0;display:flex;flex-direction:column;"></div><script type="module">
import React from 'react';
import { createRoot } from 'react-dom/client';
import { ChangesPanel } from '/src/components/inspector/ChangesPanel.tsx';
import { UiProvider } from '/src/components/UiProvider.jsx';
import { useStore } from '/src/store.js';
import { api } from '/src/api.js';
import '/src/styles.css';

document.documentElement.dataset.theme = 'dark';
localStorage.removeItem('pilot.diffMode');
localStorage.removeItem('pilot.diffWrap');
window.calls = [];
window.quoted = '';
window.store = useStore;
window.discardShouldFail = false;

const longDiff = [
  'diff --git a/src/sample.ts b/src/sample.ts',
  '--- a/src/sample.ts',
  '+++ b/src/sample.ts',
  '@@ -1200,3 +1200,3 @@ export function verifyLongDiffLineWidth(configurationPayload: Record<string, unknown>) {',
  ' const baseline = configurationPayload.enabled;',
  '-const previousValue = computeNormalizedWorkspaceDiffMetrics(configurationPayload, "legacy-narrow-column-rendering-mode-without-scroll");',
  '+const nextValue = computeNormalizedWorkspaceDiffMetrics(configurationPayload, "modern-zero-clipping-unified-and-split-diff-reading-experience");',
  ' return nextValue;'
].join('\\n');

const secondDiff = [
  'diff --git a/src/z-helper.ts b/src/z-helper.ts',
  '--- a/src/z-helper.ts',
  '+++ b/src/z-helper.ts',
  '@@ -1 +1 @@',
  '-export const oldFlag = false;',
  '+export const newFlag = true;'
].join('\\n');

const report = {
  gitRepository: true,
  files: [
    { path: 'src/sample.ts', status: ' M', added: 1, removed: 1 },
    { path: 'src/z-helper.ts', status: 'M', added: 1, removed: 1 },
    { path: 'src/new.ts', status: '??', added: 2, removed: 0 }
  ],
  diff: [longDiff, secondDiff].join('\\n')
};

for (const name of Object.keys(api)) if (typeof api[name] === 'function') api[name] = async () => ({});
api.diff = async () => report;
api.runChanges = async () => ({ gitRepository: true, snapshot: true, files: [{ path: 'src/z-helper.ts', status: 'M', added: 1, removed: 1, diff: secondDiff }] });
api.gitBranches = async () => ({ gitRepository: true, current: 'main', branches: ['main', 'feature/demo'], error: null });
api.gitStashes = async () => ({ gitRepository: true, stashes: [{ reference: 'stash@{0}', message: 'local work' }], error: null });
api.gitLog = async () => ({ branch: 'main', commits: [{ hash: 'a1b2c3d4', shortHash: 'a1b2c3d', subject: '初始化变更面板', author: 'Pilot', date: '2026-12-09' }] });
api.gitDraftMessage = async (_id, body) => {
  window.calls.push(['draft', body]);
  return { message: '优化代码审阅面板折叠提交与 Diff 零裁切体验' };
};
api.gitCommit = async (_id, body) => {
  window.calls.push(['commit', body]);
  return { ok: true, shortHash: 'b2c3d4e', subject: body.message.split('\\n')[0] };
};
api.gitSwitch = async (_id, branch) => {
  window.calls.push(['switch', branch]);
  return { ok: false, error: '本地改动会与目标分支冲突' };
};
api.gitStashPush = async (_id, message) => {
  window.calls.push(['push', message]);
  return { ok: true, error: null };
};
api.gitStashPop = async (_id, reference) => {
  window.calls.push(['pop', reference]);
  return { ok: true, error: null };
};
api.discardUnstaged = async (_id, path) => {
  window.calls.push(['discard', path]);
  if (window.discardShouldFail) return { ok: false, error: '该文件没有未暂存改动' };
  return { ok: true, error: null };
};
window.hunkCalls = [];
api.stageHunk = async (_id, path, hunkPatch) => {
  window.hunkCalls.push(['stageHunk', path, hunkPatch]);
  return { ok: true, error: null };
};
api.discardHunk = async (_id, path, hunkPatch) => {
  window.hunkCalls.push(['discardHunk', path, hunkPatch]);
  return { ok: true, error: null };
};
api.restoreChanges = async (_id, body) => {
  window.calls.push(['restore', body]);
  return { restored: [], deleted: body.paths || [], failed: [], error: null };
};
api.file = async () => ({ content: 'export const x = 1;\\n' });

useStore.setState({
  sessionId: 'git-smoke',
  workspace: '/workspace',
  changeReport: report,
  changesState: '',
  running: false,
  runId: null,
  lastRunId: 'run-prev',
  composerApi: {
    getText: () => window.quoted,
    setText: (text) => { window.quoted = text; },
    appendText: (text) => { window.quoted += text; },
    focus: () => {}
  }
});
useStore.getState().setUi({ inspectorOpen: true, inspectorTab: 'changes', reviewRunId: null, changeView: null });
useStore.getState().setTheme?.('dark');
createRoot(document.getElementById('root')).render(React.createElement(UiProvider, null, React.createElement(ChangesPanel)));
</script></body></html>`;

const server = await createServer({
  root,
  publicDir: join(root, '../src/main/resources/static'),
  server: { host: '127.0.0.1', port: 0, hmr: false, proxy: {} },
  plugins: [{
    name: 'git-changes-fixture',
    configureServer(dev) {
      dev.middlewares.use(entry, async (_request, response) => {
        response.setHeader('Content-Type', 'text/html;charset=utf-8');
        response.end(await dev.transformIndexHtml(entry, fixture));
      });
    }
  }]
});

await server.listen();
const url = `http://127.0.0.1:${server.httpServer.address().port}${entry}`;
let browser;
let desktop;

async function runChecks(page, name) {
  await page.setViewportSize({ width: 1280, height: 860 });
  page.setDefaultTimeout(8000);
  const errors = [];
  page.on('pageerror', (error) => errors.push(error.message));
  await page.goto(url);
  // 模拟桌面工作台中的 460px 窄检查器面板宽度
  await page.evaluate(() => {
    const rootEl = document.getElementById('root');
    if (rootEl) rootEl.style.width = '460px';
  });

  // 1. 首文件自动选中 + 单行无冗余顶栏 + 底部一体化栏默认收折（不预渲染提交框/勾选框）
  await page.locator('#change-diff').waitFor();
  assert.equal(await page.locator('.change-view-path').innerText(), 'src/sample.ts', '打开面板应自动选中首个改动文件');
  assert.match(await page.locator('#change-diff .diff-line.is-hunk .diff-hunk-range').first().innerText(), /@@ -1200,3 \+1200,3 @@/, '统一视图 hunk 头文本必须正常显示');
  const hunk = page.locator('#change-diff .diff-line.is-hunk').first();
  const toggleHunk = hunk.locator('.diff-hunk-toggle');
  assert.match(await hunk.locator('.diff-hunk-context').innerText(), /verifyLongDiffLineWidth/);
  const visibleLines = await page.locator('#change-diff .diff-line.is-add').count();
  assert.ok(visibleLines > 0);
  await toggleHunk.click();
  assert.equal(await toggleHunk.getAttribute('aria-expanded'), 'false');
  await hunk.locator('.diff-hunk-collapsed-count').waitFor();
  assert.ok(await page.locator('#change-diff .diff-line.is-add').count() < visibleLines);
  await toggleHunk.click();
  assert.equal(await toggleHunk.getAttribute('aria-expanded'), 'true');
  assert.equal(await page.locator('#change-diff .diff-line.is-add').count(), visibleLines);
  assert.equal(await page.locator('.review-scope-note').count(), 0, '工作区范围绝不渲染常驻 .review-scope-note');
  assert.equal(await page.locator('.review-line-hint').count(), 0, '绝不渲染常驻 .review-line-hint');
  assert.equal(await page.locator('.review-feedback').count(), 0, '未选行时批注框必须 0 占位');
  assert.equal(await page.locator('.change-select-cell').count(), 0, '未展开提交抽屉时隐藏文件复选框，保持 Antigravity 极简列表');
  const scopeSelect = page.getByLabel('审阅范围');
  assert.match(await scopeSelect.getAttribute('title') || '', /未提交改动/, '审阅范围说明应放入 select title');

  const bottomBarBox = await page.locator('#review-bottom-bar').boundingBox();
  assert.ok(bottomBarBox && bottomBarBox.height >= 32 && bottomBarBox.height <= 44, `审阅底栏默认收折高度应为 32–44px，实际 ${bottomBarBox?.height}`);
  assert.equal(await page.getByLabel('Git 提交说明').count(), 0, 'Git 提交抽屉默认收折不渲染 textarea');
  assert.match(await page.locator('#review-bottom-bar .git-commit-count').innerText(), /2\/3/);

  const barMetrics = await page.locator('.changes-bar').evaluate((el) => ({
    overflow: el.scrollWidth > el.clientWidth + 1,
    height: el.getBoundingClientRect().height
  }));
  assert.equal(barMetrics.overflow, false, '460px 检查器顶栏不应横向溢出');
  assert.ok(barMetrics.height <= 44, `460px 下 .changes-bar 应保持单行 <= 44px，实际 ${barMetrics.height}`);

  const diffBox = await page.locator('#change-diff').boundingBox();
  assert.ok(diffBox && diffBox.height >= 420, `860px 视口下去除堆叠冗余后 #change-diff 应占 >= 420px 主视口高度，实际 ${diffBox?.height}`);
  if (name === 'chromium') {
    await page.screenshot({ path: join(output, `${name}-git-changes-dark-default.png`), animations: 'disabled' });
  }

  // 2. 窄屏 460px 下 Unified 零裁切 & 行号防挤压
  const unifiedCheck = await page.locator('#change-diff').evaluate((el) => {
    const gutter = el.querySelector('.diff-line.is-add button.n')?.getBoundingClientRect();
    const code = el.querySelector('.diff-line.is-add code.diff-code')?.getBoundingClientRect();
    const panel = document.getElementById('panel-changes');
    return {
      gutterW: gutter?.width || 0,
      gutterRight: gutter?.right || 0,
      codeLeft: code?.left || 0,
      codeHeight: code?.height || 0,
      panelOverflow: panel ? panel.scrollWidth > panel.clientWidth + 1 : true
    };
  });
  assert.ok(unifiedCheck.gutterW >= 40, `4位数行号列宽应 >= 40px，实际 ${unifiedCheck.gutterW}`);
  assert.ok(unifiedCheck.codeLeft >= unifiedCheck.gutterRight - 1, '行号列绝不与代码列重叠');
  assert.ok(unifiedCheck.codeHeight >= 30, '统一模式下长行应优雅折行完整展示，不被右边缘静默裁切');
  assert.equal(unifiedCheck.panelOverflow, false, '460px 窄检查器面板整体零横向溢出');

  // 3. 切换为横向滚动（不折行）时提供清晰水平滚动条
  await page.getByRole('button', { name: '文件差异操作', exact: true }).click();
  await page.getByRole('menuitem', { name: '切换为横向滚动' }).click();
  const nowrapCheck = await page.locator('#change-diff').evaluate((el) => ({
    hasClass: el.classList.contains('is-nowrap'),
    scrollable: el.scrollWidth > el.clientWidth
  }));
  assert.equal(nowrapCheck.hasClass, true);
  assert.equal(nowrapCheck.scrollable, true, '关闭自动换行后应出现可横向滚动宽度，绝不静默裁切');
  await page.getByRole('button', { name: '文件差异操作', exact: true }).click();
  await page.getByRole('menuitem', { name: '开启自动换行' }).click();

  // 4. 分栏视图（Split）：460px 窄栏与 1280px 全屏均零溢出、零行号挤压
  await page.locator('.diff-mode-switch').getByRole('button', { name: '分栏', exact: true }).click();
  await page.locator('.diff-split-table .diff-split-row').first().waitFor();
  const splitNarrow = await page.locator('.diff-split-row').nth(1).evaluate((row) => {
    const cells = [...row.querySelectorAll('.diff-split-cell')];
    const left = cells[0]?.getBoundingClientRect();
    const right = cells[1]?.getBoundingClientRect();
    const gutter = cells[0]?.querySelector('button.n')?.getBoundingClientRect();
    const code = cells[0]?.querySelector('code.diff-code')?.getBoundingClientRect();
    return {
      leftW: left?.width || 0,
      rightW: right?.width || 0,
      sideBySide: Boolean(left && right && right.left >= left.right - 1),
      gutterW: gutter?.width || 0,
      noOverlap: Boolean(gutter && code && code.left >= gutter.right - 1),
      panelOverflow: document.getElementById('panel-changes').scrollWidth > document.getElementById('panel-changes').clientWidth + 1
    };
  });
  assert.ok(splitNarrow.sideBySide && Math.abs(splitNarrow.leftW - splitNarrow.rightW) <= 4, `分栏应严格均分左右双栏: ${JSON.stringify(splitNarrow)}`);
  assert.ok(splitNarrow.gutterW >= 38 && splitNarrow.noOverlap, `分栏行号列不得被挤压错位: ${JSON.stringify(splitNarrow)}`);
  assert.equal(splitNarrow.panelOverflow, false, '460px 分栏不得产生面板级横向溢出');

  // 5. 手动点击 × 关闭当前文件后记住意图，测试折叠列表、切换范围（含 branch / run）恢复自动首文件选中
  await page.locator('.changes-files-toggle').click();
  assert.equal(await page.locator('#change-files').count(), 0, '点击文件折叠按钮应收起 #change-files 释放最大 diff 高度');
  await page.locator('.changes-files-toggle').click();
  await page.locator('#change-files').waitFor();

  await page.getByRole('button', { name: '关闭差异', exact: true }).click();
  await page.locator('#change-diff').waitFor({ state: 'hidden' });
  await page.locator('.change-untracked-toggle').click();
  assert.equal(await page.locator('#change-diff').count(), 0, '手动关闭后展开未跟踪列表不应反复弹回');
  await scopeSelect.selectOption('run');
  await page.locator('#change-diff').waitFor();
  assert.equal(await page.locator('.change-view-path').innerText(), 'src/z-helper.ts', '切换审阅范围应自动选中首文件');
  assert.equal(await scopeSelect.locator('option[value="branch"]').count(), 1, '审阅范围下拉应内置「当前分支」选项');
  await scopeSelect.selectOption('workspace');
  await page.locator('.change-view-path').filter({ hasText: 'src/sample.ts' }).waitFor();

  // 6. 点击行号按需出现批注条、Escape 取消选行、引用到输入框
  await page.locator('.diff-split-cell.is-add button.n').first().click();
  await page.getByRole('textbox', { name: '审阅意见' }).waitFor();
  await page.locator('.review-feedback-range').filter({ hasText: '1201' }).waitFor();
  await page.keyboard.press('Escape');
  assert.equal(await page.locator('.review-feedback').count(), 0, 'Escape 应取消选行并隐藏批注框');
  assert.equal(await page.locator('#change-diff').count(), 1, 'Escape 仅取消选行，不直接关闭 DiffView');

  await page.locator('.diff-split-cell.is-add button.n').first().click();
  await page.getByRole('textbox', { name: '审阅意见' }).fill('检查配置参数边界');
  await page.getByRole('button', { name: '按批注改', exact: true }).waitFor();
  await page.getByRole('button', { name: '引用到输入框', exact: true }).click();
  assert.equal(await page.locator('.review-feedback').count(), 0);
  assert.match(await page.evaluate(() => window.quoted), /检查配置参数边界/);

  // 6b. 块级接受（stageHunk）/ 拒绝（discardHunk）与审阅底栏（#review-bottom-bar）
  await page.locator('.diff-hunk-accept').first().click();
  await page.waitForFunction(() => window.hunkCalls.some(([action]) => action === 'stageHunk'));
  await page.locator('.diff-hunk-reject').first().click();
  await page.waitForFunction(() => window.hunkCalls.some(([action]) => action === 'discardHunk'));
  await page.locator('#review-bottom-bar').waitFor();
  assert.equal(await page.locator('#review-bottom-bar').getByRole('button', { name: '推送', exact: true }).count(), 1);

  // 7. 点击「准备提交」展开底部提交抽屉并露出文件勾选框，生成草稿、提交后自动收折并显示结果回显
  await page.getByRole('button', { name: '准备提交', exact: true }).click();
  await page.getByLabel('Git 提交说明').waitFor();
  assert.ok((await page.locator('.change-select-cell').count()) >= 2, '展开提交抽屉后应显示文件复选框');
  await page.getByRole('button', { name: '生成草稿', exact: true }).click();
  await page.waitForFunction(() => document.querySelector('.git-commit-input')?.value.includes('优化代码审阅面板'));
  await page.getByRole('button', { name: '提交 (2)', exact: true }).click();
  await page.getByLabel('Git 提交说明').waitFor({ state: 'hidden' });
  await page.locator('.review-dock-feedback.is-ok').filter({ hasText: 'b2c3d4e' }).waitFor();

  // 预检重试只读。创建 PR 未成功时保留草稿及浏览器入口，分支落后不自动勾选强推。
  let previews = 0;
  const mutations = [];
  await page.route('**/api/sessions/git-smoke/changes/push-preview', route => {
    if (++previews === 1) return route.fulfill({ status: 503, json: { message: '本地预检暂不可用' } });
    return route.fulfill({ json: {
      gitRepository: true, branch: 'feature/demo', remote: 'origin', upstream: 'origin/feature/demo',
      hasUpstream: true, ahead: 1, behind: 1, requiresForce: true, headSha: 'b2c3d4e', headSubject: '默认标题'
    } });
  });
  await page.route('**/api/sessions/git-smoke/changes/pr', route => {
    mutations.push(route.request().postDataJSON());
    return route.fulfill({ json: {
      created: false, fallbackReason: '未检测到本地 CLI', compareUrl: 'https://example.invalid/compare'
    } });
  });
  await page.route('**/api/sessions/git-smoke/changes/push', route => {
    mutations.push(route.request().postDataJSON());
    return route.fulfill({ json: { ok: false, output: '模拟远端拒绝' } });
  });
  const actions = page.locator('#git-actions-bar');
  const bottom = page.locator('#review-bottom-bar');
  await bottom.getByRole('button', { name: '创建 PR', exact: true }).click();
  await actions.getByRole('alert').filter({ hasText: '本地预检暂不可用' }).waitFor();
  await actions.getByLabel('PR 标题').fill('保留标题');
  await actions.getByLabel('目标基线分支').fill('dev');
  await actions.getByLabel('PR 描述').fill('保留正文');
  await actions.getByLabel(/创建为草稿/).check();
  await actions.getByLabel(/我确认基于当前分支/).check();
  const submitPr = actions.getByRole('button', { name: '确认创建 PR' });
  assert.equal(await submitPr.isDisabled(), true, '预检失败时不可执行 Git 写入');
  await actions.getByRole('button', { name: '重新预检' }).click();
  await actions.getByText('feature/demo', { exact: true }).waitFor();
  assert.equal(await submitPr.isDisabled(), true, '重新预检后需要确认新的目标');
  assert.equal(mutations.length, 0);
  await actions.getByLabel(/我确认基于当前分支/).check();
  await submitPr.click();
  await page.getByRole('link', { name: '打开对比页创建 PR' }).waitFor();
  assert.equal(await actions.getByLabel('PR 标题').inputValue(), '保留标题');
  assert.equal(await actions.getByLabel('目标基线分支').inputValue(), 'dev');
  assert.equal(await actions.getByLabel('PR 描述').inputValue(), '保留正文');
  assert.equal(await actions.getByLabel(/创建为草稿/).isChecked(), true);
  await actions.getByLabel('PR 标题').fill('改过的标题');
  assert.equal(await page.getByRole('link', { name: '打开对比页创建 PR' }).count(), 0, '不复用上一次标题生成的链接');
  assert.equal(mutations.length, 1);
  await bottom.getByRole('button', { name: '推送', exact: true }).click();
  await actions.getByText('feature/demo', { exact: true }).waitFor();
  assert.equal(await actions.getByLabel(/启用安全强推/).isChecked(), false);
  await actions.getByLabel(/我确认将当前分支/).check();
  await actions.getByRole('button', { name: '确认推送', exact: true }).click();
  await actions.getByRole('alert').filter({ hasText: '模拟远端拒绝' }).waitFor();
  await actions.getByRole('button', { name: '重新预检' }).click();
  await actions.getByText('feature/demo', { exact: true }).waitFor();
  assert.equal(await actions.getByLabel(/启用安全强推/).isChecked(), false);
  assert.equal(mutations.length, 2, '重新预检不得自动重放推送或 PR 创建');
  assert.equal(mutations[1].force, false);
  await actions.getByRole('button', { name: '取消', exact: true }).click();

  // 8. 通过 ••• 菜单触发放弃未暂存改动（失败提示 + 成功提示），并在 1280px 全宽下复测零溢出
  await page.evaluate(() => {
    const rootEl = document.getElementById('root');
    if (rootEl) rootEl.style.width = '100%';
  });
  await page.evaluate(() => { window.discardShouldFail = true; });
  await page.getByRole('button', { name: '文件差异操作', exact: true }).click();
  await page.getByRole('menuitem', { name: '放弃改动…' }).click();
  await page.getByText('放弃未暂存改动？').waitFor();
  await page.locator('.change-view-bar').getByRole('button', { name: '确认', exact: true }).click();
  await page.getByRole('alert').filter({ hasText: '该文件没有未暂存改动' }).waitFor();

  await page.evaluate(() => { window.discardShouldFail = false; });
  await page.locator('.change-view-bar').getByRole('button', { name: '确认', exact: true }).click();
  await page.getByRole('status').filter({ hasText: '已放弃 src/sample.ts 的未暂存改动' }).waitFor();

  // 9. 点击底栏「历史」查看提交记录，再点「Git 工具」测试分支切换冲突与 stash 保存/弹出
  await page.locator('#review-git-history-btn').click();
  await page.locator('#git-history-drawer').filter({ hasText: '初始化变更面板' }).waitFor();
  await page.locator('#review-git-tools-btn').click();
  await page.locator('#git-tools-drawer').waitFor();
  await page.getByLabel('切换本地分支').selectOption('feature/demo');
  await page.getByRole('alert').filter({ hasText: '本地改动会与目标分支冲突' }).waitFor();
  await page.getByLabel('stash 说明').fill('checkpoint');
  await page.getByRole('button', { name: '保存 stash' }).click();
  await page.getByRole('button', { name: '弹出' }).click();
  await page.getByRole('status').filter({ hasText: '已弹出 stash@{0}' }).waitFor();
  await page.screenshot({ path: join(output, `${name}-git-changes-dark.png`), animations: 'disabled' });
  await page.getByRole('button', { name: '关闭本地 Git 工具', exact: true }).click();
  await page.locator('#git-tools-drawer').waitFor({ state: 'hidden' });

  // 10. 未跟踪文件撤销走 restoreChanges
  await page.locator('button.change-row[title="src/new.ts"]').hover();
  await page.getByRole('button', { name: '撤销 src/new.ts 的改动' }).click();
  await page.locator('.change-row.is-confirm').getByRole('button', { name: '撤销', exact: true }).click();
  await page.waitForFunction(() => window.calls.some(([action]) => action === 'restore'));

  // 11. 空态检查（无未提交改动，干净克制，且准备提交按钮隐藏）
  await page.evaluate(() => {
    window.store.setState({ changeReport: { gitRepository: true, files: [], diff: '' } });
    window.store.getState().setUi({ changeView: null });
  });
  await page.locator('.changes-empty-title').filter({ hasText: '暂无未提交改动' }).waitFor();
  assert.equal(await page.locator('#git-commit-panel').count(), 0);
  assert.equal(await page.locator('#review-bottom-bar').getByRole('button', { name: '准备提交', exact: true }).count(), 0);
  await page.evaluate(() => { window.store.getState().setTheme?.('light'); document.documentElement.dataset.theme = 'light'; });
  await page.screenshot({ path: join(output, `${name}-git-changes-light-empty.png`), animations: 'disabled' });

  const calls = await page.evaluate(() => window.calls);
  assert.deepEqual(
    calls.map((c) => c[0]),
    ['draft', 'commit', 'discard', 'discard', 'switch', 'push', 'pop', 'restore']
  );
  assert.deepEqual(errors, []);
  console.log(`${name}: PASS V5 ChangesPanel auto-select/collapsed-commit/zero-clipping-diff/review-feedback/git-tools/empty`);
}

try {
  browser = await chromium.launch(browserOptions({ headless: true }));
  await runChecks(await browser.newPage(), 'chromium');
  await browser.close();
  browser = null;

  if (!process.argv.includes('--chromium-only') && !process.argv.includes('--web-only')) {
    const main = join(output, 'main.cjs');
    await writeFile(main, `const{app,BrowserWindow}=require('electron');app.whenReady().then(()=>{const w=new BrowserWindow({show:false,webPreferences:{contextIsolation:true,nodeIntegration:false}});w.loadURL(${JSON.stringify(url)});});`);
    const env = { ...process.env };
    delete env.ELECTRON_RUN_AS_NODE;
    desktop = await _electron.launch({ executablePath: electronBinary(), args: [main], env });
    await runChecks(await desktop.firstWindow(), 'electron');
  }
  console.log('Evidence:', output);
} finally {
  await browser?.close();
  await desktop?.close();
  await server.close();
}
