import assert from 'node:assert/strict';
import test from 'node:test';

import { buildChromiumLaunchArgs, cdpEndpoint, classifySensitivePage, externalAgentHostAllowed,
  externalMutations, externalRequestAllowed, hostDecision, hostRulesFromEnv, inspectDownloadSafety, loopbackOrigin, parseHosts,
  publicHttps, registrableSite, requireExternalApproval, resolvePersistentProfileDir, sameSiteHost, sanitizeDiagnosticText,
  sanitizeDiagnosticUrl, sanitizeDownloadFilename, sensitivePageUrl, sensitiveRulesFromEnv } from '../../main/resources/browser/browser-policy.mjs';

test('parseHosts 接受逗号与空白两种分隔，并统一小写去空白', () => {
  assert.deepEqual(parseHosts('a.com, b.com  c.com'), ['a.com', 'b.com', 'c.com']);
  assert.deepEqual(parseHosts(' A.com ,, B.com. '), ['a.com', 'b.com']);
  assert.deepEqual(parseHosts(''), []);
  assert.deepEqual(parseHosts(undefined), []);
  assert.deepEqual(parseHosts(['a.com', 'b.com c.com']), ['a.com', 'b.com', 'c.com']);
});

test('hostDecision 三态：拒绝清单优先、空放行清单不收紧、清单外拦下', () => {
  const hosts = { allow: ['example.com'], deny: ['bad.example.com'] };
  assert.equal(hostDecision('bad.example.com', hosts), 'deny');
  assert.equal(hostDecision('example.com', hosts), 'allow');
  assert.equal(hostDecision('other.com', hosts), 'blocked');
  // 同一主机同时在两个清单里时 deny 胜出
  assert.equal(hostDecision('same.com', { allow: ['same.com'], deny: ['same.com'] }), 'deny');
});

test('hostDecision 空放行清单表示不额外收紧，写错 allow 也不会放过被拒主机', () => {
  assert.equal(hostDecision('any.com', { allow: [], deny: [] }), 'allow');
  assert.equal(hostDecision('any.com', {}), 'allow');
  assert.equal(hostDecision('any.com', { allow: [], deny: ['any.com'] }), 'deny');
  // 主机名为空无法判定，按拒绝处理
  assert.equal(hostDecision('', { allow: ['any.com'] }), 'deny');
});

test('hostDecision 的通配只覆盖整段标签，不做前缀拼接', () => {
  assert.equal(hostDecision('example.com', { allow: ['*.example.com'] }), 'allow');
  assert.equal(hostDecision('a.example.com', { allow: ['*.example.com'] }), 'allow');
  assert.equal(hostDecision('a.b.example.com', { allow: ['*.example.com'] }), 'allow');
  assert.equal(hostDecision('notexample.com', { allow: ['*.example.com'] }), 'blocked');
  assert.equal(hostDecision('example.com.evil.com', { allow: ['*.example.com'] }), 'blocked');
  // 不带 * 的写法只匹配自身，不覆盖子域
  assert.equal(hostDecision('a.example.com', { allow: ['example.com'] }), 'blocked');
});

test('hostDecision 支持 * 全通配，写掉的忽略大小写', () => {
  assert.equal(hostDecision('anything.test', { allow: ['*'] }), 'allow');
  assert.equal(hostDecision('Example.COM', { allow: ['example.com'] }), 'allow');
  assert.equal(hostDecision('example.com.', { allow: ['example.com'] }), 'allow');
});

test('hostRulesFromEnv 从 sidecar 环境变量读两份清单', () => {
  assert.deepEqual(hostRulesFromEnv({ PILOT_BROWSER_ALLOW_HOSTS: 'a.com b.com',
    PILOT_BROWSER_DENY_HOSTS: 'bad.com' }), { allow: ['a.com', 'b.com'], deny: ['bad.com'] });
  assert.deepEqual(hostRulesFromEnv({}), { allow: [], deny: [] });
});

test('publicHttps 先过地址校验再过主机清单', async () => {
  const resolve = async () => [{ address: '93.184.216.34' }];
  assert.equal(await publicHttps('https://example.com/a', resolve, { allow: ['example.com'], deny: [] }), true);
  assert.equal(await publicHttps('https://other.com/a', resolve, { allow: ['example.com'], deny: [] }), false);
  assert.equal(await publicHttps('https://example.com/a', resolve, { allow: ['*'], deny: ['example.com'] }), false);
  // 未给清单时保持原行为：公开 HTTPS 即通过
  assert.equal(await publicHttps('https://example.com/a', resolve), true);
  assert.equal(await publicHttps('http://example.com/a', resolve, { allow: ['*'] }), false);
  assert.equal(await publicHttps('https://127.0.0.1/a', resolve, { allow: ['*'] }), false);
});

