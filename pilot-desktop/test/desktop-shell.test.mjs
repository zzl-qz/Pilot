import test from 'node:test';
import assert from 'node:assert/strict';
import { EventEmitter } from 'node:events';
import { mkdtemp, readFile, readdir, rm, writeFile } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import vm from 'node:vm';
import {
  DEFAULT_WINDOW_BOUNDS,
  MIN_WINDOW_HEIGHT,
  MIN_WINDOW_WIDTH,
  PICK_ELEMENT_CLEANUP_SCRIPT,
  PICK_ELEMENT_SCRIPT,
  THEME_BACKGROUNDS,
  buildDesktopDiagnosticSnapshot,
  buildTrayMenuTemplate,
  createCrashRecoveryPolicy,
  createElementPicker,
  createMainProcessErrorHandler,
  createOfflineReconnector,
  createPowerAwakeController,
  createShutdownCoordinator,
  createStartupTracker,
  createThemeSyncController,
  createWindowStateStore,
  exportDesktopDiagnostics,
  formatTrayStatus,
  normalizeWindowBounds,
  resolveThemeBackground,
  resolveThemeMode,
  sanitizeDesktopText,
  shouldHideOnClose,
  terminateProcessTree,
  windowChromeOptions,
  writeFileAtomic,
  writeJsonAtomic
} from '../desktop-shell.mjs';

test('normalizeWindowBounds handles multi-display, negative coords, sliver fallback, primary centering and corrupt data', () => {
  const primary = { id: 1, bounds: { x: 0, y: 0, width: 1440, height: 900 }, workArea: { x: 0, y: 25, width: 1440, height: 875 } };
  assert.deepEqual(normalizeWindowBounds(null, [primary], DEFAULT_WINDOW_BOUNDS, primary), {
    width: DEFAULT_WINDOW_BOUNDS.width,
    height: DEFAULT_WINDOW_BOUNDS.height,
    maximized: false
  });

  // 外接屏幕拔掉导致越界：应自动居中回落到主屏安全工作区内，并兼容 isMaximized 别名
  const centered = normalizeWindowBounds(
    { x: 3200, y: -200, width: 1200, height: 800, isMaximized: true },
    [primary],
    DEFAULT_WINDOW_BOUNDS,
    primary
  );
  assert.equal(centered.x, 120);
  assert.equal(centered.y, 25 + Math.floor((875 - 800) / 2));
  assert.equal(centered.width, 1200);
  assert.equal(centered.height, 800);
  assert.equal(centered.maximized, true);

  // 仅露 10px 窄边（低于最小可见交集阈值）：也应居中回落到主屏而非卡在边缘
  const sliver = normalizeWindowBounds(
    { x: 1430, y: 40, width: 1000, height: 700 },
    [primary],
    DEFAULT_WINDOW_BOUNDS,
    primary
  );
  assert.equal(sliver.x, Math.floor((1440 - 1000) / 2));
  assert.equal(sliver.y, 25 + Math.floor((875 - 700) / 2));

  // 在可用屏幕内有足够交集但略微探出右边界：夹紧保留在当前屏内
  const slightOverhang = normalizeWindowBounds(
    { x: 500, y: 40, width: 1200, height: 800 },
    [primary],
    DEFAULT_WINDOW_BOUNDS,
    primary
  );
  assert.equal(slightOverhang.x, 240);
  assert.equal(slightOverhang.y, 40);

  // 负坐标左副屏 + 主屏不在数组首项：落在左副屏时保留，越界时居中回落到真正主屏
  const leftSecondary = { id: 2, bounds: { x: -1920, y: 0, width: 1920, height: 1080 }, workArea: { x: -1920, y: 0, width: 1920, height: 1040 } };
  const multi = [leftSecondary, primary];
  const onLeft = normalizeWindowBounds({ x: -1700, y: 80, width: 1100, height: 760 }, multi, DEFAULT_WINDOW_BOUNDS, primary);
  assert.equal(onLeft.x, -1700);
  assert.equal(onLeft.y, 80);

  const winMinimized = normalizeWindowBounds({ x: -32000, y: -32000, width: 1000, height: 700 }, multi, DEFAULT_WINDOW_BOUNDS, primary);
  assert.equal(winMinimized.x, Math.floor((1440 - 1000) / 2));
  assert.equal(winMinimized.y, 25 + Math.floor((875 - 700) / 2));

  // 损坏尺寸（负数 / NaN）与超小屏安全夹紧
  const tiny = [{ id: 9, workArea: { x: 0, y: 0, width: 640, height: 480 } }];
  const recovered = normalizeWindowBounds({ x: 10, y: 10, width: -500, height: Number.NaN }, tiny);
  assert.equal(recovered.width, 640);
  assert.equal(recovered.height, 480);
  assert.equal(recovered.x, 0);
  assert.equal(recovered.y, 0);
  assert.ok(MIN_WINDOW_WIDTH >= 720 && MIN_WINDOW_HEIGHT >= 520);
});

