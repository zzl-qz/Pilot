import test from 'node:test';
import assert from 'node:assert/strict';
import {
  browserTabShortcut,
  buildApplicationMenuTemplate,
  windowSizeMenuItem,
  workbenchMenuItems,
  workbenchShortcut
} from '../platform-menu.mjs';

test('macOS 使用系统窗口 Zoom 动作', () => {
  assert.equal(windowSizeMenuItem('darwin').role, 'zoom');
});

for (const platform of ['win32', 'linux']) {
  test(`${platform} 最大化/还原及无窗口边界`, () => {
    const item = windowSizeMenuItem(platform);
    let maximized = false;
    const window = { isDestroyed: () => false, isMaximized: () => maximized,
      maximize: () => { maximized = true; }, unmaximize: () => { maximized = false; } };
    item.click(null, window); assert.equal(maximized, true);
    item.click(null, window); assert.equal(maximized, false);
    item.click(null, undefined);
    item.click(null, { isDestroyed: () => true });
  });
}

for (const platform of ['darwin', 'win32', 'linux']) {
  test(`${platform} 工作台刷新、重载与强制重载快捷键（严格按平台隔离 Cmd / Ctrl）`, () => {
    const input = { type: 'keyDown', key: 'F5' };
    assert.equal(workbenchShortcut(input, platform), 'refresh');
    assert.equal(workbenchShortcut({ ...input, shift: true }, platform), 'reload');
    const mod = platform === 'darwin' ? { meta: true } : { control: true };
    const wrongMod = platform === 'darwin' ? { control: true } : { meta: true };
    assert.equal(workbenchShortcut({ type: 'keyDown', key: 'R', ...mod }, platform), 'reload');
    assert.equal(workbenchShortcut({ type: 'keyDown', key: 'R', shift: true, ...mod }, platform), 'force-reload');
    assert.equal(workbenchShortcut({ type: 'keyDown', key: 'R', ...wrongMod }, platform), null);
    for (const extra of [{ alt: true }, { isComposing: true }, { isAutoRepeat: true }, { type: 'keyUp' }]) {
      assert.equal(workbenchShortcut({ ...input, ...extra }, platform), null);
    }
    assert.equal(workbenchShortcut({ type: 'keyDown', key: 'r', control: true, alt: true }, platform), null);
    assert.equal(workbenchShortcut(undefined, platform), null);
  });

  test(`${platform} 内置浏览器标签快捷键严格区分 Cmd / Ctrl`, () => {
    const mod = platform === 'darwin' ? { meta: true } : { control: true };
    const wrongMod = platform === 'darwin' ? { control: true } : { meta: true };
    assert.equal(browserTabShortcut({ type: 'keyDown', key: 'l', ...mod }, platform), 'focus-address');
    assert.equal(browserTabShortcut({ type: 'keyDown', key: 'T', ...mod }, platform), 'new-tab');
    assert.equal(browserTabShortcut({ type: 'keyDown', key: 'w', ...mod }, platform), 'close-tab');
    assert.equal(browserTabShortcut({ type: 'keyDown', key: 'w', ...wrongMod }, platform), null);
    assert.equal(browserTabShortcut({ type: 'keyDown', key: 'w', shift: true, ...mod }, platform), null);
    assert.equal(browserTabShortcut({ type: 'keyDown', key: 'w', alt: true, ...mod }, platform), null);
  });
}

test('IDE 调试态下纯 F5 归 Debug Resume，Cmd/Ctrl+R 与 Shift+F5 仍可刷新（三平台一致）', () => {
  for (const platform of ['darwin', 'win32', 'linux']) {
    assert.equal(workbenchShortcut({ type: 'keyDown', key: 'F5' }, platform, { debugActive: true }), null);
    assert.equal(workbenchShortcut({ type: 'keyDown', key: 'F5' }, platform, { debugActive: false }), 'refresh');
    assert.equal(workbenchShortcut({ type: 'keyDown', key: 'F5' }, platform), 'refresh');
    assert.equal(workbenchShortcut({ type: 'keyDown', key: 'F5', shift: true }, platform, { debugActive: true }), 'reload');
    const mod = platform === 'darwin' ? { meta: true } : { control: true };
    assert.equal(workbenchShortcut({ type: 'keyDown', key: 'R', ...mod }, platform, { debugActive: true }), 'reload');
    const wrongMod = platform === 'darwin' ? { control: true } : { meta: true };
    assert.equal(workbenchShortcut({ type: 'keyDown', key: 'R', ...wrongMod }, platform, { debugActive: true }), null);
    // 调试态也不能影响长按/合成输入保护
    assert.equal(workbenchShortcut({ type: 'keyDown', key: 'F5', isAutoRepeat: true }, platform, { debugActive: false }), null);
  }
});