test('cdpEndpoint 只接受回环地址的 http/https 端点', () => {
  assert.equal(cdpEndpoint('http://127.0.0.1:9222'), 'http://127.0.0.1:9222');
  assert.equal(cdpEndpoint('http://localhost:9222/'), 'http://localhost:9222');
  assert.equal(cdpEndpoint(' https://127.0.0.1:9223/devtools '), 'https://127.0.0.1:9223');
  assert.equal(cdpEndpoint('http://[::1]:9222'), 'http://[::1]:9222');
  // 跨网络的端点等于把真实浏览器控制权交出去，一律不认
  assert.equal(cdpEndpoint('http://10.0.0.5:9222'), null);
  assert.equal(cdpEndpoint('ws://127.0.0.1:9222'), null);
  assert.equal(cdpEndpoint('file:///tmp/x'), null);
  assert.equal(cdpEndpoint(''), null);
  assert.equal(cdpEndpoint(undefined), null);
  assert.equal(cdpEndpoint('不是地址'), null);
});

test('externalAgentHostAllowed 回环地址默认放行、非本机需显式 allow、deny 始终最优先', () => {
  const hosts = { allow: ['example.com', '*.ok.test'], deny: ['bad.example.com'] };
  assert.equal(externalAgentHostAllowed('https://example.com/a', hosts), true);
  assert.equal(externalAgentHostAllowed('https://a.ok.test/a', hosts), true);
  assert.equal(externalAgentHostAllowed('https://bad.example.com/a', hosts), false);
  assert.equal(externalAgentHostAllowed('https://other.com/a', hosts), false);
  // 本机回环地址即使未配置放行清单也允许操作，避免本地开发被误拦
  assert.equal(externalAgentHostAllowed('http://127.0.0.1:5173/', { allow: [], deny: [] }), true);
  assert.equal(externalAgentHostAllowed('http://localhost:3000/app', undefined), true);
  assert.equal(externalAgentHostAllowed('http://[::1]:8080/', { allow: [], deny: [] }), true);
  assert.equal(externalAgentHostAllowed('http://web.localhost:5173/', undefined), true);
  // 但如果回环主机在 deny 清单里，deny 仍最优先拦截
  assert.equal(externalAgentHostAllowed('http://127.0.0.1:5173/', { allow: ['*'], deny: ['127.0.0.1'] }), false);
  assert.equal(externalAgentHostAllowed('http://localhost:3000/', { allow: [], deny: ['localhost'] }), false);
  assert.equal(externalAgentHostAllowed('http://[::1]:8080/', { allow: [], deny: ['::1'] }), false);
  // 非本机外网地址空清单仍严格拦截，保护用户真实外网登录态
  assert.equal(externalAgentHostAllowed('https://mail.example.com/', { allow: [], deny: [] }), false);
  assert.equal(externalAgentHostAllowed('https://mail.example.com/', undefined), false);
  // 外部浏览器只接管网页，about:blank / 非 http(s) 一律不放
  assert.equal(externalAgentHostAllowed('about:blank', hosts), false);
  assert.equal(externalAgentHostAllowed('file:///etc/passwd', { allow: ['*'], deny: [] }), false);
});

test('浏览器诊断会遮挡认证凭据、令牌和敏感 URL 参数', () => {
  const text = sanitizeDiagnosticText('Authorization: Bearer abcdef123456 token=secret-value sk-abcdefghijklmnop https://x.test/cb?code=oauth-secret');
  assert.doesNotMatch(text, /abcdef123456|secret-value|sk-abcdefghijklmnop|oauth-secret/);
  const url = sanitizeDiagnosticUrl('https://user:pass@example.test/api?ok=1&access_token=secret#state=private');
  assert.match(url, /ok=1/);
  assert.doesNotMatch(url, /user|pass|secret|private/);
  const jsonPayload = JSON.stringify({ src: 'http://127.0.0.1/img.png?token=secret123', rect: [0, 0, 10, 10] });
  const once = sanitizeDiagnosticText(jsonPayload);
  const parsed = JSON.parse(once);
  assert.equal(parsed.src, 'http://127.0.0.1/img.png?token=[已遮挡]');
  assert.deepEqual(parsed.rect, [0, 0, 10, 10]);
  assert.equal(sanitizeDiagnosticText(once), once);
});

