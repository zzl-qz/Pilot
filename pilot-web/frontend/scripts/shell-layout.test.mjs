import test from 'node:test';
import assert from 'node:assert/strict';
import { readCssBundle } from './css-test-utils.mjs';
import { readFile, readdir } from 'node:fs/promises';
import { join } from 'node:path';
import { fileURLToPath } from 'node:url';

const root = fileURLToPath(new URL('..', import.meta.url));
const componentsDir = join(root, 'src', 'components');
const shellDir = join(componentsDir, 'shell');

async function readText(relPath) {
  if (relPath.endsWith('.css')) return readCssBundle(join(root, relPath));
  return readFile(join(root, relPath), 'utf8');
}

async function listShellTsFiles() {
  const entries = await readdir(shellDir);
  return entries.filter((name) => /\.(ts|tsx)$/.test(name)).map((name) => `src/components/shell/${name}`);
}

test('Shell/Topbar/Sidebar 领地内清零全部裸 <button>', async () => {
  const files = [
    'src/components/App.tsx',
    'src/components/Sidebar.tsx',
    ...(await listShellTsFiles())
  ];
  for (const file of files) {
    const content = await readText(file);
    assert.equal(
      /<button\b/i.test(content),
      false,
      `${file} 不允许存在裸 <button>，应统一迁移到 src/components/ui/ 原语`
    );
  }
});