test('原生菜单使用显式工作台回调，不依赖当前获得焦点的网页', () => {
  const calls = [], items = workbenchMenuItems(value => calls.push(value));
  assert.equal(items[0].accelerator, 'F5'); assert.equal(items[1].accelerator, 'CommandOrControl+R');
  for (const item of items) { assert.equal(item.role, undefined); item.click(); }
  assert.deepEqual(calls, ['refresh', 'reload']);
});

test('IDE 调试态下原生菜单不再声明 F5 加速器，刷新入口仍可点击', () => {
  const calls = [];
  const items = workbenchMenuItems(value => calls.push(value), { debugActive: true });
  assert.equal(items[0].accelerator, undefined);
  assert.equal(items[1].accelerator, 'CommandOrControl+R');
  items[0].click();
  assert.deepEqual(calls, ['refresh']);

  for (const platform of ['darwin', 'win32', 'linux']) {
    const template = buildApplicationMenuTemplate({ platform, debugActive: true, actions: {} });
    const viewMenu = template.find((item) => item.label === '视图');
    const refresh = viewMenu.submenu.find((item) => item.id === 'workbench-refresh');
    const reload = viewMenu.submenu.find((item) => item.id === 'workbench-reload');
    assert.equal(refresh.accelerator, undefined, `${platform} 调试态 F5 不得被菜单抢占`);
    assert.equal(reload.accelerator, 'CommandOrControl+R');
  }
});

for (const platform of ['darwin', 'win32', 'linux']) {
  test(`${platform} 完整应用菜单包含标准编辑/缩放/窗口/重连/诊断快照入口`, () => {
    const calls = [];
    const template = buildApplicationMenuTemplate({
      platform,
      actions: {
        dispatchWorkbench: (cmd) => calls.push(`wb:${cmd}`),
        reconnect: () => calls.push('reconnect'),
        exportDiagnostics: () => calls.push('diag'),
        openMobile: () => calls.push('mobile'),
        toggleDevTools: () => calls.push('devtools'),
        showAbout: () => calls.push('about')
      }
    });
    const labels = template.map((item) => item.label);
    const flat = template.flatMap((item) => item.submenu || []);
    const roles = flat.map((item) => item.role?.toLowerCase()).filter(Boolean);
    const byId = new Map(flat.filter((item) => item.id).map((item) => [item.id, item]));

    for (const requiredRole of ['undo', 'redo', 'cut', 'copy', 'paste', 'selectall', 'zoomin', 'zoomout', 'resetzoom', 'togglefullscreen', 'minimize', 'close', 'quit']) {
      assert.ok(roles.includes(requiredRole), `${platform} missing role ${requiredRole}`);
    }
    if (platform === 'darwin') {
      assert.equal(labels[0], 'Pilot');
      assert.ok(roles.includes('pasteandmatchstyle'));
      assert.ok(roles.includes('zoom'));
      assert.equal(byId.get('help-toggle-devtools').accelerator, 'Alt+Command+I');
    } else {
      assert.equal(labels[0], '文件');
      assert.ok(roles.includes('delete'));
      assert.equal(byId.get('help-toggle-devtools').accelerator, 'Control+Shift+I');
      byId.get('help-about').click();
    }

    byId.get('workbench-reload').click();
    byId.get('workbench-force-reload').click();
    byId.get('workbench-reconnect').click();
    byId.get('diagnostics-export').click();
    byId.get('device-mobile-connect').click();
    byId.get('help-toggle-devtools').click();

    assert.ok(calls.includes('wb:reload'));
    assert.ok(calls.includes('wb:force-reload'));
    assert.ok(calls.includes('reconnect'));
    assert.ok(calls.includes('diag'));
    assert.ok(calls.includes('mobile'));
    assert.ok(calls.includes('devtools'));
  });
}