test('脱敏不会误伤普通筛选参数', () => {
  assert.match(sanitizeDiagnosticUrl('https://example.test/search?author=alice&status=open'), /author=alice/);
});

test('敏感登录和支付页面不向模型返回页面内容', () => {
  assert.equal(sensitivePageUrl('https://accounts.google.com/signin'), true);
  assert.equal(sensitivePageUrl('https://shop.example/checkout/order'), true);
  assert.equal(sensitivePageUrl('http://localhost:5173/dashboard'), false);
  assert.equal(sensitivePageUrl('file:///checkout'), false);
  assert.equal(classifySensitivePage('https://checkout.stripe.com/pay/cs_123'), 'payment');
  assert.equal(classifySensitivePage('https://accounts.google.com/o/oauth2/auth'), 'auth');
  const rules = sensitiveRulesFromEnv({
    PILOT_BROWSER_SENSITIVE_HOSTS: 'vault.internal',
    PILOT_BROWSER_SENSITIVE_ALLOW_HOSTS: 'dev.local'
  });
  assert.equal(classifySensitivePage('https://vault.internal/home', rules), 'auth');
  // sensitive_allow 可放行本地测试 auth，但始终不放行 payment
  assert.equal(sensitivePageUrl('http://dev.local/signin', rules), false);
  assert.equal(classifySensitivePage('http://dev.local/checkout', rules), 'payment');
});

test('loopbackOrigin 严格按协议、回环主机名和端口隔离', () => {
  assert.equal(loopbackOrigin('http://localhost:5173/app'), 'http://localhost:5173');
  assert.equal(loopbackOrigin('http://127.0.0.1:8080/a'), 'http://127.0.0.1:8080');
  assert.equal(loopbackOrigin('https://example.com/a'), null);
});

test('inspectDownloadSafety 校验扩展名、危险 MIME、魔数签名与大小上限', () => {
  assert.equal(inspectDownloadSafety({ filename: 'report.txt', headBytes: Buffer.from('hello'), mimeType: 'text/plain' }).allowed, true);
  assert.equal(inspectDownloadSafety({ filename: 'run.exe', headBytes: Buffer.from('hello') }).allowed, false);
  assert.equal(inspectDownloadSafety({ filename: 'doc.txt', headBytes: Buffer.from('hello'), mimeType: 'application/x-msdownload' }).allowed, false);
  // 伪装成 .txt 的 Windows PE 可执行头（MZ）
  assert.equal(inspectDownloadSafety({ filename: 'fake.txt', headBytes: Buffer.from([0x4d, 0x5a, 0x90, 0x00]) }).allowed, false);
  // ELF 可执行头
  assert.equal(inspectDownloadSafety({ filename: 'bin.dat', headBytes: Buffer.from([0x7f, 0x45, 0x4c, 0x46]) }).allowed, false);
  // Mach-O 与 shebang
  assert.equal(inspectDownloadSafety({ filename: 'macho.bin', headBytes: Buffer.from([0xcf, 0xfa, 0xed, 0xfe]) }).allowed, false);
  assert.equal(inspectDownloadSafety({ filename: 'run.txt', headBytes: Buffer.from('#!/bin/sh\nrm -rf /') }).allowed, false);
  // 超出大小上限
  assert.equal(inspectDownloadSafety({ filename: 'big.zip', sizeBytes: 200, maxBytes: 100 }).allowed, false);
});

test('sanitizeDownloadFilename 防护截断后与点前空格导致的 Windows 保留设备名绕过', () => {
  assert.equal(sanitizeDownloadFilename('CON' + ' '.repeat(120) + 'x'), '_CON');
  assert.equal(sanitizeDownloadFilename('con' + ' '.repeat(118) + '.txt'), '_con.txt');
  assert.equal(sanitizeDownloadFilename('CON .txt'), '_CON .txt');
  const longReserved = sanitizeDownloadFilename('con.' + 'a'.repeat(112) + '.txt');
  assert.ok(longReserved.startsWith('_'), longReserved);
  assert.ok(longReserved.endsWith('.txt'), longReserved);
  assert.ok(longReserved.length <= 120, String(longReserved.length));
});

