import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import * as nodeModule from 'node:module';
import { dirname, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import React from 'react';
import { renderToStaticMarkup } from 'react-dom/server';

if (typeof nodeModule.registerHooks === 'function') {
  nodeModule.registerHooks({
    load(url, context, nextLoad) {
      if (url.endsWith('.css')) return { format: 'module', shortCircuit: true, source: 'export default {};' };
      return nextLoad(url, context);
    }
  });
}

function ensureBrowserGlobals() {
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
    fetch: async () => new Response('{"plugins":[],"workspaceRoot":"","userRoot":""}', {
      status: 200,
      headers: { 'Content-Type': 'application/json' }
    }),
    localStorage: mockStorage,
    sessionStorage: mockStorage,
    location: { origin: 'http://127.0.0.1:8080', pathname: '/', search: '', hash: '', href: 'http://127.0.0.1:8080/' },
    addEventListener: () => {},
    removeEventListener: () => {},
    matchMedia: () => ({ matches: false, addEventListener: () => {}, removeEventListener: () => {} })
  };
  globalThis.document ??= { title: '', hidden: false, querySelector: () => null };
  globalThis.requestAnimationFrame ??= () => 1;
  globalThis.cancelAnimationFrame ??= () => {};
}

const ROOT = resolve(dirname(fileURLToPath(import.meta.url)), '..');

test('PluginsSettings.css uses pure semantic tokens with zero hardcoded colors, !important, or backdrop-filter', () => {
  const css = readFileSync(resolve(ROOT, 'src/components/settings/PluginsSettings.css'), 'utf8');
  const clean = css.replace(/\/\*[\s\S]*?\*\//g, '');
  assert.equal(/(#[0-9a-f]{3,8}\b|rgba?\s*\(|hsla?\s*\()/i.test(clean), false, 'Hardcoded colors are forbidden');
  assert.equal(/!important/i.test(clean), false, '!important is forbidden');
  assert.equal(/backdrop-filter/i.test(clean), false, 'backdrop-filter blur is forbidden');
  assert.equal((clean.match(/\{/g) || []).length, (clean.match(/\}/g) || []).length, 'Unbalanced braces');
});

test('PluginsSettings.tsx stays under 450 lines with zero bare <button> elements', () => {
  const tsx = readFileSync(resolve(ROOT, 'src/components/settings/PluginsSettings.tsx'), 'utf8');
  const lines = tsx.split('\n').length;
  assert.ok(lines <= 450, `PluginsSettings.tsx exceeded 450 lines (${lines})`);
  const stripped = tsx.replace(/\/\*[\s\S]*?\*\//g, '').replace(/^\s*\/\/.*$/gm, '');
  assert.equal(/<button\b/.test(stripped), false, 'Must use UI primitives instead of bare <button>');
  assert.equal(/from\s+['"]@astryxdesign\/core['"]/.test(stripped), false, 'Root @astryxdesign/core barrel forbidden');
});

test('PluginsSettings and PluginBundleRow render 5-component badges, lifecycle controls, and cross-platform path hints', async () => {
  ensureBrowserGlobals();
  const {
    PluginsSettings,
    PluginBundleRow,
    formatComponentBadges,
    pluginLocalPathExample
  } = await import('../src/components/settings/PluginsSettings.tsx');

  assert.equal(pluginLocalPathExample('Win32'), 'D:\\plugins\\dev-pack');
  assert.equal(pluginLocalPathExample('MacIntel'), '/path/to/plugins/dev-pack');

  const badges = formatComponentBadges({ skills: 2, agents: 1, rules: 3, mcp: 1, hooks: 1, tools: 0 });
  assert.deepEqual(badges.map(b => `${b.label}:${b.count}`), ['Skills:2', 'Agents:1', 'Rules:3', 'MCP:1', 'Hooks:1']);

  const withTools = formatComponentBadges({ skills: 1, agents: 0, rules: 0, mcp: 0, hooks: 0, tools: 2 });
  assert.equal(withTools.at(-1)?.label, 'Tools');
  assert.equal(withTools.at(-1)?.count, 2);

  const rowHtml = renderToStaticMarkup(
    React.createElement(PluginBundleRow, {
      bundle: {
        id: 'dev-pack',
        scope: 'workspace',
        enabled: true,
        rootDir: '/repo/.pilot/plugins/dev-pack',
        installedAt: '2026-12-11T09:00:00Z',
        manifest: {
          name: 'Dev Pack',
          version: '1.2.0',
          description: '研发五件套插件包',
          author: 'Pilot Team',
          sourcePath: '/tmp/dev-pack'
        },
        components: { skills: 2, agents: 1, rules: 1, mcp: 1, hooks: 1, tools: 0 }
      },
      busy: false,
      onToggleEnabled: () => {},
      onRequestUninstall: () => {}
    })
  );
  assert.match(rowHtml, /Dev Pack/);
  assert.match(rowHtml, /dev-pack/);
  assert.match(rowHtml, /v1\.2\.0/);
  assert.match(rowHtml, /已启用/);
  assert.match(rowHtml, /Skills · 2/);
  assert.match(rowHtml, /Agents · 1/);
  assert.match(rowHtml, /Rules · 1/);
  assert.match(rowHtml, /MCP · 1/);
  assert.match(rowHtml, /Hooks · 1/);
  assert.match(rowHtml, /禁用/);
  assert.match(rowHtml, /卸载/);

  const disabledHtml = renderToStaticMarkup(
    React.createElement(PluginBundleRow, {
      bundle: {
        id: 'off-pack',
        scope: 'user',
        enabled: false,
        rootDir: '/home/u/.pilot/plugins/off-pack',
        installedAt: '',
        manifest: { name: 'Off Pack', version: '0.1.0', description: '', author: '', sourcePath: '' },
        components: { skills: 0, agents: 0, rules: 0, mcp: 0, hooks: 0, tools: 0 }
      },
      busy: false,
      onToggleEnabled: () => {},
      onRequestUninstall: () => {}
    })
  );
  assert.match(disabledHtml, /plugin-card--disabled/);
  assert.match(disabledHtml, /已禁用/);
  assert.match(disabledHtml, /启用/);

  const panelHtml = renderToStaticMarkup(React.createElement(PluginsSettings));
  assert.match(panelHtml, /插件包（五件套）/);
  assert.match(panelHtml, /安装本地插件包/);
});
