import assert from 'node:assert/strict';
import { readCssBundle } from './css-test-utils.mjs';
import { readFile } from 'node:fs/promises';
import * as nodeModule from 'node:module';
import test from 'node:test';

nodeModule.registerHooks?.({
  load(url, context, nextLoad) {
    if (url.endsWith('.css')) return { format: 'module', shortCircuit: true, source: 'export default {};' };
    return nextLoad(url, context);
  }
});

const ROOT = new URL('..', import.meta.url);

function ensureNodeBrowserGlobals() {
  if (typeof globalThis.window !== 'undefined') return;
  const storage = new Map();
  const mockStorage = {
    get length() { return storage.size; },
    key: (index) => [...storage.keys()][index] ?? null,
    getItem: (key) => (storage.has(key) ? storage.get(key) : null),
    setItem: (key, value) => storage.set(key, String(value)),
    removeItem: (key) => storage.delete(key),
    clear: () => storage.clear()
  };
  globalThis.localStorage = mockStorage;
  globalThis.sessionStorage = mockStorage;
  globalThis.window = {
    fetch: async () => new Response('{}', { status: 200 }),
    localStorage: mockStorage,
    sessionStorage: mockStorage,
    location: { origin: 'http://127.0.0.1:8080', pathname: '/', search: '', hash: '', href: 'http://127.0.0.1:8080/' },
    addEventListener: () => {},
    removeEventListener: () => {},
    matchMedia: () => ({ matches: false, addEventListener: () => {}, removeEventListener: () => {} })
  };
  globalThis.requestAnimationFrame ??= () => 1;
  globalThis.cancelAnimationFrame ??= () => {};
}

/** React 19 SSR 默认走 useSyncExternalStore 第三参（Zustand getInitialState）；测试期改用实时 getSnapshot 并在结束后复原。 */
async function withSsrStore(React, useStore, fn) {
  const savedState = useStore.getState();
  const origSyncStore = React.useSyncExternalStore;
  React.useSyncExternalStore = (subscribe, getSnapshot) => origSyncStore(subscribe, getSnapshot, getSnapshot);
  try {
    return await fn();
  } finally {
    React.useSyncExternalStore = origSyncStore;
    useStore.setState(savedState);
  }
}