test('writeFileAtomic retries transient Windows rename locks and writeJsonAtomic serializes concurrent writes', async () => {
  const dir = await mkdtemp(join(tmpdir(), 'pilot-atomic-'));
  try {
    const target = join(dir, 'state.json');
    await writeFileAtomic(target, '{"v":1}');
    assert.equal(await readFile(target, 'utf8'), '{"v":1}');
    assert.deepEqual(await readdir(dir), ['state.json']);

    // 模拟 Windows 杀毒软件短暂占锁 EPERM / EBUSY，第 3 次 rename 成功
    let renameAttempts = 0;
    const realFs = await import('node:fs/promises');
    await writeFileAtomic(target, '{"v":2}', {
      platform: 'win32',
      delayFn: async () => {},
      fsOps: {
        mkdir: realFs.mkdir,
        writeFile: realFs.writeFile,
        rm: realFs.rm,
        rename: async (src, dst) => {
          renameAttempts += 1;
          if (renameAttempts === 1) throw Object.assign(new Error('locked'), { code: 'EPERM' });
          if (renameAttempts === 2) throw Object.assign(new Error('busy'), { code: 'EBUSY' });
          return realFs.rename(src, dst);
        }
      }
    });
    assert.equal(renameAttempts, 3);
    assert.equal(await readFile(target, 'utf8'), '{"v":2}');

    // 持续失败时清理 .tmp 且保留原文件完好
    await assert.rejects(() => writeFileAtomic(target, '{"v":3}', {
      platform: 'win32',
      retryDelaysMs: [1, 1],
      delayFn: async () => {},
      fsOps: {
        mkdir: realFs.mkdir,
        writeFile: realFs.writeFile,
        rm: realFs.rm,
        rename: async () => { throw Object.assign(new Error('locked'), { code: 'EACCES' }); }
      }
    }));
    assert.equal(await readFile(target, 'utf8'), '{"v":2}');
    assert.deepEqual(await readdir(dir), ['state.json']);

    // 并发 writeJsonAtomic 串行合并，最终落盘最新值
    await Promise.all([
      writeJsonAtomic(target, { step: 1 }),
      writeJsonAtomic(target, { step: 2 }),
      writeJsonAtomic(target, { step: 3 })
    ]);
    assert.deepEqual(JSON.parse(await readFile(target, 'utf8')), { step: 3 });
  } finally {
    await rm(dir, { recursive: true, force: true });
  }
});

test('createWindowStateStore debounces saves, ignores minimized/fullscreen pollution, and flushes on exit', async () => {
  const dir = await mkdtemp(join(tmpdir(), 'pilot-winstate-'));
  try {
    const filePath = join(dir, 'window-bounds.json');
    const legacyPath = join(dir, 'legacy-bounds.json');
    await writeFile(legacyPath, JSON.stringify({ x: 100, y: 80, width: 1100, height: 760, maximized: false }));
    const store = createWindowStateStore({ filePath, legacyFilePath: legacyPath, debounceMs: 50 });

    // 首次启动可从旧路径单向迁移
    const loaded = await store.load();
    assert.equal(loaded.x, 100);

    let bounds = { x: 150, y: 120, width: 1200, height: 800 };
    let minimized = false;
    let maximized = false;
    let fullScreen = false;
    const fakeWin = {
      isDestroyed: () => false,
      isMinimized: () => minimized,
      isMaximized: () => maximized,
      isFullScreen: () => fullScreen,
      getBounds: () => bounds,
      getNormalBounds: () => ({ x: 150, y: 120, width: 1200, height: 800 })
    };

    store.scheduleSave(fakeWin);
    // 模拟 Windows 最小化坐标 (-32000, -32000)：必须忽略，不能覆盖正常位置
    minimized = true;
    bounds = { x: -32000, y: -32000, width: 160, height: 28 };
    store.scheduleSave(fakeWin);
    assert.deepEqual(store.getLastSnapshot(), { x: 150, y: 120, width: 1200, height: 800, isMaximized: false });

    // 最大化时保留正常还原尺寸并标记 isMaximized=true
    minimized = false;
    maximized = true;
    bounds = { x: 0, y: 0, width: 1920, height: 1040 };
    store.scheduleSave(fakeWin);
    assert.deepEqual(store.getLastSnapshot(), { x: 150, y: 120, width: 1200, height: 800, isMaximized: true });

    // 退出前 flush 取消防抖并立即落盘最新快照
    const flushed = await store.flush(fakeWin);
    assert.equal(flushed, true);
    assert.deepEqual(JSON.parse(await readFile(filePath, 'utf8')), {
      x: 150, y: 120, width: 1200, height: 800, isMaximized: true
    });

    // 损坏 JSON 时安全返回 null
    await writeFile(filePath, '{corrupted');
    const brokenStore = createWindowStateStore({ filePath });
    assert.equal(await brokenStore.load(), null);
  } finally {
    await rm(dir, { recursive: true, force: true });
  }
});

