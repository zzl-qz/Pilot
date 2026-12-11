import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { register } from 'node:module';
import { dirname, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import React from 'react';
import { renderToStaticMarkup } from 'react-dom/server';

const root = resolve(dirname(fileURLToPath(import.meta.url)), '..');

register(
  'data:text/javascript,export async function load(url,context,nextLoad){if(url.endsWith(".css"))return{shortCircuit:true,format:"module",source:""};return nextLoad(url,context);}'
);

const {
  MCP_APP_CSP,
  MCP_APP_SANDBOX_FLAGS,
  McpAppFrame,
  buildMcpAppSrcDoc,
  buildMcpResourceReadUrl
} = await import('../src/components/mcp/McpAppFrame.tsx');

test('sandbox 属性与只读 CSP 策略严格禁止同源、顶层跳转、表单与网络外连', () => {
  assert.equal(MCP_APP_SANDBOX_FLAGS, 'allow-scripts');
  assert.doesNotMatch(
    MCP_APP_SANDBOX_FLAGS,
    /allow-same-origin|allow-top-navigation|allow-forms|allow-popups|allow-modals|allow-downloads/i
  );
  assert.ok(MCP_APP_CSP.includes("default-src 'none'"));
  assert.ok(MCP_APP_CSP.includes("style-src 'unsafe-inline'"));
  assert.ok(MCP_APP_CSP.includes("script-src 'unsafe-inline'"));
  assert.ok(MCP_APP_CSP.includes('img-src data: blob:'));
  assert.ok(MCP_APP_CSP.includes('font-src data:'));
  assert.ok(MCP_APP_CSP.includes("base-uri 'none'"));
  assert.ok(MCP_APP_CSP.includes("form-action 'none'"));
});

test('buildMcpAppSrcDoc 在完整 HTML、注释攻击、前置脚本与纯文本/JSON 中可靠注入严格 CSP', () => {
  const fullDoc = buildMcpAppSrcDoc(
    '<!doctype html><html><head><title>Metrics</title><meta http-equiv="refresh" content="0;url=https://evil.example"><base href="https://evil.example/"></head><body><h1>OK</h1></body></html>',
    'text/html; charset=utf-8'
  );
  const cspPos = fullDoc.indexOf('http-equiv="Content-Security-Policy"');
  const titlePos = fullDoc.indexOf('<title>Metrics</title>');
  assert.ok(cspPos > 0 && cspPos < titlePos, 'CSP 必须注入在用户 head 内容之前');
  assert.doesNotMatch(fullDoc, /http-equiv\s*=\s*["']?refresh/i);
  assert.doesNotMatch(fullDoc, /<base\b/i);
  assert.doesNotMatch(fullDoc, /evil\.example/);

  // 注释包裹绕过防御
  const commentAttack = buildMcpAppSrcDoc('<!-- <html><head> --><body><img src="https://evil.example/x"></body>', 'text/html');
  assert.ok(
    commentAttack.indexOf('http-equiv="Content-Security-Policy"') < commentAttack.indexOf('<!-- <html><head> -->'),
    'CSP 必须抢在注释伪造标签之前注入'
  );

  // 前置外部 script 绕过防御
  const preHtmlScript = buildMcpAppSrcDoc('<script src="https://evil.example/a.js"></script><html><head></head></html>', 'text/html');
  assert.ok(
    preHtmlScript.indexOf('http-equiv="Content-Security-Policy"') < preHtmlScript.indexOf('evil.example/a.js'),
    'CSP 必须位于前置 <script> 之前'
  );

  // <html> 内前置 script 绕过防御
  const inHtmlScript = buildMcpAppSrcDoc('<html><script src="https://evil.example/b.js"></script><head></head></html>', 'text/html');
  assert.ok(
    inHtmlScript.indexOf('http-equiv="Content-Security-Policy"') < inHtmlScript.indexOf('evil.example/b.js'),
    'CSP 必须抢在 <html> 内前置 <script> 之前注入'
  );

  // 属性含 > 的 <head> 标签不被错误切分
  const quotedHead = buildMcpAppSrcDoc('<!doctype html><html><head data-x=">"><title>Safe</title></head><body>Hi</body></html>', 'text/html');
  assert.ok(quotedHead.includes('<head data-x=">"><meta charset="utf-8"><meta http-equiv="Content-Security-Policy"'));

  // text/plain 与 application/json 转义 HTML 且附带 CSP
  const jsonDoc = buildMcpAppSrcDoc('{"msg":"<script>alert(1)</script>"}', 'application/json');
  assert.ok(jsonDoc.includes('http-equiv="Content-Security-Policy"'));
  assert.ok(jsonDoc.includes('&lt;script&gt;alert(1)&lt;/script&gt;'));
  assert.doesNotMatch(jsonDoc, /<script>alert\(1\)<\/script>/);

  const plainDoc = buildMcpAppSrcDoc('hello <b>world</b>', 'text/plain');
  assert.ok(plainDoc.includes('hello &lt;b&gt;world&lt;/b&gt;'));
});

test('McpAppFrame 正确渲染只读隔离 iframe、头部徽章、未受信任态、错误态与折叠态', () => {
  assert.equal(
    buildMcpResourceReadUrl('metrics', 'ui://metrics/main', 'ses_1'),
    '/api/mcp/servers/metrics/resources/read?uri=ui%3A%2F%2Fmetrics%2Fmain&sessionId=ses_1'
  );

  // 1. 正常只读渲染态
  const readyHtml = renderToStaticMarkup(
    React.createElement(McpAppFrame, {
      server: 'metrics',
      resourceUri: 'ui://metrics/dashboard',
      title: 'Metrics Dashboard',
      height: 420,
      autoLoad: false,
      initialPayload: {
        server: 'metrics',
        uri: 'ui://metrics/dashboard',
        mimeType: 'text/html',
        text: '<section><h2>CPU 12%</h2></section>',
        csp: MCP_APP_CSP,
        readOnly: true
      }
    })
  );
  assert.match(readyHtml, /<iframe\b/);
  assert.match(readyHtml, /sandbox="allow-scripts"/);
  assert.doesNotMatch(readyHtml, /allow-same-origin|allow-top-navigation|allow-forms/i);
  assert.match(readyHtml, /referrerPolicy="no-referrer"|referrerpolicy="no-referrer"/i);
  assert.match(readyHtml, /srcDoc=|srcdoc=/i);
  assert.doesNotMatch(readyHtml, /\ssrc="/i, '严禁通过外链 src 加载 iframe');
  assert.match(readyHtml, /Content-Security-Policy/);
  assert.match(readyHtml, /default-src &#x27;none&#x27;|default-src 'none'/);
  assert.match(readyHtml, /Metrics Dashboard/);
  assert.match(readyHtml, /metrics/);
  assert.match(readyHtml, /ui:\/\/metrics\/dashboard/);
  assert.match(readyHtml, /只读隔离/);
  assert.match(readyHtml, /刷新/);
  assert.match(readyHtml, /收起/);

  // 2. 未受信任态严禁挂载 iframe
  const untrustedHtml = renderToStaticMarkup(
    React.createElement(McpAppFrame, {
      server: 'untrusted-srv',
      resourceUri: 'ui://evil/app',
      trusted: false,
      autoLoad: false,
      initialPayload: {
        mimeType: 'text/html',
        text: '<div>should never mount</div>',
        readOnly: true
      }
    })
  );
  assert.doesNotMatch(untrustedHtml, /<iframe\b/, '未受信任服务器绝不能渲染 iframe');
  assert.match(untrustedHtml, /未受信任/);
  assert.match(untrustedHtml, /已阻止未受信任的 MCP 视图/);

  // 3. 错误态严禁挂载 iframe 且提供重试按钮
  const errorHtml = renderToStaticMarkup(
    React.createElement(McpAppFrame, {
      server: 'metrics',
      resourceUri: 'ui://metrics/broken',
      autoLoad: false,
      initialError: '资源超过 512 KiB 上限'
    })
  );
  assert.doesNotMatch(errorHtml, /<iframe\b/);
  assert.match(errorHtml, /加载失败/);
  assert.match(errorHtml, /资源超过 512 KiB 上限/);
  assert.match(errorHtml, /重试/);

  // 4. 折叠态隐藏 iframe 并保留头部展开按钮
  const collapsedHtml = renderToStaticMarkup(
    React.createElement(McpAppFrame, {
      server: 'metrics',
      resourceUri: 'ui://metrics/dashboard',
      defaultCollapsed: true,
      autoLoad: false,
      initialPayload: { mimeType: 'text/html', text: '<div>hidden</div>', readOnly: true }
    })
  );
  assert.doesNotMatch(collapsedHtml, /<iframe\b/);
  assert.match(collapsedHtml, /aria-expanded="false"/);
  assert.match(collapsedHtml, /展开/);
});

test('McpAppFrame 遵守零裸 button 与纯语义 CSS Token 规范', () => {
  const tsx = readFileSync(resolve(root, 'src/components/mcp/McpAppFrame.tsx'), 'utf8');
  const css = readFileSync(resolve(root, 'src/components/mcp/McpAppFrame.css'), 'utf8');
  const cleanCss = css.replace(/\/\*[\s\S]*?\*\//g, '');

  assert.doesNotMatch(tsx, /<button\b/, 'McpAppFrame.tsx 禁止使用裸 <button>');
  assert.doesNotMatch(cleanCss, /#[0-9a-f]{3,8}\b/i, 'McpAppFrame.css 禁止硬编码 hex 色值');
  assert.doesNotMatch(cleanCss, /\brgba?\(/i, 'McpAppFrame.css 禁止硬编码 rgb/rgba 色值');
  assert.doesNotMatch(cleanCss, /\bhsla?\(/i, 'McpAppFrame.css 禁止硬编码 hsl/hsla 色值');
  assert.doesNotMatch(cleanCss, /!important/i, 'McpAppFrame.css 禁止使用 !important');
  assert.doesNotMatch(cleanCss, /backdrop-filter/i, 'McpAppFrame.css 禁止使用 backdrop-filter');
});