test('同站子域与显式 OAuth 跳转放行生效，同时阻止跨站越权 POST', async () => {
  const resolve = async () => [{ address: '93.184.216.34' }];
  assert.equal(registrableSite('api.shop.example.com'), 'example.com');
  assert.equal(registrableSite('login.service.co.uk'), 'service.co.uk');
  assert.equal(sameSiteHost('app.example.com', 'api.example.com'), true);
  assert.equal(sameSiteHost('app.example.com', 'evil.org'), false);

  // 已审批的外网交互允许同站子域 POST（如 app.example.com -> api.example.com）
  assert.equal(await externalRequestAllowed({
    url: 'https://api.example.com/v1/submit',
    method: 'POST',
    navigation: false,
    origin: 'https://app.example.com',
    actionApproved: true,
    hosts: { allow: ['*.example.com'], deny: [] }
  }, resolve), true);

  // 未审批或跨站 POST 仍被拦截
  assert.equal(await externalRequestAllowed({
    url: 'https://evil.org/steal',
    method: 'POST',
    navigation: false,
    origin: 'https://app.example.com',
    actionApproved: true,
    hosts: { allow: [], deny: [] }
  }, resolve), false);

  // 显式 OAuth 回调域在允许列表中可完成导航跳转
  assert.equal(await externalRequestAllowed({
    url: 'https://sso.partner.test/oauth/callback',
    method: 'GET',
    navigation: true,
    origin: 'https://app.example.com',
    actionApproved: false,
    hosts: { allow: [], deny: [] },
    allowedRedirectHosts: ['sso.partner.test']
  }, resolve), true);
});

test('buildChromiumLaunchArgs 按平台与能力按需附加 --no-sandbox，并附带真实兼容参数', () => {
  // macOS 与 Windows 默认不无条件关闭 Chromium 沙箱，且附带兼容参数
  const darwinArgs = buildChromiumLaunchArgs({ env: {}, platform: 'darwin', isRoot: false });
  assert.equal(darwinArgs.includes('--no-sandbox'), false);
  assert.equal(darwinArgs.includes('--disable-blink-features=AutomationControlled'), true);
  const winArgs = buildChromiumLaunchArgs({ env: {}, platform: 'win32', isRoot: false });
  assert.equal(winArgs.includes('--no-sandbox'), false);
  assert.equal(winArgs.includes('--disable-blink-features=AutomationControlled'), true);
  // 额外参数已显式提供时不重复拼接
  const dedupArgs = buildChromiumLaunchArgs({
    env: { PILOT_BROWSER_ARGS: '--disable-blink-features=AutomationControlled --lang=zh-CN' },
    platform: 'linux'
  });
  assert.equal(dedupArgs.filter((a) => a === '--disable-blink-features=AutomationControlled').length, 1);
  // Linux 常规非 root 桌面默认保留沙箱；root / 容器 / userns 禁用时自动加 --no-sandbox
  assert.equal(buildChromiumLaunchArgs({ env: {}, platform: 'linux', isRoot: false, inContainer: false, usernsDisabled: false }).includes('--no-sandbox'), false);
  assert.equal(buildChromiumLaunchArgs({ env: {}, platform: 'linux', isRoot: true }).includes('--no-sandbox'), true);
  assert.equal(buildChromiumLaunchArgs({ env: {}, platform: 'linux', inContainer: true }).includes('--no-sandbox'), true);
  assert.equal(buildChromiumLaunchArgs({ env: {}, platform: 'linux', usernsDisabled: true }).includes('--no-sandbox'), true);
  // 显式环境变量可覆盖默认策略
  assert.equal(buildChromiumLaunchArgs({ env: { PILOT_BROWSER_NO_SANDBOX: 'true' }, platform: 'darwin' }).includes('--no-sandbox'), true);
  assert.equal(buildChromiumLaunchArgs({ env: { PILOT_BROWSER_NO_SANDBOX: 'false' }, platform: 'linux', isRoot: true }).includes('--no-sandbox'), false);
});