test('terminateProcessTree cleanly terminates Windows and POSIX process trees with escalation', async () => {
  // 无效 PID 直接安全返回
  assert.deepEqual(await terminateProcessTree(0), { ok: true, alreadyExited: true, forced: false });
  assert.deepEqual(await terminateProcessTree(-5), { ok: true, alreadyExited: true, forced: false });

  // Windows：先 taskkill /T 温和退出，超时升级 /T /F，且带 windowsHide: true
  const winCalls = [];
  let winNow = 0;
  const winRes = await terminateProcessTree(4321, {
    platform: 'win32',
    graceMs: 200,
    pollMs: 100,
    nowFn: () => winNow,
    delayFn: async (ms) => { winNow += ms; },
    killFn: () => {},
    execFileFn: async (cmd, args, opts) => {
      winCalls.push({ cmd, args, windowsHide: opts.windowsHide });
      return { stdout: '', stderr: '' };
    }
  });
  assert.equal(winRes.forced, true);
  assert.deepEqual(winCalls, [
    { cmd: 'taskkill', args: ['/pid', '4321', '/T'], windowsHide: true },
    { cmd: 'taskkill', args: ['/pid', '4321', '/T', '/F'], windowsHide: true }
  ]);

  // Windows：taskkill /T 遇无窗口子进程返回退出码 1 时不能直接抛错，应宽限后升级 /T /F
  const winCode1Calls = [];
  let winCode1Now = 0;
  const winCode1Res = await terminateProcessTree(4322, {
    platform: 'win32',
    graceMs: 100,
    pollMs: 50,
    nowFn: () => winCode1Now,
    delayFn: async (ms) => { winCode1Now += ms; },
    killFn: () => {},
    execFileFn: async (cmd, args) => {
      winCode1Calls.push(args);
      if (!args.includes('/F')) throw Object.assign(new Error('requires /F'), { code: 1 });
      return { stdout: '', stderr: '' };
    }
  });
  assert.equal(winCode1Res.forced, true);
  assert.deepEqual(winCode1Calls, [['/pid', '4322', '/T'], ['/pid', '4322', '/T', '/F']]);

  // Windows：taskkill 退出码 128 视为目标已退出，不报错
  const winAlready = await terminateProcessTree(4321, {
    platform: 'win32',
    execFileFn: async () => { throw Object.assign(new Error('not found'), { code: 128 }); }
  });
  assert.deepEqual(winAlready, { ok: true, alreadyExited: true, forced: false });

  // POSIX（macOS/Linux）：先向 -pid 发 SIGTERM，ESRCH 回退 pid，超时升级 SIGKILL
  const posixSignals = [];
  let posixNow = 0;
  const posixRes = await terminateProcessTree(9876, {
    platform: 'linux',
    graceMs: 150,
    pollMs: 100,
    nowFn: () => posixNow,
    delayFn: async (ms) => { posixNow += ms; },
    killFn: (target, sig) => {
      posixSignals.push([target, sig]);
      if (target < 0) throw Object.assign(new Error('no group'), { code: 'ESRCH' });
    }
  });
  assert.equal(posixRes.forced, true);
  assert.deepEqual(posixSignals[0], [-9876, 'SIGTERM']);
  assert.deepEqual(posixSignals[1], [9876, 'SIGTERM']);
  assert.equal(posixSignals.at(-1)[1], 'SIGKILL');

  // POSIX：温和 SIGTERM 后进程退出（kill(pid, 0) 报 ESRCH），不发 SIGKILL
  let alive = true;
  const gracefulSignals = [];
  const posixGraceful = await terminateProcessTree(5555, {
    platform: 'darwin',
    graceMs: 300,
    pollMs: 50,
    delayFn: async () => { alive = false; },
    killFn: (target, sig) => {
      gracefulSignals.push([target, sig]);
      if (sig === 0 && !alive) throw Object.assign(new Error('gone'), { code: 'ESRCH' });
    }
  });
  assert.deepEqual(posixGraceful, { ok: true, alreadyExited: false, forced: false });
  assert.ok(!gracefulSignals.some(([, sig]) => sig === 'SIGKILL'));
});

test('createShutdownCoordinator deduplicates re-entry, isolates step errors, and enforces watchdog timeout', async () => {
  const ran = [];
  const errors = [];
  const coord = createShutdownCoordinator({
    timeoutMs: 1000,
    onError: (name, err) => errors.push(`${name}:${err.message}`),
    steps: [
      { name: 'first', run: async () => { ran.push('first'); } },
      { name: 'broken', run: () => { throw new Error('boom'); } },
      { name: 'last', run: () => { ran.push('last'); } }
    ]
  });
  const [a, b] = await Promise.all([coord.run('SIGTERM'), coord.run('will-quit')]);
  assert.deepEqual(a, { ok: true, forced: false });
  assert.deepEqual(b, { ok: true, forced: false });
  assert.deepEqual(ran, ['first', 'last']);
  assert.deepEqual(errors, ['broken:boom']);
  assert.equal(coord.isCompleted(), true);

  let forcedReason = '';
  const stalled = createShutdownCoordinator({
    timeoutMs: 30,
    onForceExit: (reason) => { forcedReason = reason; },
    steps: [{ name: 'hang', run: () => new Promise(() => {}) }]
  });
  void stalled.run('SIGINT');
  await new Promise((resolve) => setTimeout(resolve, 60));
  assert.equal(forcedReason, 'SIGINT');
});

test('createCrashRecoveryPolicy rate-limits auto reloads and falls back safely', () => {
  let now = 1000;
  const policy = createCrashRecoveryPolicy({ windowMs: 60_000, maxAutoReloads: 2, backoffMs: [300, 1200], nowFn: () => now });
  assert.equal(policy.onCrash({ reason: 'clean-exit' }).action, 'ignore');
  assert.equal(policy.onCrash({ reason: 'crashed', quitting: true }).action, 'ignore');

  const first = policy.onCrash({ reason: 'oom', exitCode: 137 });
  assert.equal(first.action, 'reload');
  assert.equal(first.delayMs, 300);

  now += 5000;
  const second = policy.onCrash({ reason: 'crashed', exitCode: 1 });
  assert.equal(second.action, 'reload');
  assert.equal(second.delayMs, 1200);

  now += 5000;
  const third = policy.onCrash({ reason: 'crashed', exitCode: 1 });
  assert.equal(third.action, 'fallback');

  // 超过滑动窗口后恢复自动重试额度
  now += 70_000;
  assert.equal(policy.onCrash({ reason: 'crashed' }).action, 'reload');
});

