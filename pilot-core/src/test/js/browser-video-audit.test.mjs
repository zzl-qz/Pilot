import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import test from 'node:test';

import {
  cleanPageTitle,
  controlStatusLabel,
  frameMatchesViewport,
  jpegSize,
  scopedDiagnosticEntries,
  sessionDiagnostics,
  shouldRenderPageOverlay
} from '../../main/resources/browser/browser-sidecar.mjs';
import { sessionBackendMode } from '../../main/resources/browser/sidecar-helpers.mjs';

/** 最小合法 JPEG 头：SOI + SOF0（只含尺寸，足够被解析）。 */
function fakeJpeg(width, height) {
  const sof = Buffer.alloc(19);
  sof[0] = 0xFF; sof[1] = 0xC0; sof.writeUInt16BE(17, 2); sof[4] = 8;
  sof.writeUInt16BE(height, 5); sof.writeUInt16BE(width, 7);
  return Buffer.concat([Buffer.from([0xFF, 0xD8]), sof]).toString('base64');
}

test('临时标题 Loading https://… 不会当作页面标题', () => {
  assert.equal(cleanPageTitle('Loading https://www.iana.org/help/example-domains'), '');
  assert.equal(cleanPageTitle('Example Domains'), 'Example Domains');
  assert.equal(cleanPageTitle(''), '');
  assert.equal(cleanPageTitle('Loading data table'), 'Loading data table');
});

test('screencast 帧与视口比例不符时判为需要改用截图', () => {
  assert.deepEqual(jpegSize(fakeJpeg(390, 587)), { width: 390, height: 587 });
  assert.equal(frameMatchesViewport(fakeJpeg(390, 840), 390, 840), true);
  assert.equal(frameMatchesViewport(fakeJpeg(390, 587), 390, 840), false);
  assert.equal(frameMatchesViewport('not-a-jpeg', 390, 840), true);
});

test('诊断计数只统计当前标签页，且跨站导航后清零', () => {
  const tabA = { id: 'a' };
  const tabB = { id: 'b' };
  const session = {
    page: tabA,
    console: [
      { type: 'error', text: 'boom', page: tabA, ts: 100 },
      { type: 'blocked', text: '拦截提示' }
    ],
    network: [{ status: 500, page: tabA, ts: 100 }, { status: 200, page: tabA, ts: 100 }]
  };
  assert.deepEqual(sessionDiagnostics(session).consoleErrors, 1);
  assert.equal(sessionDiagnostics(session).failedRequests, 1);

  session.page = tabB;
  assert.equal(sessionDiagnostics(session).consoleErrors, 0);
  assert.equal(sessionDiagnostics(session).failedRequests, 0);
  assert.equal(scopedDiagnosticEntries(session, session.console).length, 1, '无归属条目始终保留');

  session.page = tabA;
  tabA.__pilotDiagSince = 200;
  assert.equal(sessionDiagnostics(session).consoleErrors, 0);
  assert.equal(sessionDiagnostics(session).failedRequests, 0);
});

test('sidecar 在 domcontentloaded 时尽早结束加载态，且顶层整页文档导航（含同源）都会重置诊断窗口', () => {
  const src = readFileSync(new URL('../../main/resources/browser/session-page.mjs', import.meta.url), 'utf8');
  assert.match(src, /page\.on\('domcontentloaded',\s*\(\)\s*=>\s*\{[\s\S]*?page\.__pilotLoading\s*=\s*false;/);
  assert.match(
    src,
    /request\.isNavigationRequest\(\)\s*&&\s*safeRequestFrame\(request\)\s*===\s*page\.mainFrame\(\)\)\s*\{[\s\S]*?page\.__pilotDiagSince\s*=\s*now;/
  );
  assert.doesNotMatch(src, /if\s*\(crossSite\)\s*page\.__pilotDiagSince\s*=\s*now;/);
});

test('sessionBackendMode 准确区分 desktop / isolated / external-cdp / local', () => {
  assert.equal(sessionBackendMode(null), '');
  assert.equal(sessionBackendMode({ external: true, desktop: false }), 'external-cdp');
  assert.equal(sessionBackendMode({ desktop: true }), 'desktop');
  assert.equal(sessionBackendMode({ externalOrigin: 'https://demo.playwright.dev' }), 'isolated');
  assert.equal(sessionBackendMode({}), 'local');
});

test('防重影协议：无头实时镜像由前端渲染矢量覆层，有头/桌面/CDP/无镜像会话保留页内覆层', () => {
  // 无头且实时镜像推流中：关闭页内 DOM 覆层，消除双重光标与录像重影
  assert.equal(shouldRenderPageOverlay({ mirror: true, capture: true, browser: { __headless: true } }, true), false);
  assert.equal(shouldRenderPageOverlay({ mirror: true, capture: true, externalOrigin: 'https://example.com' }, true), false);
  // 桌面原生标签、外部 Chrome CDP、有头窗口或无镜像单测：保留页内 DOM 覆层
  assert.equal(shouldRenderPageOverlay({ mirror: false, capture: true }, true), true);
  assert.equal(shouldRenderPageOverlay({ mirror: true, capture: false }, true), true);
  assert.equal(shouldRenderPageOverlay({ mirror: true, capture: true, desktop: true }, true), true);
  assert.equal(shouldRenderPageOverlay({ mirror: true, capture: true, external: true }, true), true);
  assert.equal(shouldRenderPageOverlay({ mirror: true, capture: true, browser: { __headless: false } }, false), true);
});

test('controlStatusLabel 过滤内部 ref 编号（e1/e10），向用户呈现可读中文语义', () => {
  assert.equal(controlStatusLabel('click', { ref: 'e10' }), '点击元素');
  assert.equal(controlStatusLabel('hover', { ref: 'e1' }), '查看元素');
  assert.equal(controlStatusLabel('click', { ref: 'e10', targetText: '提交任务' }), '点击：提交任务');
  assert.equal(controlStatusLabel('scroll', { direction: 'down' }), '向下滚动');
  assert.equal(controlStatusLabel('scroll', { direction: 'up' }), '向上滚动');
});