test('externalMutations 包含 fill_form，持久档案模式仅对本地主会话生效', () => {
  assert.equal(externalMutations.has('fill_form'), true);
  const envEnabled = { PILOT_BROWSER_PERSISTENT_PROFILE: 'true', PILOT_BROWSER_PROFILE_DIR: '/data/pilot-profile' };
  assert.equal(resolvePersistentProfileDir('session-main', { env: envEnabled }), '/data/pilot-profile');
  // 子代理隔离会话（含 ::browser::）、外部 CDP、桌面壳、外网隔离上下文与未开启时均不启用持久档案
  assert.equal(resolvePersistentProfileDir('session-main::browser::sub1', { env: envEnabled }), null);
  assert.equal(resolvePersistentProfileDir('session-main', { env: envEnabled, external: true }), null);
  assert.equal(resolvePersistentProfileDir('session-main', { env: envEnabled, desktop: true }), null);
  assert.equal(resolvePersistentProfileDir('session-main', { env: envEnabled, externalSession: true }), null);
  assert.equal(resolvePersistentProfileDir('session-main', { env: { PILOT_BROWSER_PERSISTENT_PROFILE: 'false', PILOT_BROWSER_PROFILE_DIR: '/data/p' } }), null);
  assert.equal(resolvePersistentProfileDir('session-main', { env: { PILOT_BROWSER_PERSISTENT_PROFILE: 'true', PILOT_BROWSER_PROFILE_DIR: '   ' } }), null);
});

test('同站 SPA 异步 API POST 放行且 scroll/hover 不被误判为高危变更，URL 校验忽略纯 hash 波动', async () => {
  const resolve = async () => [{ address: '93.184.216.34' }];
  // 同站非导航 GraphQL/XHR POST 允许（即使不在点击瞬时窗口内），跨站 POST 仍严格拦截
  assert.equal(await externalRequestAllowed({
    url: 'https://api.example.com/graphql',
    method: 'POST',
    navigation: false,
    origin: 'https://app.example.com',
    actionApproved: false,
    hosts: { allow: [], deny: [] },
    allowSameSiteApi: true
  }, resolve), true);
  assert.equal(await externalRequestAllowed({
    url: 'https://evil.org/exfil',
    method: 'POST',
    navigation: false,
    origin: 'https://app.example.com',
    actionApproved: false,
    hosts: { allow: [], deny: [] },
    allowSameSiteApi: true
  }, resolve), false);
  assert.equal(externalMutations.has('scroll'), false);
  assert.equal(externalMutations.has('hover'), false);
  assert.equal(externalMutations.has('click'), true);
  // 同页 hash 锚点变化不误拦，路径变化严格拦截
  assert.doesNotThrow(() => requireExternalApproval(
    { approvedExternal: true, expected_url: 'https://example.com/docs?q=1#intro' },
    'https://example.com/docs?q=1#section-2'
  ));
  assert.throws(() => requireExternalApproval(
    { approvedExternal: true, expected_url: 'https://example.com/docs' },
    'https://example.com/delete'
  ));
});

test('publicHttps 兼容本地代理 Fake-IP (198.18.0.0/15) 公开域名，同时严防裸 IP、内网后缀与 SSRF 私网地址', async () => {
  const fakeIp = async () => [{ address: '198.18.0.76' }];
  const loopback = async () => [{ address: '127.0.0.1' }];
  const metadata = async () => [{ address: '169.254.169.254' }];
  assert.equal(await publicHttps('https://github.com/openai', fakeIp), true);
  assert.equal(await publicHttps('https://198.18.0.76/', fakeIp), false);
  assert.equal(await publicHttps('https://nas.local/', fakeIp), false);
  assert.equal(await publicHttps('https://api.internal/', fakeIp), false);
  assert.equal(await publicHttps('https://intranet/', fakeIp), false);
  assert.equal(await publicHttps('https://ssrf.example/', loopback), false);
  assert.equal(await publicHttps('https://ssrf.example/', metadata), false);
});

test('多标签外网会话按已授权源站集合放行，同时拦截未授权三方站点并纳入 paste/script 变更集', async () => {
  const resolve = async () => [{ address: '93.184.216.34' }];
  const allowedOrigins = new Set(['https://demo.playwright.dev', 'https://httpbin.org']);
  // 当前焦点在 tab-2（httpbin.org），切回或并发访问 tab-1（demo.playwright.dev）应放行
  assert.equal(await externalRequestAllowed({
    url: 'https://demo.playwright.dev/todomvc/',
    method: 'GET',
    navigation: true,
    origin: 'https://httpbin.org',
    allowedOrigins,
    actionApproved: false,
    hosts: { allow: [], deny: [] }
  }, resolve), true);
  // 未授权的第三方站点仍严格拒绝
  assert.equal(await externalRequestAllowed({
    url: 'https://evil.example/steal',
    method: 'POST',
    navigation: false,
    origin: 'https://httpbin.org',
    allowedOrigins,
    actionApproved: true,
    hosts: { allow: [], deny: [] }
  }, resolve), false);
  assert.equal(externalMutations.has('paste'), true);
  assert.equal(externalMutations.has('script'), true);
});