test('createStartupTracker records idempotent monotonic milestones and durations', () => {
  let clock = 12.5;
  const tracker = createStartupTracker({ nowFn: () => clock, startedAt: '2026-12-07T00:00:00.000Z' });
  tracker.mark('mainEvaluated');
  clock = 18.25;
  tracker.mark('cdpPortReady');
  clock = 120.5;
  tracker.mark('appReady');
  clock = 185;
  tracker.mark('windowCreated');
  clock = 190;
  tracker.mark('loadStarted');
  clock = 210;
  tracker.mark('controlServerReady');
  clock = 320;
  tracker.mark('backendReady');
  clock = 340;
  tracker.mark('domReady');
  clock = 450;
  tracker.mark('firstScreenReady');
  // 重复 mark 不覆盖冷启动值
  clock = 9999;
  tracker.mark('firstScreenReady');
  tracker.markReload();

  const snap = tracker.snapshot();
  assert.equal(snap.clock, 'monotonic-performance-now');
  assert.equal(snap.milestonesMs.firstScreenReady, 450);
  assert.equal(snap.durationsMs.appReadyToWindowMs, 64.5);
  assert.equal(snap.durationsMs.loadStartToFirstScreenMs, 260);
  assert.equal(snap.durationsMs.totalToFirstScreenMs, 450);
  assert.equal(snap.reloadCount, 1);
});

test('desktop diagnostic snapshot scrubs secrets/cookies/paths and supports both online and offline export', async () => {
  const dir = await mkdtemp(join(tmpdir(), 'pilot-diag-'));
  try {
    const launchLog = join(dir, 'desktop-launch.log');
    // 构造超过 32 KiB 的日志，验证尾部读取丢弃被截断的首行且仅保留完整行
    const padding = '0'.repeat(34 * 1024) + '\n';
    await writeFile(launchLog, padding + [
      'start with Authorization: Token secretTok9999 and Cookie: PILOT_LOCAL_GUARD=cook123; JSESSIONID=js999',
      'Set-Cookie: sid=sessSecret456; HttpOnly',
      'Basic dXNlcjpwYXNz and -----BEGIN PRIVATE KEY-----\nabc123\n-----END PRIVATE KEY-----',
      'failed at /Users/alice/projects/pilot and /home/bob/.pilot and C:\\Users\\John Doe\\AppData',
      'url https://ghp_onlyToken123456@github.com/org/repo?state=st123&code=cd456&key=ky789&controlToken=ctrlTok88888',
      'pair pilot://pair/AbCdEfGhIjKlMnOpQrStUvWxYz and password="my secret pass"',
      'keys sk-live-secret1234567890 AKIAIOSFODNN7EXAMPLE AIzaSyAbCdEfGhIjKlMnOpQrStUv ASIAIOSFODNN7EXAMPLE npm_abcdef12345678',
      'normal mvn -q test -> exit 1'
    ].join('\n'));

    const runtimeToken = 'a1b2c3d4e5f6a1b2c3d4e5f6a1b2c3d4e5f6a1b2c3d4e5f6';
    const scrubOptions = {
      homeDir: 'C:\\Users\\John Doe',
      secrets: [runtimeToken]
    };

    // 1. 在线模式：合并后端诊断包并二次脱敏（含 URL 敏感 query、双层转义引号、尾部反斜杠与含空格用户名）
    const online = await buildDesktopDiagnosticSnapshot({
      appVersion: '1.2.3',
      workbenchOrigin: 'http://127.0.0.1:9999',
      launchLogPath: launchLog,
      serverExportUrl: 'http://127.0.0.1:9999/api/diagnostics/export',
      tabs: [{ id: 't1', title: 'OAuth', url: 'https://a.test/cb?state=oauthState99&token=oauthTok88' }],
      events: [
        { at: '2026-12-07T00:00:00Z', kind: 'error', detail: `token=${runtimeToken} C:\\Users\\John Doe\\work` },
        { at: '2026-12-07T00:00:01Z', kind: 'tail', detail: 'Authorization: Token tailSecret77\\' },
        { at: '2026-12-07T00:00:02Z', kind: 'quote', detail: '{"password":"my \\"quoted\\" secret"}' }
      ],
      fetchImpl: async () => ({
        ok: true,
        status: 200,
        text: async () => JSON.stringify({
          sanitized: true,
          cookie: 'backendCookie=secret',
          note: 'Cookie: sid=inlineCookie777 | Authorization: ApiKey backKey123 | password="nested secret 456"',
          endPath: '/Users/alice',
          endQuery: 'https://x.test/?controlToken=endCtrl99'
        })
      }),
      scrubOptions
    });

    assert.equal(online.bundle.mode, 'online');
    assert.equal(online.bundle.server.reachable, true);
    const parsedOnline = JSON.parse(online.serialized);
    assert.equal(parsedOnline.sanitized, true);
    assert.equal(parsedOnline.desktop.launchLogTail.some((line) => /^0{100,}$/.test(line)), false, '截断首行必须被丢弃');
    // 严格 JSON 合法且二次脱敏幂等
    assert.equal(sanitizeDesktopText(online.serialized, scrubOptions), online.serialized);
    assert.doesNotThrow(() => JSON.parse(sanitizeDesktopText(online.serialized, scrubOptions)));
    // 验证线性时间：长串空白无 ReDoS
    const longSpaces = 'Authorization: Token ' + ' '.repeat(20_000) + 'end';
    assert.ok(sanitizeDesktopText(longSpaces).includes('[已遮挡]'));
    for (const leaked of [
      'secretTok9999', 'cook123', 'js999', 'sessSecret456', 'dXNlcjpwYXNz', 'BEGIN PRIVATE KEY',
      'alice', 'bob', 'John Doe', 'Doe', 'oauthState99', 'oauthTok88', 'st123', 'cd456', 'ky789',
      'ghp_onlyToken123456', 'ctrlTok88888', 'AbCdEfGhIjKlMnOpQrStUvWxYz', 'my secret pass',
      'sk-live-secret1234567890', 'AKIAIOSFODNN7EXAMPLE', 'AIzaSyAbCdEfGhIjKlMnOpQrStUv',
      'ASIAIOSFODNN7EXAMPLE', 'npm_abcdef12345678', runtimeToken, 'tailSecret77', 'quoted',
      'backendCookie', 'backKey123', 'inlineCookie777', 'nested secret 456', 'endCtrl99'
    ]) {
      assert.equal(online.serialized.includes(leaked), false, `诊断快照不能泄露: ${leaked}`);
    }
    assert.match(online.serialized, /mvn -q test -> exit 1/);

    // 2. 离线模式：后端不可达时仍输出完整脱敏桌面快照
    const offline = await buildDesktopDiagnosticSnapshot({
      workbenchOrigin: 'http://127.0.0.1:9999',
      launchLogPath: launchLog,
      serverExportUrl: 'http://127.0.0.1:9999/api/diagnostics/export',
      fetchImpl: async () => { throw new Error('ECONNREFUSED'); },
      scrubOptions
    });
    assert.equal(offline.bundle.mode, 'offline-desktop-only');
    assert.equal(offline.bundle.server.reachable, false);
    assert.equal(offline.bundle.server.bundle, null);
    assert.ok(offline.bundle.desktop.launchLogTail.length >= 6);

    // 3. 导出流程：取消不写盘，确认则原子落盘
    const outPath = join(dir, 'diag-out.json');
    const canceled = await exportDesktopDiagnostics({
      showSaveDialog: async () => ({ canceled: true, filePath: '' }),
      buildSnapshot: async () => offline
    });
    assert.deepEqual(canceled, { ok: true, canceled: true });

    const saved = await exportDesktopDiagnostics({
      showSaveDialog: async () => ({ canceled: false, filePath: outPath }),
      buildSnapshot: async () => offline
    });
    assert.equal(saved.ok, true);
    assert.equal(saved.path, outPath);
    assert.equal(saved.mode, 'offline-desktop-only');
    assert.equal(JSON.parse(await readFile(outPath, 'utf8')).sanitized, true);
  } finally {
    await rm(dir, { recursive: true, force: true });
  }
});

