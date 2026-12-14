import assert from 'node:assert/strict';
import { join } from 'node:path';

// 固定网络响应，只操作独立 fixture，不读取或修改用户的项目。
export async function checkShell(page, name, output) {
  const capture = async file => {
    await page.mouse.move(page.viewportSize().width - 4, 10);
    await page.evaluate(async () => {
      await Promise.race([
        Promise.all(document.getAnimations().filter(a => a.effect?.getTiming().iterations !== Infinity).map(a => a.finished.catch(() => {}))),
        new Promise(resolve => setTimeout(resolve, 600))
      ]);
      await new Promise(requestAnimationFrame);
    });
    await page.screenshot({ path: join(output, file), animations: 'disabled' });
  };
  await page.setViewportSize({ width: 1440, height: 900 });
  await page.evaluate(() => {
    store.getState().setTheme('dark');
    const workspace = '/workspace/pilot';
    window.api.files = async () => ({ entries: [{ name: 'src', path: 'src', directory: true }, { name: 'README.md', path: 'README.md', directory: false }] });
    window.api.results = async () => ({ items: [] });
    window.api.settings = async () => ({});
    window.api.templates = async () => [];
    store.setState({ sessionId: 'shell-current', sessionTitle: '优化工作区布局与导航', workspace,
      projects: [{ id: 'p', name: 'Pilot', folders: [workspace] }, { id: 'web', name: '客户工作台', folders: ['/workspace/web'] }],
      sessions: [
        { id: 'shell-current', title: '优化工作区布局与导航', projectId: 'p', workspace, status: 'IDLE' },
        { id: 'history', title: '检查附件上传与跨平台输入', projectId: 'p', workspace, status: 'COMPLETED' },
        { id: 'archived', title: '旧版导航方案', projectId: 'p', workspace, archived: true },
        { id: 'client', title: '完善客户资料页', projectId: 'web', workspace: '/workspace/web', status: 'RUNNING' }
      ],
      thread: { ...store.getState().thread, rows: [
        { type: 'user', key: 'shell-user', sequence: 1, text: '参考 Codex 的布局，优化左侧功能栏和顶部侧栏开关，其余细节也一起梳理。' },
        { type: 'turn', key: 'shell-turn', runIds: ['shell-run'], tools: [], reply: { text: '导航分成三层：全局功能、项目与对话、当前工作区。\n\n搜索、任务收件箱和定时任务放在最左侧，收起项目列表后也能直接访问。顶部保留当前工作区与任务标题，设置和主题切换移到功能栏底部。\n\n项目列表与文件树各自滚动。窄屏使用导航抽屉，关闭后回到完整的对话区域。', live: false }, stats: {} }
      ], history: { ...store.getState().thread.history, hasMore: false } }
    });
    store.getState().setUi({ sidebarOpen: true, inspectorOpen: false, resultUnread: 3 });
  });
  await page.locator('[aria-current="page"].session-item').waitFor();
  const sidebar = page.locator('#sidebar');
  assert.equal(await page.locator('.navigation-rail').count(), 0, '移除独立 52px 图标轨');
  assert.equal(await page.locator('#nav-inbox.has-badge').getAttribute('aria-label'), '任务收件箱（3 条未读）');
  const top = await page.locator('.topbar').boundingBox(), side = await sidebar.boundingBox();
  assert.equal(top.y, 0); assert.equal(side.y, top.height);
  assert.ok(side.x <= 1, '会话栏紧贴左侧边缘');
  await page.getByRole('button', { name: '收起「Pilot」', exact: true }).click();
  assert.equal(await page.locator('.project-archived').isVisible(), false, '归档也跟随项目折叠');
  await page.getByRole('button', { name: '展开「Pilot」', exact: true }).click();
  await page.locator('#session-search').fill('不存在的对话');
  await page.getByText('没有标题或路径包含「不存在的对话」的对话。', { exact: true }).waitFor();
  await sidebar.getByRole('button', { name: '清除筛选', exact: true }).click();
  assert.equal(await page.locator('#session-search').inputValue(), '');
  assert.equal(await page.evaluate(() => document.activeElement.id), 'session-search');
  await page.locator('[aria-current="page"].session-item').waitFor();
  await page.locator('#nav-inbox').click();
  await page.locator('dialog[open]').waitFor(); await page.keyboard.press('Escape');
  await page.locator('#nav-message-search').click();
  await page.locator('dialog[open]').waitFor(); await page.keyboard.press('Escape');
  await page.evaluate(() => { api.schedules = async () => { throw Error('离线测试'); }; });
  await sidebar.getByRole('button', { name: '更多功能', exact: true }).click();
  await page.locator('#nav-schedules').click();
  await page.getByRole('alert').filter({ hasText: '读取任务失败：离线测试' }).waitFor();
  await page.keyboard.press('Escape');
  await sidebar.getByRole('button', { name: '更多功能', exact: true }).click();
  await page.locator('#settings-open').click(); await page.locator('#settings').waitFor();
  await page.keyboard.press('Escape');
  await page.locator('#settings').waitFor({ state: 'detached' });
  assert.equal(await page.evaluate(() => document.activeElement?.getAttribute('aria-label')), '更多功能');
  await sidebar.getByRole('button', { name: '更多功能', exact: true }).click();
  await sidebar.getByRole('menuitem', { name: /命令面板/ }).click();
  await page.locator('.modal').waitFor(); await page.keyboard.press('Escape');
  await page.locator('#sidebar-toggle').click();
  assert.equal(await page.locator('#sidebar-toggle').getAttribute('aria-expanded'), 'false');
  assert.equal(await sidebar.isVisible(), false);
  // 按当前平台测试主快捷键修饰键（macOS 用 Meta，Windows/Linux 用 Control）；输入法组合键与非本平台修饰键不能触发。
  const primaryModifier = process.platform === 'darwin' ? 'Meta' : 'Control';
  await page.keyboard.press(`${primaryModifier}+b`);
  assert.equal(await page.locator('#sidebar-toggle').getAttribute('aria-expanded'), 'true');
  await page.keyboard.press(`${primaryModifier}+b`);
  assert.equal(await page.locator('#sidebar-toggle').getAttribute('aria-expanded'), 'false');
  await page.evaluate(() => document.dispatchEvent(new KeyboardEvent('keydown', { key: 'b', ctrlKey: true, metaKey: true, isComposing: true, bubbles: true })));
  assert.equal(await page.locator('#sidebar-toggle').getAttribute('aria-expanded'), 'false');
  await page.locator('#sidebar-toggle').click();
  // 分隔条跟随侧栏，宽度能够保存。
  await page.waitForFunction(() => document.querySelector('#sidebar').getBoundingClientRect().width === Number(document.querySelector('#gutter-left').getAttribute('aria-valuenow')));
  const gutter = await page.locator('#gutter-left').boundingBox();
  await page.mouse.move(gutter.x + 5, 240); await page.mouse.down(); await page.mouse.move(gutter.x + 65, 240); await page.mouse.up();
  assert.ok(await page.locator('#sidebar').evaluate(el => el.getBoundingClientRect().width) > side.width);
  assert.ok(await page.evaluate(() => JSON.parse(localStorage.getItem('pilot.layout')).sidebarW) > side.width);
  await page.mouse.move(gutter.x + 65, 240); await page.mouse.down(); await page.mouse.move(gutter.x + 5, 240); await page.mouse.up();
  await page.locator('#gutter-left').press('Home');
  await page.waitForFunction(() => document.querySelector('#sidebar').getBoundingClientRect().width === 200);
  for (const width of [200, 248]) {
    if (width === 248) {
      await page.locator('#gutter-left').dblclick();
      await page.waitForFunction(() => document.querySelector('#sidebar').getBoundingClientRect().width === 248);
    }
    const clipped = await sidebar.locator('.session-filter-bar button, .sidebar-footer-nav button, .sidebar-footer-nav summary').evaluateAll(buttons =>
      buttons.filter(button => [...button.querySelectorAll('span')].some(span => span.clientWidth && span.scrollWidth > span.clientWidth + 1)).map(button => button.id || button.getAttribute('aria-label')));
    assert.deepEqual(clipped, [], '窄侧栏不能截断入口名称');
  }
  await page.locator('#gutter-left').press('End');
  await page.waitForFunction(() => document.querySelector('#sidebar').getBoundingClientRect().width === Number(document.querySelector('#gutter-left').getAttribute('aria-valuemax')));
  await page.evaluate(() => store.getState().setUi({ inspectorOpen: true, inspectorTab: 'changes' }));
  await page.locator('#activity').waitFor();
  await page.setViewportSize({ width: 1000, height: 760 });
  await page.waitForFunction(() => document.querySelector('#thread-pane').getBoundingClientRect().width >= 420 && document.querySelector('#sidebar').getBoundingClientRect().width === 290);
  assert.equal(await page.locator('#gutter-left').getAttribute('aria-valuemax'), '290');
  assert.equal(await page.evaluate(() => JSON.parse(localStorage.getItem('pilot.layout')).sidebarW), 520, '缩小窗口不覆盖已存偏好');
  await page.setViewportSize({ width: 1440, height: 820 });
  await page.waitForFunction(() => document.querySelector('#sidebar').getBoundingClientRect().width === 520);
  await page.locator('#gutter-left').dblclick();
  await page.waitForFunction(() => JSON.parse(localStorage.getItem('pilot.layout')).sidebarW === null);
  await page.evaluate(() => store.getState().setUi({ inspectorOpen: false }));
  await capture(`${name}-shell-desktop.png`);
  await sidebar.getByRole('button', { name: '更多功能', exact: true }).click();
  await page.locator('#theme-toggle').click(); assert.equal(await page.locator('html').getAttribute('data-theme'), 'light');
  await capture(`${name}-shell-light.png`);
  await sidebar.getByRole('button', { name: '更多功能', exact: true }).click();
  await page.locator('#theme-toggle').click();
  for (const width of [961, 768, 390]) {
    await page.setViewportSize({ width, height: 820 });
    await page.waitForFunction(() => document.documentElement.scrollWidth <= innerWidth);
    await capture(`${name}-shell-${width}.png`);
    if (width > 960) continue;
    await page.locator('#sidebar-toggle').click();
    await page.waitForFunction(() => document.activeElement.id === 'new-session');
    await page.waitForFunction(() => Math.abs(document.querySelector('#sidebar').getBoundingClientRect().x) < 1);
    const drawer = await page.locator('#sidebar').boundingBox();
    assert.ok(drawer.width >= 240 && drawer.x + drawer.width <= width, '抽屉内容完整显示，给右侧遮罩留出关闭区域');
    assert.equal(await page.locator('.main').getAttribute('inert'), '');
    await capture(`${name}-shell-drawer-${width}.png`);
    for (let i = 0; i < 40; i++) await page.keyboard.press('Tab');
    assert.ok(await page.evaluate(() => !!document.activeElement.closest('#sidebar, #sidebar-toggle')));
    await page.evaluate(() => store.setState({ running: true }));
    const cancelled = await page.evaluate(() => window.cancelled);
    await page.keyboard.press('Escape');
    assert.equal(await page.evaluate(() => window.cancelled), cancelled, '关抽屉不取消任务');
    assert.equal(await page.evaluate(() => document.activeElement.id), 'sidebar-toggle');
    assert.equal(await page.locator('.main').getAttribute('inert'), null);
    await page.locator('#toggle-activity').click();
    await page.locator('#activity').waitFor();
    assert.equal(await page.locator('#thread-pane').getAttribute('inert'), '', '审阅挡住的消息不接受焦点');
    await page.getByRole('tab', { name: '浏览器', exact: true }).waitFor();
    await page.getByRole('button', { name: '更多视图', exact: true }).click();
    const views = page.getByRole('menu', { name: '更多视图' });
    await views.waitFor();
    const commandsView = views.getByRole('menuitem', { name: '命令', exact: true });
    assert.ok(await commandsView.isVisible(), '无命令记录时仍可从菜单进入');
    await page.keyboard.press('Escape');
    await views.waitFor({ state: 'hidden' });
    assert.ok(await page.locator('#activity').isVisible(), '关二级菜单不能连带关掉审阅');
    assert.equal(await page.evaluate(() => window.cancelled), cancelled);
    for (let i = 0; i < 14; ++i) {
      await page.keyboard.press('Tab');
      assert.equal(await page.evaluate(() => !!document.activeElement.closest('#thread-pane')), false);
    }
    await page.keyboard.press('Escape');
    await page.locator('#activity').waitFor({ state: 'detached' });
    assert.equal(await page.evaluate(() => document.activeElement.id), 'toggle-activity');
    assert.equal(await page.evaluate(() => window.cancelled), cancelled, '关审阅不停止当前任务');
    await page.evaluate(() => store.setState({ running: false }));
    await page.locator('#sidebar-toggle').click();
    await page.setViewportSize({ width: 1440, height: 820 });
    await page.waitForFunction(() => !document.querySelector('.main').hasAttribute('inert'));
    await page.locator('#input-flow').click();
    assert.equal(await page.evaluate(() => document.activeElement.id), 'input-flow', '从抽屉切回桌面后主区仍可交互');
    await page.setViewportSize({ width, height: 820 });
  }
  // 窄屏收起导航时主对话区占满全宽，不被侧栏挤压。
  await page.waitForFunction(() => document.querySelector('.app')?.classList.contains('sidebar-collapsed') && document.querySelector('.main').getBoundingClientRect().width >= innerWidth - 1);
  // 窄屏完整展示对照会话，草稿与主输入互相隔离，组合输入不能误发。
  const compareRoute = /\/api\/sessions\/(history|client|shell-current)\/(lineage|history|runs\/active|events)/;
  await page.route(compareRoute, route => {
    const path = new URL(route.request().url()).pathname;
    if (path.endsWith('/events')) return route.fulfill({ status: 204 });
    const events = path.endsWith('/history/history') ? [{
      type: 'user.message', sequence: 1, sessionId: 'history', runId: 'a',
      payload: { text: '请检查文档\n\n[附件 README.md (text/markdown)]\n仅供模型阅读的正文\n[附件结束 README.md]\n\n[附件 README.md (text/markdown) 已保存到 /project/tmp/README.md，可用 read_attachment 读取]' }
    }] : [];
    return route.fulfill({ json: path.endsWith('/history') ? { events } : {} });
  });
  await page.locator('#input-flow').fill('主对话草稿');
  await page.locator('#topbar-split-toggle').click();
  const compare = page.locator('.split-pane-textarea');
  await compare.waitFor();
  assert.equal(await page.locator('#split-session-select').inputValue(), 'history');
  assert.equal(await page.locator('#split-session-select option').count(), 2);
  const compareMessage = page.locator('.split-pane-turn.is-user').first();
  assert.equal(await compareMessage.locator('.split-pane-attachment').innerText(), 'README.md');
  assert.match(await compareMessage.innerText(), /请检查文档/);
  assert.doesNotMatch(await compareMessage.innerText(), /仅供模型阅读的正文|read_attachment|\/project\/tmp/);
  assert.equal(await page.locator('#thread-pane').isVisible(), false);
  for (const width of [320, 390, 768, 1000]) {
    await page.setViewportSize({ width, height: 560 });
    await page.waitForFunction(() => [...document.querySelectorAll('.topbar-right, .app, .stage')].every(el => el.scrollWidth <= el.clientWidth + 1));
    if (width === 320) {
      await page.getByRole('button', { name: '工作台概览', exact: true }).click();
      const refresh = page.locator('.workbench-overview #refresh-workbench');
      await refresh.waitFor();
      const rect = await refresh.boundingBox();
      assert.ok(rect && rect.height >= 38 && rect.height <= 56 && rect.y + rect.height <= 560, '概览内的刷新操作应为触控按钮');
      await page.keyboard.press('Escape');
      await refresh.waitFor({ state: 'hidden' });
    }
    const send = await page.locator('.split-pane-composer button[type=submit]').boundingBox();
    assert.ok(send && send.x >= 0 && send.x + send.width <= width && send.y + send.height <= 560, '对照发送按钮必须在可点击区域');
  }
  await page.setViewportSize({ width: 390, height: 820 });
  await compare.fill('对照 A');
  await compare.dispatchEvent('keydown', { key: 'Enter', isComposing: true, bubbles: true });
  assert.equal(await compare.inputValue(), '对照 A');
  await page.locator('#split-session-select').selectOption('client');
  await page.waitForFunction(() => document.querySelector('.split-pane-textarea')?.value === '');
  await compare.fill('对照 B');
  await page.locator('#split-session-select').selectOption('history');
  await page.waitForFunction(() => document.querySelector('.split-pane-textarea')?.value === '对照 A');
  await compare.press('Escape');
  await compare.waitFor({ state: 'detached' });
  assert.equal(await page.evaluate(() => document.activeElement.id), 'topbar-split-toggle');
  assert.equal(await page.locator('#input-flow').innerText(), '主对话草稿');
  await page.locator('#topbar-split-toggle').click();
  assert.equal(await compare.inputValue(), '对照 A');
  await page.setViewportSize({ width: 1440, height: 820 });
  await page.locator('#thread-pane').waitFor();
  await page.waitForFunction(() => document.querySelector('#thread-pane').getBoundingClientRect().right <= document.querySelector('.split-pane').getBoundingClientRect().left + 1);
  await page.locator('#topbar-split-toggle').click();
  await page.unroute(compareRoute);
  await page.locator('#input-flow').fill('');
  console.log(`${name}: PASS shell navigation, dialogs/errors, project collapse/search, shortcuts/IME, resize, themes, drawer/focus and narrow full-width view / split drafts and viewport`);
}