test('workbench-shell.css 与 sidebar.css 严格遵守 Style 1 语义 Token 护栏', async () => {
  for (const file of ['src/components/workbench-shell.css', 'src/components/sidebar.css']) {
    const raw = await readText(file);
    const css = raw.replace(/\/\*[\s\S]*?\*\//g, '');
    assert.equal(
      /#[0-9a-f]{3,8}\b/i.test(css),
      false,
      `${file} 不允许硬编码 hex 色值`
    );
    assert.equal(
      /\b(?:rgb|rgba|hsl|hsla)\s*\(/i.test(css),
      false,
      `${file} 不允许硬编码 rgb/rgba/hsl 色值`
    );
    assert.equal(
      /backdrop-filter\s*:\s*[^;]*blur\s*\(/i.test(css),
      false,
      `${file} 不允许使用 backdrop-filter: blur`
    );
    assert.equal(
      /\b(?:linear|radial|conic)-gradient\s*\(/i.test(css),
      false,
      `${file} 不允许使用装饰性渐变`
    );
    const fontSizes = [...css.matchAll(/font-size\s*:\s*([0-9.]+)px/gi)].map((m) => Number(m[1]));
    for (const size of fontSizes) {
      assert.ok(size >= 11, `${file} 出现小于 11px 的字号：${size}px`);
    }
  }
});

test('CSS 导入顺序与独立样式装配契约', async () => {
  const app = await readText('src/components/App.tsx');
  const harnessIdx = app.indexOf("import '../harness.css'");
  const shellCssIdx = app.indexOf("import './workbench-shell.css'");
  assert.ok(harnessIdx >= 0 && shellCssIdx > harnessIdx, 'workbench-shell.css 必须在 ../harness.css 之后导入以压制浅色冷灰覆写');

  const sidebar = await readText('src/components/Sidebar.tsx');
  assert.ok(sidebar.includes("import './sidebar.css'"), 'Sidebar.tsx 必须直接导入 ./sidebar.css');
});

test('关键 DOM ID、ARIA、桌面安全区与原语防坑契约', async () => {
  const app = await readText('src/components/App.tsx');
  assert.match(app, /sidebar:\s*248/, 'App.tsx 侧栏默认宽度应与 tokens.css --sidebar-w (248px) 一致');
  assert.match(app, /activity:\s*356/, 'App.tsx 审阅栏默认宽度应与 tokens.css --activity-w (356px) 一致');
  assert.match(app, /className="sidebar-scrim"/, 'App.tsx 必须保留 .sidebar-scrim 抽屉关闭按钮');
  assert.match(app, /label="关闭导航"/, 'sidebar-scrim 必须保留 label="关闭导航"');
  assert.match(app, /id="gutter-left"/, 'App.tsx 必须保留 #gutter-left');
  assert.match(app, /id="gutter-right"/, 'App.tsx 必须保留 #gutter-right');

  const topbar = await readText('src/components/shell/WorkbenchTopbar.tsx');
  for (const id of ['sidebar-toggle', 'workspace-name', 'crumb-title', 'topbar-spotlight', 'refresh-workbench', 'toggle-activity']) {
    assert.ok(topbar.includes(`id="${id}"`), `WorkbenchTopbar 必须保留 #${id}`);
  }

  const runStatus = await readText('src/components/shell/RunStatus.tsx');
  assert.ok(runStatus.includes('StatusPill'), 'RunStatus 应复用 StatusPill 原语');
  assert.ok(runStatus.includes('id="run-state"'), 'RunStatus 必须保留 #run-state');
  assert.ok(runStatus.includes('data-tone={tone}'), 'RunStatus 必须保留 5 态 data-tone 契约');
  assert.ok(runStatus.includes('className="run-state-label"'), 'RunStatus 必须保留 .run-state-label');
  assert.equal(/\bdot\b|\bpulse\b/.test(runStatus), false, 'RunStatus 不应叠加 StatusPill dot/pulse 与 ::before 双点冲突');

  const sidebar = await readText('src/components/Sidebar.tsx');
  assert.ok(sidebar.includes('<summary'), 'Sidebar 必须保留 <summary> 披露语义契约');
  assert.ok(sidebar.includes('aria-label="更多功能"'), 'Sidebar 必须保留 aria-label="更多功能"');
  assert.ok(sidebar.includes('aria-controls="navigation-more-menu"'), 'Sidebar 必须保留 aria-controls="navigation-more-menu"');
  assert.ok(sidebar.includes('id="mobile-connect"'), 'Sidebar 必须保留 #mobile-connect');
  assert.ok(sidebar.includes('aria-current={isActive ? \'page\' : undefined}'), 'SessionRow 必须使用 aria-current="page"');
  assert.ok(sidebar.includes('id="session-empty"'), 'Sidebar 必须保留 #session-empty');
  assert.ok(sidebar.includes('id="workspace-chip"'), 'Sidebar 必须保留 #workspace-chip');

  const shellCss = await readText('src/components/workbench-shell.css');
  assert.ok(shellCss.includes('data-desktop-chrome="darwin"'), 'workbench-shell.css 必须保留 macOS 交通灯安全区');
  assert.ok(
    /html\[data-desktop-chrome="darwin"\] body \.app > \.window-chrome \{[\s\S]*padding-left:\s*78px/.test(shellCss),
    'macOS 交通灯安全区必须落在独立窗口标题带上，而不是塞进应用顶栏'
  );
  assert.ok(shellCss.includes('data-desktop-chrome="win32"'), 'workbench-shell.css 必须保留 Windows 原生标题栏按钮安全区');
  assert.ok(
    /html\[data-desktop-chrome="win32"\] body \.app > \.window-chrome \{[\s\S]*padding-right:\s*140px/.test(shellCss),
    'Windows 原生窗口按钮安全区必须落在独立窗口标题带上'
  );
  assert.match(
    shellCss,
    /html\[data-desktop-chrome\] body \.app > \.window-chrome \{[\s\S]*?-webkit-app-region:\s*drag;/,
    '窗口拖拽区必须落在独立 .window-chrome 标题带上'
  );
  assert.match(
    shellCss,
    /html\[data-desktop-chrome\] body \.app > \.topbar \{[\s\S]*?-webkit-app-region:\s*no-drag;/,
    '应用顶栏整条必须为 no-drag，避免 Electron 拖拽区滞后吞掉审阅等顶栏按钮点击'
  );
  assert.equal(/\btooltip=/.test(topbar), false, 'WorkbenchTopbar 应使用原生 title 而不是 Astryx popover tooltip，避免顶层弹层干扰点击');
  assert.ok(shellCss.includes('prefers-reduced-motion: reduce'), 'workbench-shell.css 必须保留 reduced-motion 守卫');

  assert.ok(app.includes('<WindowChrome />'), 'App.tsx 必须渲染窗口标题带容器');
  const shellCssBase = await readText('src/styles.css');
  assert.match(
    shellCssBase,
    /grid-template-rows:\s*var\(--window-chrome-h\)\s+var\(--toolbar-h\)\s+minmax\(0,\s*1fr\)/,
    'styles.css 必须把窗口层、顶栏、内容拆成三行，窗口层默认高度为 0'
  );
  assert.match(
    shellCssBase,
    /html\[data-theme\] \.app > \.window-chrome \{ display: none; \}/,
    '网页与 Linux 系统标题栏下不渲染窗口层'
  );
});

test('60fps 标量 selector 订阅纪律守卫', async () => {
  const app = await readText('src/components/App.tsx');
  assert.equal(/useStore\(\(state\)\s*=>\s*state\.running\)/.test(app), false, 'App.tsx 不应直接订阅 state.running');
  assert.equal(/useStore\(\(state\)\s*=>\s*state\.ui\.notice\)/.test(app), false, 'App.tsx 不应直接订阅 state.ui.notice');
  assert.equal(/useStore\(\(state\)\s*=>\s*state\.sessionTitle\)/.test(app), false, 'App.tsx 不应直接订阅 state.sessionTitle');

  const runStatus = await readText('src/components/shell/RunStatus.tsx');
  assert.equal(/useStore\([^)]*lastEventAt/.test(runStatus), false, 'RunStatus 绝不能订阅 60fps 刷新的 lastEventAt');

  const sidebar = await readText('src/components/Sidebar.tsx');
  assert.equal(/useStore\(\(state\)\s*=>\s*state\.ui\.connection\)/.test(sidebar), false, 'Sidebar 应拆分 connection.status 与 connection.text 标量订阅');
  assert.ok(sidebar.includes('memo(function SessionRow({ session, isActive'), 'SessionRow 应接收标量 isActive 以保证 React.memo 有效隔离重渲染');
});

test('通知条限定在对话列内不遮挡右侧审阅栏，窄屏审阅抽屉对齐顶栏并带背景遮罩', async () => {
  const app = await readText('src/components/App.tsx');
  assert.match(app, /className="inspector-scrim"/, '窄屏展开审阅抽屉时必须渲染 .inspector-scrim 遮罩');
  assert.match(app, /label="关闭审阅面板"/, 'inspector-scrim 必须提供明确的无障碍关闭标签');

  const shellCss = await readText('src/components/workbench-shell.css');
  assert.match(
    shellCss,
    /\.app:not\(\.inspector-collapsed\):not\(\.review-expanded\)\s+\.notice\s*\{[\s\S]*?left:\s*calc\(\(100%\s*-\s*var\(--activity-w,\s*356px\)\)\s*\/\s*2\)/,
    '审阅面板展开时通知条必须收在左侧对话列居中，不覆盖右侧审阅页签'
  );
  assert.match(
    shellCss,
    /\.app\s+\.inspector-scrim\.pilot-btn\s*\{[\s\S]*?z-index:\s*31;/,
    'inspector-scrim 应位于审阅抽屉之下并覆盖主对话区'
  );
  assert.match(
    shellCss,
    /@media\s*\(max-width:\s*640px\)\s*\{[\s\S]*?\.activity\.inspector[\s\S]*?width:\s*100vw;/,
    '640px 以下超窄屏审阅抽屉应铺满 100vw，避免右侧残余细缝'
  );

  const baseCss = await readText('src/styles.css');
  assert.doesNotMatch(baseCss, /\.activity\s*\{[^}]*top:\s*50px/, '窄屏审阅抽屉必须使用 top: var(--shell-top)，不能硬编码 50px 留出缝隙');
  assert.match(
    baseCss,
    /\.activity\s*\{[^}]*top:\s*var\(--shell-top\)/,
    '窄屏审阅抽屉应紧贴顶栏底部'
  );
});

test('恢复宽面板或缩窗时，三栏给对话留足空间并保留用户原宽度', async () => {
  const { fitWorkbench } = await import('../src/lib/layout.ts');
  const saved = { sidebarW: 496, activityW: 555 };
  for (const width of [961, 1000, 1050, 1179, 1180, 1440, 1920]) {
    for (const sidebar of [true, false]) {
      const fit = fitWorkbench(width, saved, sidebar, true, 460);
      assert.ok(fit.sidebar >= 200 && fit.sidebar <= 520);
      assert.ok(fit.activity >= 280 && fit.activity <= 760);
      assert.ok(fit.content >= 420, String(width));
      assert.equal(fit.content + fit.activity + (sidebar ? fit.sidebar + 10 : 18), width);
    }
  }
  assert.deepEqual(saved, { sidebarW: 496, activityW: 555 });
  assert.equal(fitWorkbench(1600, saved, true, true, 460).activity, 555);
  assert.equal(fitWorkbench(1000, saved, true, false, 460).sidebar, 496);
  assert.equal(fitWorkbench(1440, { sidebarW: null, activityW: 300 }, true, true, 540).activity, 300);
  assert.equal(fitWorkbench(1440, { sidebarW: 9999, activityW: -2 }, true, true, 540).activity, 280);
});

test('对照候选跳过空白、归档和旁支会话，优先选分叉来源与同项目', async () => {
  const { comparisonOptions } = await import('../src/lib/project/sessions.ts');
  const sessions = [
    { id: 'main', projectId: 'p', forkedFromSessionId: 'origin' },
    { id: 'archived', archived: true }, { id: 'blank', isBlank: true }, { id: 'side' },
    { id: 'other', projectId: 'q' }, { id: 'same', projectId: 'p' }, { id: 'origin' }
  ];
  const sideChats = [{ id: 'side' }];
  const { choices, preferred } = comparisonOptions(sessions, 'main', sideChats);
  assert.deepEqual(choices.map(row => row.id), ['other', 'same', 'origin']);
  assert.equal(preferred.id, 'origin');
  assert.equal(comparisonOptions(sessions.slice(0, -1), 'main', sideChats).preferred.id, 'same');
  assert.equal(comparisonOptions(sessions.slice(0, 4), 'main', sideChats).preferred, undefined);
});