test('关闭窗口仅在已创建系统托盘且启用时隐藏', () => {
  assert.equal(shouldHideOnClose({ minimizeToTray: true, trayAvailable: true }), true);
  assert.equal(shouldHideOnClose({ minimizeToTray: true, trayAvailable: false }), false);
  assert.equal(shouldHideOnClose({ minimizeToTray: false, trayAvailable: true }), false);
});

test('buildTrayMenuTemplate reflects runtime counts, pending shortcut, diagnostics export, and prefs', () => {
  let called = '';
  const items = buildTrayMenuTemplate({
    runningCount: 2,
    pendingCount: 1,
    dndActive: true,
    keepAwake: true,
    windowVisible: false,
    handlers: {
      focusPending: () => { called = 'pending'; },
      toggleDnd: () => { called = 'dnd'; },
      exportDiagnostics: () => { called = 'diag'; }
    }
  });
  assert.match(items[0].label, /1 项待处理/);
  assert.match(items[0].label, /2 项执行中/);
  assert.equal(formatTrayStatus({ pendingCount: 1, runningCount: 2 }, { separator: ' / ', prefix: 'Pilot · ', idle: 'Pilot 工作台' }), 'Pilot · 1 项待处理 / 2 项执行中');
  assert.equal(formatTrayStatus({}, { separator: ' / ', prefix: 'Pilot · ', idle: 'Pilot 工作台' }), 'Pilot 工作台');
  const showItem = items.find((i) => i.label === '显示主窗口');
  assert.ok(showItem);
  const pendingItem = items.find((i) => i.label?.includes('处理待确认事项'));
  assert.ok(pendingItem);
  pendingItem.click();
  assert.equal(called, 'pending');
  const diagItem = items.find((i) => i.label?.includes('诊断快照'));
  assert.ok(diagItem);
  diagItem.click();
  assert.equal(called, 'diag');
  const dndItem = items.find((i) => i.label?.includes('勿扰'));
  assert.equal(dndItem.checked, true);
});

