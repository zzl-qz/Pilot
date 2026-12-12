import assert from 'node:assert/strict';

export async function checkWorkbenchOverview(page, url, screenshotPath) {
  await page.setViewportSize({ width: 1280, height: 800 });
  await page.goto(url);
  const trigger = page.getByRole('button', { name: '工作台概览', exact: true });
  const card = page.getByRole('dialog', { name: '工作台概览', exact: true });
  await page.route('**/api/sessions/*/commands', route => route.fulfill({ json: { tasks: [
    { taskId: 'fg', background: false, command: 'foreground', status: 'RUNNING' },
    { taskId: 'done', background: true, command: 'npm run build', status: 'COMPLETED' },
    { taskId: 'bg', background: true, command: 'npm run test:unit', status: 'RUNNING' }
  ] } }));
  await page.evaluate(() => {
    store.setState({ agents: {
      build: { id: 'build', name: '构建检查', status: 'completed' },
      test: { id: 'test', name: '测试检查', status: 'running' },
    } });
    api.diff = async () => ({ gitRepository: true, files: [
      { path: 'main.ts', status: 'M', added: 18, removed: 4 },
      { path: 'draft.md', status: '??', added: 50, removed: 0 }
    ] });
  });
  await trigger.focus();
  await page.keyboard.press('Enter');
  await card.getByText('+18', { exact: true }).waitFor();
  await card.getByText('−4', { exact: true }).waitFor();
  await card.getByText('npm run test:unit', { exact: true }).waitFor();
  await card.getByRole('button', { name: '子代理，2 个' }).waitFor();
  const background = card.getByRole('button', { name: '后台任务，2 个' });
  await background.waitFor();
  await background.click();
  await card.getByText('npm run build', { exact: true }).waitFor();
  assert.equal(await card.getByText('foreground').count(), 0);
  await background.click();
  assert.equal(await card.getByText('npm run build', { exact: true }).count(), 0);
  await page.keyboard.press('Escape');
  await card.waitFor({ state: 'hidden' });
  assert.equal(await trigger.evaluate(el => el === document.activeElement), true);

  await trigger.click();
  await card.getByText('npm run test:unit', { exact: true }).waitFor();
  await card.getByRole('heading', { name: '工作台概览' }).click();
  const bounds = await card.boundingBox();
  const left = Math.max(0, Math.floor(bounds.x) - 24);
  await page.screenshot({
    path: screenshotPath, animations: 'disabled',
    clip: { x: left, y: 0, width: page.viewportSize().width - left, height: Math.ceil(bounds.y + bounds.height) + 16 }
  });
  await page.locator('#crumb-title').click();
  await card.waitFor({ state: 'hidden' });
  await trigger.click();
  await card.getByText('npm run test:unit', { exact: true }).click();
  await card.waitFor({ state: 'hidden' });
  assert.equal(await page.evaluate(() => store.getState().commandDetail?.taskId), 'bg');
  for (const [label, tab] of [['文件', 'preview'], ['终端', 'terminal'], ['审阅改动', 'changes'], ['子代理', 'agents']]) {
    await trigger.click();
    await card.getByRole('button', { name: new RegExp('^' + label) }).click();
    await card.waitFor({ state: 'hidden' });
    assert.equal(await page.evaluate(() => store.getState().ui.inspectorTab), tab);
  }
  await page.evaluate(() => store.getState().setUi({ inspectorOpen: false }));
  await trigger.click();
  await card.getByRole('button', { name: '插件', exact: true }).click();
  assert.equal(await page.evaluate(() => store.getState().ui.settingsSection), 'plugins');
  await page.evaluate(() => store.getState().setUi({ settingsOpen: false }));

  for (const width of [320, 660, 820, 390]) {
    await page.setViewportSize({ width, height: 690 });
    await page.waitForFunction(() => {
      const trigger = document.querySelector('button[aria-label="工作台概览"]');
      const box = trigger.getBoundingClientRect();
      return box.x >= 0 && box.right <= innerWidth;
    }, null, { timeout: 3000 });
  }
  await page.evaluate(() => {
    api.diff = async () => ({ gitRepository: true, files: [
      { path: 'image.bin', status: 'M', added: 0, removed: 0, countsKnown: false }
    ] });
  });
  await trigger.click();
  await card.getByText('行数未知', { exact: true }).waitFor();
  const box = await card.boundingBox();
  assert.ok(box && box.x >= 0 && box.x + box.width <= 390 && box.y + box.height <= 691);

  await page.route('**/api/sessions/overview-offline/commands', route => route.fulfill({ status: 503, json: {} }));
  await page.evaluate(() => {
    api.diff = async () => ({ gitRepository: false, files: [] });
    store.getState().setTheme('light');
    store.setState({ sessionId: 'overview-offline', workspace: 'C:\\projects\\pilot-ui', agents: {} });
  });
  await card.getByText('pilot-ui', { exact: true }).waitFor();
  await card.getByText('非 Git 工作区', { exact: true }).waitFor();
  await card.getByText('任务读取失败', { exact: true }).waitFor();
  assert.equal(await card.getByText('npm run test:unit').count(), 0);
  await page.unroute('**/api/sessions/overview-offline/commands');
  await page.route('**/api/sessions/overview-offline/commands', route => route.fulfill({ json: { tasks: [] } }));
  await card.getByRole('button', { name: '重试读取后台任务' }).click();
  await card.getByText('暂无后台任务', { exact: true }).waitFor();
  await page.evaluate(() => store.setState({ sessionId: null }));
  await card.getByText('选择会话后可查看活动').waitFor();
  assert.equal(await card.getByRole('button', { name: '终端', exact: true }).isDisabled(), true);
  assert.equal(await card.getByText('npm run test:unit').count(), 0);
  await page.evaluate(() => store.getState().setUi({ workbenchLayout: 'knowledge' }));
  assert.equal(await card.getByRole('button', { name: '终端', exact: true }).count(), 0);
  await page.keyboard.press('Escape');
  await card.waitFor({ state: 'hidden' });
  await page.unroute('**/api/sessions/*/commands');
  await page.unroute('**/api/sessions/overview-offline/commands');
}