test('countChangeFiles 统一顶栏审阅徽标、检查器变更徽标、ChangesPanel、ChangesStripDock 与 store.loadChanges 计数口径', async () => {
  ensureNodeBrowserGlobals();
  const React = (await import('react')).default;
  const { renderToStaticMarkup } = await import('react-dom/server');
  const { countChangeFiles } = await import('../src/lib/changes.ts');
  const { useStore } = await import('../src/store.js');
  const { api } = await import('../src/api.js');
  const { WorkbenchTopbar } = await import('../src/components/shell/WorkbenchTopbar.tsx');
  const { Inspector } = await import('../src/components/Inspector.tsx');
  const { ChangesPanel } = await import('../src/components/inspector/ChangesPanel.tsx');
  const { ComposerChangesStrip } = await import('../src/components/composer/ChangesStripDock.tsx');

  // 1. 纯函数边界覆盖
  assert.deepEqual(countChangeFiles(null), { tracked: 0, untracked: 0, total: 0, display: 0 });
  assert.deepEqual(countChangeFiles({ files: [] }), { tracked: 0, untracked: 0, total: 0, display: 0 });
  assert.deepEqual(
    countChangeFiles({
      files: [
        { path: 'src/a.ts', status: 'M' },
        { path: 'src/b.ts', status: 'A' },
        { path: 'notes.tmp', status: '??' }
      ]
    }),
    { tracked: 2, untracked: 1, total: 3, display: 2 }
  );
  assert.deepEqual(
    countChangeFiles([
      { path: 'new-a.md', status: '??' },
      { path: 'new-b.md', status: '??' }
    ]),
    { tracked: 0, untracked: 2, total: 2, display: 2 }
  );

  const originalDiff = api.diff;
  try {
    await withSsrStore(React, useStore, async () => {
      // 2. 混合场景（2 已跟踪 + 1 未跟踪）：审阅 2 === 变更 2 === store.ui.changeCount === 2
      const mixedReport = {
        gitRepository: true,
        files: [
          { path: 'src/a.ts', status: 'M', added: 5, removed: 2 },
          { path: 'src/b.ts', status: 'M', added: 3, removed: 1 },
          { path: 'scratch.txt', status: '??', added: 99, removed: 0 }
        ],
        diff: ''
      };
      api.diff = async () => mixedReport;
      useStore.setState({
        sessionId: 'sess-counts-1',
        sessionEpoch: 1,
        workspace: '/workspace/pilot',
        changesState: '',
        changeReport: mixedReport,
        thread: { ...useStore.getState().thread, rows: [] }
      });
      useStore.getState().setUi({ inspectorOpen: true, inspectorTab: 'changes', changeView: 'src/a.ts' });
      globalThis.sessionStorage.setItem('pilot.reviewed:sess-counts-1', JSON.stringify(['src/a.ts', 'src/b.ts']));
      await useStore.getState().loadChanges();
      assert.equal(useStore.getState().ui.changeCount, 2);

      const topbarMixed = renderToStaticMarkup(React.createElement(WorkbenchTopbar, {
        narrowViewport: false,
        viewportWidth: 1280,
        workspaceOpen: false,
        onOpenWorkspace: () => {}
      }));
      const inspectorMixed = renderToStaticMarkup(React.createElement(Inspector));
      const panelMixed = renderToStaticMarkup(React.createElement(ChangesPanel));

      assert.match(topbarMixed, /review-count-badge[^>]*>2</);
      assert.match(inspectorMixed, /tab-count">2</);
      assert.match(panelMixed, /changes-count[^>]*>(?:<[^>]+>)*2 个文件/);
      assert.match(panelMixed, /changes-untracked-count[^>]*>(?:<[^>]+>)*未跟踪 1/);
      assert.match(panelMixed, /已审阅 2\/2/, '存在已跟踪文件时，已审阅分母应与已跟踪数一致');
      assert.match(panelMixed, /aria-expanded="false"[^>]*>[\s\S]*未跟踪文件 · 1/);

      // 3. 仅有未跟踪文件（0 已跟踪 + 2 未跟踪）：徽标统一为 2，ChangesPanel 自动展开未跟踪列表且索引有效（不为 0/0）
      const untrackedOnlyReport = {
        gitRepository: true,
        files: [
          { path: 'draft-1.md', status: '??', added: 10, removed: 0 },
          { path: 'draft-2.md', status: '??', added: 20, removed: 0 }
        ],
        diff: ''
      };
      api.diff = async () => untrackedOnlyReport;
      useStore.setState({ changeReport: untrackedOnlyReport });
      useStore.getState().setUi({ inspectorOpen: true, inspectorTab: 'changes', changeView: 'draft-1.md' });
      await useStore.getState().loadChanges();
      assert.equal(useStore.getState().ui.changeCount, 2);

      const topbarUntracked = renderToStaticMarkup(React.createElement(WorkbenchTopbar, {
        narrowViewport: false,
        viewportWidth: 1280,
        workspaceOpen: false,
        onOpenWorkspace: () => {}
      }));
      const inspectorUntracked = renderToStaticMarkup(React.createElement(Inspector));
      const panelUntracked = renderToStaticMarkup(React.createElement(ChangesPanel));

      assert.match(topbarUntracked, /review-count-badge[^>]*>2</);
      assert.match(inspectorUntracked, /tab-count">2</);
      assert.match(panelUntracked, /changes-count[^>]*>(?:<[^>]+>)*未跟踪 2/);
      assert.match(panelUntracked, /aria-expanded="true"/, '仅有未跟踪文件时必须自动展开未跟踪抽屉');
      assert.match(panelUntracked, /draft-1\.md/, '展开后应直接渲染未跟踪文件行');
      assert.match(panelUntracked, /change-view-index">1\/2</, 'DiffView 索引必须有效，不得退化为 0/0 或隐藏');

      // 4. ChangesStripDock 复用 sumChangeLines：countsKnown === false 显示「行数未知」而不误报 +0 -0
      useStore.setState({
        changeReport: {
          gitRepository: true,
          files: [
            { path: 'assets/logo.bin', status: 'M', added: 0, removed: 0, countsKnown: false, note: '二进制文件' },
            { path: 'notes.tmp', status: '??', added: 88, removed: 0 }
          ],
          diff: ''
        }
      });
      useStore.getState().setUi({ inspectorOpen: false });
      const stripUnknown = renderToStaticMarkup(React.createElement(ComposerChangesStrip));
      assert.match(stripUnknown, /1 个文件改动 · 未跟踪 1/);
      assert.match(stripUnknown, /行数未知/);
      assert.doesNotMatch(stripUnknown, /\+0|\+88/);
    });
  } finally {
    api.diff = originalDiff;
    globalThis.sessionStorage.removeItem('pilot.reviewed:sess-counts-1');
  }
});

test('虚拟 WorkProduct 预览数据严格标记 virtual/sha256:""，PreviewPanel 禁用磁盘操作、Markdown 用 text/markdown 下载并同步切源码回调', async () => {
  ensureNodeBrowserGlobals();
  const React = (await import('react')).default;
  const { renderToStaticMarkup } = await import('react-dom/server');
  const { useStore } = await import('../src/store.js');
  const { buildVirtualProductPreviewData } = await import('../src/components/WorkProductsPanel.tsx');
  const {
    PreviewPanel,
    isVirtualPreviewData,
    resolveVirtualDownloadMime
  } = await import('../src/components/inspector/PreviewPanel.tsx');

  const virtualMd = buildVirtualProductPreviewData(
    { filename: '调研结论.md', bytes: 1200 },
    { format: 'markdown', text: '# 调研结论\n\n正文', truncated: false }
  );
  assert.equal(virtualMd.sha256, '');
  assert.equal(virtualMd.virtual, true);
  assert.equal(virtualMd.mimeType, 'text/markdown');
  assert.equal(isVirtualPreviewData(virtualMd), true);
  assert.equal(isVirtualPreviewData({ path: 'a.md', sha256: 'abc123', virtual: true }), true);
  assert.equal(isVirtualPreviewData({ path: 'a.md', sha256: '' }), true);
  assert.equal(isVirtualPreviewData({ path: 'a.md', sha256: 'abc123' }), false);

  assert.equal(resolveVirtualDownloadMime({ isSvg: false, isMarkdown: true }), 'text/markdown;charset=utf-8');
  assert.equal(resolveVirtualDownloadMime({ isSvg: true, isMarkdown: false }), 'image/svg+xml;charset=utf-8');
  assert.equal(resolveVirtualDownloadMime({ isSvg: false, isMarkdown: false }), 'text/html;charset=utf-8');

  await withSsrStore(React, useStore, () => {
    useStore.setState({
      sessionId: 'sess-vp',
      workspace: '/workspace/pilot',
      _previewLoading: false,
      _previewLine: 1,
      _previewData: virtualMd
    });
    useStore.getState().setUi({ inspectorOpen: true, inspectorTab: 'preview', previewPath: '调研结论.md' });
    const virtualHtml = renderToStaticMarkup(React.createElement(PreviewPanel));
    assert.doesNotMatch(virtualHtml, /id="preview-edit"/, '虚拟成果不得露出工作区文件编辑按钮');

    useStore.setState({
      _previewData: {
        path: 'src/index.ts',
        size: 16,
        binary: false,
        truncated: false,
        content: 'export const ok = true;',
        kind: 'text',
        mimeType: 'text/plain',
        sha256: 'real-hash-123'
      }
    });
    useStore.getState().setUi({ previewPath: 'src/index.ts' });
    const realHtml = renderToStaticMarkup(React.createElement(PreviewPanel));
    assert.match(realHtml, /id="preview-edit"/, '真实工作区文件仍应支持编辑');
  });

  const previewSrc = await readFile(new URL('src/components/inspector/PreviewPanel.tsx', ROOT), 'utf8');
  assert.match(previewSrc, /<SandboxFrame[\s\S]*showToolbar=\{false\}[\s\S]*onShowSource=\{\(\) => setViewMode\('source'\)\}/);
});

test('Markdown 沙箱块 SVG 文件名不出现 .html.svg、内联沙箱具备复制按钮，且 SVG 布局与系统主题订阅生效', async () => {
  ensureNodeBrowserGlobals();
  const { loadMarkdownModules } = await import('./markdown-test-dom.mjs');
  const { buildSandboxDocument } = await import('../src/lib/content/sandbox-widget.ts');
  const { resolveSandboxDownloadMeta } = await import('../src/components/SandboxFrame.tsx');
  const { computeArtifactSourceFingerprint } = await import('../src/components/thread/InlineArtifactCard.tsx');

  // 1. sandbox-widget fill/inline 模式 SVG 样式护栏
  const fillSvgDoc = buildSandboxDocument('<svg viewBox="0 0 400 1200"></svg>', {
    widgetId: 'w-fill',
    theme: 'dark',
    mode: 'fill',
    centerSvg: true
  });
  assert.ok(fillSvgDoc.includes('html,body{height:100%;}'), 'fill 模式必须显式设置 html,body height:100% 作为 max-height:100% 包含块');
  assert.ok(fillSvgDoc.includes('body>svg{max-width:100%;max-height:100%;height:auto;display:block;}'));

  const inlineSvgDoc = buildSandboxDocument('<svg viewBox="0 0 800 400"></svg>', {
    widgetId: 'w-inline',
    theme: 'light',
    mode: 'inline',
    centerSvg: true
  });
  assert.ok(inlineSvgDoc.includes('html{height:auto;}'));
  assert.ok(inlineSvgDoc.includes('body>svg[viewBox]:not([width]):not([height]){width:100%;max-width:100%;height:auto;}'));

  // 2. SandboxFrame resolveSandboxDownloadMeta 杜绝 .html.svg
  const svgFromHtmlName = resolveSandboxDownloadMeta({
    title: '拓扑图',
    fileName: '拓扑图.html',
    centerSvg: true,
    source: '<svg viewBox="0 0 100 100"></svg>'
  });
  assert.equal(svgFromHtmlName.fileName, '拓扑图.svg');
  assert.equal(svgFromHtmlName.mimeType, 'image/svg+xml;charset=utf-8');

  // 3. markdown-render.ts：SVG 下载名、全屏载荷与内联沙箱复制代码按钮
  const { FakeNode } = await loadMarkdownModules();
  const mdMod = await import('../src/lib/content/markdown-render.js');
  assert.equal(mdMod.sandboxDownloadFileName('系统 架构图', true), '系统-架构图.svg');
  assert.equal(mdMod.sandboxDownloadFileName('diagram.html', true), 'diagram.svg');
  assert.equal(mdMod.sandboxDownloadFileName('diagram.svg', true), 'diagram.svg');
  assert.equal(mdMod.sandboxDownloadFileName('复利 计算器 / v1', false), '复利-计算器-v1.html');

  const modalPayloads = [];
  const panelPayloads = [];
  mdMod.setMarkdownContext({
    openSandboxModal: (payload) => modalPayloads.push(payload),
    openSandboxPanel: (payload) => panelPayloads.push(payload)
  });
  const frag = mdMod.renderMarkdown('```svg-widget title="架构拓扑"\n<svg viewBox="0 0 200 100"><rect width="200" height="100"/></svg>\n```');
  const host = new FakeNode('div');
  host.append(frag);
  const buttons = [];
  const collectButtons = (node) => {
    if (node.tagName === 'BUTTON') buttons.push(node);
    for (const child of node.childNodes || []) collectButtons(child);
  };
  collectButtons(host);
  const labels = buttons.map((btn) => btn.textContent);
  assert.ok(labels.includes('复制代码'), `内联沙箱块必须包含复制代码按钮，实际按钮：${labels.join(', ')}`);
  assert.ok(labels.includes('全屏'));
  assert.ok(labels.includes('在右侧画布打开'));

  buttons.find((btn) => btn.textContent === '全屏')?.listeners?.click?.[0]?.();
  buttons.find((btn) => btn.textContent === '在右侧画布打开')?.listeners?.click?.[0]?.();
  assert.equal(modalPayloads[0]?.fileName, '架构拓扑.svg');
  assert.equal(modalPayloads[0]?.centerSvg, true);
  assert.equal(panelPayloads[0]?.fileName, '架构拓扑.svg');

  const mdSrc = await readFile(new URL('src/lib/content/markdown-render.ts', ROOT), 'utf8');
  assert.match(mdSrc, /centerSvg \? 'image\/svg\+xml;charset=utf-8' : 'text\/html;charset=utf-8'/);

  // 4. SandboxFrame 订阅系统主题 + InlineArtifactCard 指纹随修订刷新且全屏降级有提示
  const sandboxFrameSrc = await readFile(new URL('src/components/SandboxFrame.tsx', ROOT), 'utf8');
  assert.match(sandboxFrameSrc, /subscribeSystemTheme/);
  assert.match(sandboxFrameSrc, /if \(themeMode !== 'system'\) return;/);

  const fp1 = computeArtifactSourceFingerprint({ path: 'a.html', bytes: 100, filesRevision: 1, changesRequest: 1, changeToken: 'M:1:0' });
  const fp2 = computeArtifactSourceFingerprint({ path: 'a.html', bytes: 100, filesRevision: 1, changesRequest: 2, changeToken: 'M:2:0' });
  const fp3 = computeArtifactSourceFingerprint({ path: 'a.html', bytes: 100, filesRevision: 1, changesRequest: 1, changeToken: 'M:1:0', previewSha: 'sha-new:100' });
  assert.notEqual(fp1, fp2);
  assert.notEqual(fp1, fp3);

  const cardSrc = await readFile(new URL('src/components/thread/InlineArtifactCard.tsx', ROOT), 'utf8');
  assert.match(cardSrc, /bypassPreviewCache/);
  assert.match(cardSrc, /已切换至右侧预览面板/);
});

test('斜杠菜单采用 Flex 列布局且零内联样式，`/` 按钮支持开关防重复，空态快捷芯片保留 @mention 节点与移动端 44px 触控高度', async () => {
  ensureNodeBrowserGlobals();
  const React = (await import('react')).default;
  const { renderToStaticMarkup } = await import('react-dom/server');
  const { QUICK_COMMANDS } = await import('../src/lib/commands.js');
  const { ComposerSuggestions } = await import('../src/components/composer/ComposerSuggestions.tsx');
  const { computeSlashInsertion } = await import('../src/components/Composer.tsx');
  const { applyLeadingSlashToFlow } = await import('../src/components/thread/ThreadEmptyState.tsx');

  // 1. ComposerSuggestions 零内联 style 且结构为 .composer-suggestions.is-slash-menu > (#composer-suggestions + .composer-slash-footer)
  const html = renderToStaticMarkup(React.createElement(ComposerSuggestions, {
    open: true,
    refMenu: null,
    items: [
      ...QUICK_COMMANDS.slice(0, 2),
      { name: '/craft', kind: 'skill', label: '前端精修', hint: '打磨界面', aliases: ['craft'], eager: false, source: 'builtin' }
    ],
    hiddenOnDemandCount: 3,
    menuIndex: 0,
    onHoverIndex: () => {},
    onPickRef: () => {},
    onPickSlash: () => {}
  }));
  assert.match(html, /class="composer-suggestions composer-flyout is-slash-menu"><div id="composer-suggestions"/);
  assert.match(html, /<\/div><div class="composer-slash-footer" role="note">/);
  assert.match(html, /class="composer-slash-tag is-skill is-ondemand">按需</, '按需徽标应使用纯 CSS 类而非内联 style');

  // 2. CSS 布局规则与源码绑定契约
  const composerCss = readCssBundle(new URL('src/components/composer/composer.css', ROOT));
  assert.match(composerCss, /\.composer-suggestions\s*\{[^}]*display:\s*flex;[^}]*flex-direction:\s*column;[^}]*overflow:\s*hidden;/s);
  assert.match(composerCss, /\.composer-suggestions\s*>\s*#composer-suggestions\s*\{[^}]*flex:\s*1 1 auto;[^}]*min-height:\s*0;[^}]*overflow-y:\s*auto;/s);
  assert.match(composerCss, /\.composer-slash-footer\s*\{[^}]*flex:\s*none;/s);
  assert.match(composerCss, /\.composer-slash-tag\.is-skill\.is-ondemand\s*\{/);

  const suggestionsSrc = await readFile(new URL('src/components/composer/ComposerSuggestions.tsx', ROOT), 'utf8');
  assert.doesNotMatch(suggestionsSrc, /\bstyle=/, 'ComposerSuggestions.tsx 不得残留内联 style 属性');
  assert.match(suggestionsSrc, /id="composer-suggestions"[^>]*ref=\{menuRef\}/);
  assert.match(suggestionsSrc, /className="composer-suggestions composer-flyout is-slash-menu"\s*\n\s*onMouseDown=\{\(event\) => event\.preventDefault\(\)\}/);

  const composerSrc = await readFile(new URL('src/components/Composer.tsx', ROOT), 'utf8');
  const toolbarSrc = await readFile(new URL('src/components/composer/ComposerToolbar.tsx', ROOT), 'utf8');
  assert.match(composerSrc, /hiddenOnDemandCount=\{suggestions\.hiddenOnDemandCount\}/);
  assert.match(composerSrc, /if \(suggestions\.slashOpen\)\s*\{\s*suggestions\.clearSuggestions\(\);/);
  assert.match(toolbarSrc, /id="slash-chip"[\s\S]*onMouseDown=\{\(event\) => event\.preventDefault\(\)\}/);

  // 3. computeSlashInsertion 在已有斜杠命令前缀时不重复追加 `/`
  assert.equal(computeSlashInsertion(''), '/');
  assert.equal(computeSlashInsertion('请检查'), ' /');
  assert.equal(computeSlashInsertion('src/App.tsx'), ' /');
  assert.equal(computeSlashInsertion('/goal '), '');
  assert.equal(computeSlashInsertion('/goal'), '');
  assert.equal(computeSlashInsertion('/plan 梳理登录流程'), '');

  // 4. ThreadEmptyState applyLeadingSlashToFlow 保留已有 @mention 芯片节点
  const makeFlow = (initialChildren) => {
    const children = [...initialChildren];
    let dispatched = 0;
    const ownerDocument = {
      createTextNode: (text) => ({ nodeType: 3, nodeValue: text })
    };
    return {
      ownerDocument,
      get firstChild() { return children[0] ?? null; },
      childNodes: children,
      querySelector: (selector) => (selector === '[data-chip="mention"]' ? children.find((c) => c.dataset?.chip === 'mention') ?? null : null),
      insertBefore: (node, ref) => {
        const idx = ref ? children.indexOf(ref) : children.length;
        children.splice(idx < 0 ? children.length : idx, 0, node);
      },
      dispatchEvent: () => { dispatched += 1; return true; },
      get dispatched() { return dispatched; }
    };
  };

  // 4a. @mention 在开头
  const mentionNode = { nodeType: 1, dataset: { chip: 'mention', path: 'src/App.tsx' } };
  const flowMentionFirst = makeFlow([mentionNode, { nodeType: 3, nodeValue: ' 检查接口' }]);
  assert.equal(applyLeadingSlashToFlow(flowMentionFirst, '/goal'), true);
  assert.equal(flowMentionFirst.childNodes.length, 3);
  assert.equal(flowMentionFirst.childNodes[0].nodeValue, '/goal ');
  assert.equal(flowMentionFirst.childNodes[1], mentionNode, '原始 @mention DOM 节点必须原地保留');
  assert.equal(flowMentionFirst.dispatched, 1);

  // 4b. 已有 /goal 前缀 + @mention：切换为 /plan 替换首段前缀而不破坏芯片
  assert.equal(applyLeadingSlashToFlow(flowMentionFirst, '/plan'), true);
  assert.equal(flowMentionFirst.childNodes.length, 3);
  assert.equal(flowMentionFirst.childNodes[0].nodeValue, '/plan ');
  assert.equal(flowMentionFirst.childNodes[1], mentionNode);

  // 4c. 普通文本 + @mention：前置命令并保留正文与芯片
  const flowTextThenMention = makeFlow([{ nodeType: 3, nodeValue: '  先看 ' }, mentionNode]);
  assert.equal(applyLeadingSlashToFlow(flowTextThenMention, '/review'), true);
  assert.equal(flowTextThenMention.childNodes[0].nodeValue, '/review 先看 ');
  assert.equal(flowTextThenMention.childNodes[1], mentionNode);

  // 4d. 无 @mention 时返回 false 走标准纯文本替换路径
  const flowPlain = makeFlow([{ nodeType: 3, nodeValue: '普通草稿' }]);
  assert.equal(applyLeadingSlashToFlow(flowPlain, '/goal'), false);

  // 5. 移动端空态斜杠芯片触控高度 >= var(--control-touch) (44px)
  const layoutCss = await readFile(new URL('src/components/thread/thread-layout.css', ROOT), 'utf8');
  assert.match(layoutCss, /@media\s*\(max-width:\s*600px\),\s*\(pointer:\s*coarse\)\s*\{[\s\S]*\.empty-slash-chip\s*\{\s*min-height:\s*var\(--control-touch\);/);
});