test('power awake controller holds suspension lock only while keepAwake && runningCount > 0', () => {
  const calls = [];
  const fakeBlocker = {
    start(type) { calls.push(['start', type]); return 77; },
    isStarted(id) { return id === 77 && calls.some((c) => c[0] === 'start') && !calls.some((c) => c[0] === 'stop'); },
    stop(id) { calls.push(['stop', id]); }
  };
  const ctrl = createPowerAwakeController({ powerSaveBlocker: fakeBlocker });
  assert.equal(ctrl.update({ keepAwake: false, runningCount: 2 }), false);
  assert.equal(calls.length, 0);

  assert.equal(ctrl.update({ keepAwake: true, runningCount: 2 }), true);
  assert.equal(ctrl.isActive(), true);
  assert.deepEqual(calls, [['start', 'prevent-app-suspension']]);

  // 重复刷新 runningCount 不重复申请
  assert.equal(ctrl.update({ keepAwake: true, runningCount: 1 }), true);
  assert.equal(calls.length, 1);

  assert.equal(ctrl.update({ keepAwake: true, runningCount: 0 }), false);
  assert.equal(ctrl.isActive(), false);
  assert.deepEqual(calls.at(-1), ['stop', 77]);
});

test('offline reconnector probes healthUrl and fires onReady once healthy', async () => {
  let checks = 0;
  let recovered = 0;
  const reconnector = createOfflineReconnector({
    healthUrl: 'http://127.0.0.1:9999/api/health',
    initialDelaysMs: [5000],
    intervalMs: 5000,
    fetchImpl: async () => {
      checks += 1;
      return { ok: checks >= 2 };
    },
    onReady: () => { recovered += 1; }
  });
  reconnector.start();
  assert.equal(reconnector.isActive(), true);
  assert.equal(await reconnector.probe(), false);
  assert.equal(recovered, 0);
  assert.equal(await reconnector.probe(), true);
  assert.equal(recovered, 1);
  assert.equal(reconnector.isActive(), false);
});

test('windowChromeOptions and theme background adapt cleanly across macOS, Windows, Linux and smoke', () => {
  assert.equal(THEME_BACKGROUNDS.dark, '#0e0e10');
  assert.equal(THEME_BACKGROUNDS.light, '#f6f6f8');
  assert.equal(resolveThemeMode('dark', false), 'dark');
  assert.equal(resolveThemeMode('light', true), 'light');
  assert.equal(resolveThemeMode('system', true), 'dark');
  assert.equal(resolveThemeBackground('light', true), '#f6f6f8');
  assert.equal(resolveThemeBackground('dark', false), '#0e0e10');

  const mac = windowChromeOptions({ platform: 'darwin', dark: false, smoke: false });
  assert.equal(mac.titleBarStyle, 'hiddenInset');
  assert.equal(mac.integratedTitleBar, true);
  assert.equal(mac.chromePlatform, 'darwin');
  assert.equal(mac.backgroundColor, '#f6f6f8');
  assert.deepEqual(mac.trafficLightPosition, { x: 14, y: 12 });

  const win = windowChromeOptions({ platform: 'win32', dark: true, smoke: false });
  assert.equal(win.titleBarStyle, 'hidden');
  assert.equal(win.integratedTitleBar, true);
  assert.equal(win.chromePlatform, 'win32');
  assert.equal(win.titleBarOverlay.color, '#0e0e10');
  assert.equal(win.titleBarOverlay.height, 36);

  const winLight = windowChromeOptions({ platform: 'win32', dark: false, smoke: false });
  assert.equal(winLight.titleBarOverlay.color, '#f6f6f8');

  const linux = windowChromeOptions({ platform: 'linux', dark: false, smoke: false });
  assert.equal(linux.titleBarStyle, undefined);
  assert.equal(linux.integratedTitleBar, false);
  assert.equal(linux.chromePlatform, 'standard');

  const smokeOpts = windowChromeOptions({ platform: 'darwin', dark: true, smoke: true });
  assert.equal(smokeOpts.integratedTitleBar, false);
  assert.equal(smokeOpts.titleBarStyle, undefined);
});

test('createThemeSyncController tracks themeMode, reacts to nativeTheme updates in system mode, and cleans up on destroy', () => {
  class FakeNativeTheme extends EventEmitter {
    constructor() {
      super();
      this._source = 'system';
      this.shouldUseDarkColors = false;
    }
    get themeSource() { return this._source; }
    set themeSource(value) {
      this._source = value;
      // 模拟 Electron 在写入 themeSource 时同步派发 updated：不应导致 onApply 重复触发
      this.emit('updated');
    }
  }

  const fakeNative = new FakeNativeTheme();
  const applied = [];
  const ctrl = createThemeSyncController({
    nativeTheme: fakeNative,
    platform: 'win32',
    smoke: false,
    onApply: (state) => applied.push(state)
  });

  // 切入 system 模式：当前系统为浅色
  ctrl.apply('system');
  assert.equal(ctrl.getThemeMode(), 'system');
  assert.equal(applied.length, 1);
  assert.equal(applied.at(-1).dark, false);
  assert.equal(applied.at(-1).chrome.titleBarOverlay.color, '#f6f6f8');

  // OS 实时切换至深色：system 模式下自动同步窗口与标题栏底色
  fakeNative.shouldUseDarkColors = true;
  fakeNative.emit('updated');
  assert.equal(applied.length, 2);
  assert.equal(applied.at(-1).dark, true);
  assert.equal(applied.at(-1).chrome.backgroundColor, '#0e0e10');
  assert.equal(applied.at(-1).chrome.titleBarOverlay.color, '#0e0e10');

  // 显式锁定浅色模式后，系统主题波动不再覆盖
  ctrl.apply('light');
  assert.equal(applied.length, 3);
  assert.equal(applied.at(-1).dark, false);
  fakeNative.shouldUseDarkColors = true;
  fakeNative.emit('updated');
  assert.equal(applied.length, 3);

  // 切回 system 后注销监听：destroy 后不再响应 nativeTheme.updated
  ctrl.apply('system');
  assert.equal(applied.length, 4);
  ctrl.destroy();
  assert.equal(fakeNative.listenerCount('updated'), 0);
  fakeNative.shouldUseDarkColors = false;
  fakeNative.emit('updated');
  assert.equal(applied.length, 4);
});

test('createElementPicker deduplicates re-entry and cancels cleanly on navigation, destroy, and timeout', async () => {
  function makeFakeTab() {
    const emitter = new EventEmitter();
    const calls = [];
    let destroyed = false;
    let focused = 0;
    const contents = Object.assign(emitter, {
      isDestroyed: () => destroyed,
      focus: () => { focused += 1; },
      executeJavaScriptInIsolatedWorld: (worldId, scripts) => {
        const code = scripts[0]?.code || '';
        const deferred = {};
        deferred.promise = new Promise((resolve, reject) => {
          deferred.resolve = resolve;
          deferred.reject = reject;
        });
        calls.push({ worldId, code, deferred });
        return deferred.promise;
      }
    });
    return {
      tab: { id: 'tab-1', view: { webContents: contents } },
      contents,
      calls,
      getFocused: () => focused,
      markDestroyed: () => {
        destroyed = true;
        emitter.emit('destroyed');
      }
    };
  }

  // 1. 同标签页重入：旧拾取立刻取消，新拾取完成且不泄漏监听器
  const picker = createElementPicker({ timeoutMs: 5000 });
  const fixture1 = makeFakeTab();
  const firstPick = picker.pick(fixture1.tab);
  assert.equal(picker.isActive(fixture1.tab), true);
  assert.equal(fixture1.getFocused(), 1);

  const secondPick = picker.pick(fixture1.tab);
  assert.deepEqual(await firstPick, { ok: false, canceled: true });
  assert.equal(fixture1.contents.listenerCount('did-start-navigation'), 1);
  assert.equal(fixture1.contents.listenerCount('destroyed'), 1);

  fixture1.calls[1].deferred.resolve({ ok: true, text: '页面元素：button\n选择器：#submit' });
  assert.deepEqual(await secondPick, { ok: true, text: '页面元素：button\n选择器：#submit' });
  assert.equal(picker.isActive(fixture1.tab), false);
  assert.equal(fixture1.contents.listenerCount('did-start-navigation'), 0);
  assert.equal(fixture1.contents.listenerCount('destroyed'), 0);

  // 2. 子框架与同文档导航不中断，主框架跳转立刻取消并触发远端清理
  const fixture2 = makeFakeTab();
  const navPick = picker.pick(fixture2.tab);
  fixture2.contents.emit('did-start-navigation', { isMainFrame: false, isSameDocument: false });
  fixture2.contents.emit('did-start-navigation', { isMainFrame: true, isSameDocument: true });
  assert.equal(picker.isActive(fixture2.tab), true);
  fixture2.contents.emit('did-start-navigation', { isMainFrame: true, isSameDocument: false });
  assert.deepEqual(await navPick, { ok: false, canceled: true });
  assert.equal(fixture2.calls.at(-1).code, PICK_ELEMENT_CLEANUP_SCRIPT);
  assert.equal(fixture2.contents.listenerCount('did-start-navigation'), 0);

  // 3. 标签销毁时 Promise 立刻结束，永不挂起
  const fixture3 = makeFakeTab();
  const destroyPick = picker.pick(fixture3.tab);
  fixture3.markDestroyed();
  assert.deepEqual(await destroyPick, { ok: false, canceled: true });
  assert.equal(picker.isActive(fixture3.tab), false);

  // 4. 超时兜底自动取消并清理页面监听器（timer 已 unref，测试侧保持事件循环 40ms 观察超时触发）
  const shortPicker = createElementPicker({ timeoutMs: 20 });
  const fixture4 = makeFakeTab();
  const [timedOut] = await Promise.all([
    shortPicker.pick(fixture4.tab),
    new Promise((resolve) => setTimeout(resolve, 40))
  ]);
  assert.deepEqual(timedOut, { ok: false, canceled: true });
  assert.equal(fixture4.calls.at(-1).code, PICK_ELEMENT_CLEANUP_SCRIPT);
  assert.equal(fixture4.contents.listenerCount('did-start-navigation'), 0);
});

test('PICK_ELEMENT_SCRIPT supports Escape cancel, trusted click, cursor/overlay restoration, and re-entry cleanup', async () => {
  function createMockDom(initialCursor = 'pointer') {
    const listeners = new Map();
    const children = [];
    const docEl = {
      style: { cursor: initialCursor },
      appendChild(node) {
        node.parentNode = docEl;
        children.push(node);
      },
      removeChild(node) {
        const idx = children.indexOf(node);
        if (idx >= 0) children.splice(idx, 1);
        node.parentNode = null;
      }
    };
    const document = {
      documentElement: docEl,
      createElement(tag) {
        return {
          tagName: tag.toUpperCase(),
          attributes: {},
          style: {},
          parentNode: null,
          setAttribute(k, v) { this.attributes[k] = v; }
        };
      },
      addEventListener(type, fn, capture) {
        const key = `${type}:${Boolean(capture)}`;
        if (!listeners.has(key)) listeners.set(key, new Set());
        listeners.get(key).add(fn);
      },
      removeEventListener(type, fn, capture) {
        listeners.get(`${type}:${Boolean(capture)}`)?.delete(fn);
      }
    };
    const windowObj = {};
    const context = vm.createContext({
      window: windowObj,
      document,
      CSS: { escape: (v) => String(v) }
    });
    const dispatch = (type, event) => {
      const fns = [...(listeners.get(`${type}:true`) || [])];
      for (const fn of fns) fn(event);
    };
    const activeListenerCount = () => [...listeners.values()].reduce((sum, set) => sum + set.size, 0);
    return { context, windowObj, docEl, children, dispatch, activeListenerCount };
  }

  // 1. Escape 键取消：清理 click/keydown/mousemove、恢复原光标并移除高亮框
  const env1 = createMockDom('pointer');
  const p1 = vm.runInContext(PICK_ELEMENT_SCRIPT, env1.context);
  assert.equal(env1.docEl.style.cursor, 'crosshair');
  assert.equal(env1.children.length, 1);
  assert.equal(env1.activeListenerCount(), 3);

  let prevented = false;
  env1.dispatch('keydown', {
    isTrusted: true,
    key: 'Escape',
    preventDefault: () => { prevented = true; },
    stopPropagation: () => {},
    stopImmediatePropagation: () => {}
  });
  assert.deepEqual({ ...(await p1) }, { ok: false, canceled: true });
  assert.equal(prevented, true);
  assert.equal(env1.docEl.style.cursor, 'pointer');
  assert.equal(env1.children.length, 0);
  assert.equal(env1.activeListenerCount(), 0);
  assert.equal(env1.windowObj.__pilotPickerCleanup, undefined);

  // 2. 重入后先清理上一轮并保留真实原始光标，随后忽略不可信点击并响应可信点击
  const env2 = createMockDom('grab');
  const firstRun = vm.runInContext(PICK_ELEMENT_SCRIPT, env2.context);
  const secondRun = vm.runInContext(PICK_ELEMENT_SCRIPT, env2.context);
  assert.deepEqual({ ...(await firstRun) }, { ok: false, canceled: true });
  assert.equal(env2.children.length, 1);
  assert.equal(env2.activeListenerCount(), 3);

  env2.dispatch('click', {
    isTrusted: false,
    target: { nodeType: 1, tagName: 'BUTTON', id: 'fake', innerText: 'ignored' },
    preventDefault: () => {},
    stopPropagation: () => {}
  });
  assert.equal(env2.activeListenerCount(), 3);

  env2.dispatch('click', {
    isTrusted: true,
    target: { nodeType: 1, tagName: 'BUTTON', id: 'save-btn', innerText: '  保存更改  ' },
    preventDefault: () => {},
    stopPropagation: () => {},
    stopImmediatePropagation: () => {}
  });
  assert.deepEqual({ ...(await secondRun) }, {
    ok: true,
    text: '页面元素：button 文本 "保存更改"\n选择器：#save-btn'
  });
  assert.equal(env2.docEl.style.cursor, 'grab');
  assert.equal(env2.children.length, 0);
  assert.equal(env2.activeListenerCount(), 0);
});

test('createMainProcessErrorHandler keeps unhandledRejection non-fatal and performs controlled exit on uncaughtException', async () => {
  const records = [];
  const dialogs = [];
  const shutdownReasons = [];
  const exitCodes = [];
  let clock = 1000;
  let resolveShutdown;

  const handler = createMainProcessErrorHandler({
    onRecord: (kind, detail) => records.push({ kind, detail }),
    onWriteLog: () => {},
    onShowDialog: (kind, summary) => dialogs.push({ kind, summary }),
    onShutdown: (reason) => new Promise((resolve) => {
      shutdownReasons.push(reason);
      resolveShutdown = resolve;
    }),
    onExit: (code) => exitCodes.push(code),
    now: () => clock,
    throttleMs: 15_000,
    forceExitMs: 500
  });

  // unhandledRejection 节流弹窗，不退出进程
  handler.handleUnhandledRejection(new Error('first async fail'));
  clock += 1000;
  handler.handleUnhandledRejection(new Error('second async fail'));
  assert.equal(records.length, 2);
  assert.equal(dialogs.length, 1);
  assert.deepEqual(exitCodes, []);
  assert.equal(handler.isFatalHandling(), false);

  // uncaughtException 即使在节流窗口内也必须提示一次、去重触发受控关机并以退出码 1 退出
  handler.handleUncaughtException(new Error('fatal boom'));
  handler.handleUncaughtException(new Error('secondary boom'));
  assert.equal(handler.isFatalHandling(), true);
  assert.equal(dialogs.length, 2);
  assert.equal(dialogs[1].kind, 'uncaughtException');
  await new Promise((r) => setTimeout(r, 10));
  assert.deepEqual(shutdownReasons, ['uncaughtException']);
  assert.deepEqual(exitCodes, []);

  resolveShutdown();
  await new Promise((r) => setTimeout(r, 20));
  assert.deepEqual(exitCodes, [1]);

  // 关机卡死时看门狗兜底强退
  const forcedCodes = [];
  const hanging = createMainProcessErrorHandler({
    onShutdown: () => new Promise(() => {}),
    onExit: (code) => forcedCodes.push(code),
    forceExitMs: 30,
    smoke: true
  });
  hanging.handleUncaughtException(new Error('hang'));
  await new Promise((r) => setTimeout(r, 80));
  assert.deepEqual(forcedCodes, [1]);
});
