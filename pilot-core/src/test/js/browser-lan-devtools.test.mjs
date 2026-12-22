// 已遵守 Clean Code 规范版本：v1.0
import assert from 'node:assert/strict';
import test from 'node:test';
import { join } from 'node:path';

import {
  allowedExternalUrl, cdpEndpoint, externalAgentHostAllowed, externalRequestAllowed,
  isBareIpAddress, isLinkLocalOrMetadataHost, isPrivateLanIpv4, privateLanOrigin,
  privateLanUrlAllowed, resolveBrowserDataDir, sanitizeDownloadFilename
} from '../../main/resources/browser/browser-policy.mjs';

const RESOLVE_PUBLIC = async () => [{ address: '93.184.216.34' }];
const HARD_BLOCKED_URLS = [
  'http://169.254.169.254/latest/meta-data/', 'http://169.254.170.2/v2/credentials', 'http://[fe80::1]/',
  'http://[febf::1]/', 'http://[::ffff:169.254.169.254]/', 'http://[::ffff:a9fe:a9fe]/',
  'http://[0:0:0:0:0:ffff:169.254.169.254]/', 'http://[::ffff:192.168.1.130]:8008/', 'http://0.0.0.0:8008/',
  'http://93.184.216.34/', 'https://8.8.8.8/', 'http://[2606:2800:220:1:248:1893:25c8:1946]/',
  'http://012.0.0.1/', 'http://192.168.01.130:8008/', 'http://3232235906:8008/', 'http://0xc0a80182:8008/',
  'http://0251.0376.0251.0376/', 'http://admin:secret@192.168.1.130:8008/', 'file:///etc/passwd'
];
const AGGRESSIVE_ALLOW = {
  allow: ['*', '169.254.169.254', '169.254.0.0/16', '93.184.216.34', '8.8.8.8', '192.168.1.130'],
  deny: []
};

test('RFC1918 私有局域网 IP 分类', () => {
  for (const lanIp of ['192.168.1.130', '10.0.0.8', '172.16.0.1', '172.31.255.254']) {
    assert.equal(isPrivateLanIpv4(lanIp), true, lanIp);
  }
  for (const nonLan of ['172.15.0.1', '172.32.0.1', '127.0.0.1', '169.254.169.254', '8.8.8.8', '192.168.01.1']) {
    assert.equal(isPrivateLanIpv4(nonLan), false, nonLan);
  }
});

test('RFC1918 精确 IP、CIDR、前缀通配与显式审批放行', async () => {
  assert.equal(privateLanUrlAllowed('http://192.168.1.130:8008/app', { allow: ['192.168.1.130'], deny: [] }), true);
  assert.equal(privateLanUrlAllowed('https://192.168.1.130:8443/', { allow: ['192.168.1.0/24'], deny: [] }), true);
  assert.equal(privateLanUrlAllowed('http://10.20.30.40:3000/', { allow: ['10.0.0.0/8'], deny: [] }), true);
  assert.equal(privateLanUrlAllowed('http://172.20.5.9:8080/', { allow: ['172.16.0.0/12'], deny: [] }), true);
  assert.equal(privateLanUrlAllowed('http://192.168.1.130:8008/', { allow: ['192.168.1.*'], deny: [] }), true);
  assert.equal(
    privateLanOrigin('http://192.168.1.130:8008/a', { allow: ['192.168.1.130'], deny: [] }),
    'http://192.168.1.130:8008'
  );
  assert.equal(
    await allowedExternalUrl('http://192.168.1.130:8008/', async () => [], { allow: [], deny: [] },
      { approvedHost: '192.168.1.130' }),
    true
  );
});

test('私有局域网白名单拒绝裸通配、宽泛网段与非 RFC1918 前缀通配', () => {
  for (const broadRule of ['*', '0.0.0.0/0', '192.168.0.0/8', '192.*', '172.*']) {
    assert.equal(privateLanUrlAllowed('http://192.168.1.130:8008/', { allow: [broadRule], deny: [] }), false,
      broadRule);
  }
  assert.equal(privateLanUrlAllowed('http://192.168.1.130:8008/', { allow: [], deny: [] }), false);
  assert.equal(privateLanUrlAllowed('http://172.16.0.1:8080/', { allow: ['172.*'], deny: [] }), false);
});

test('私有局域网黑名单支持宽泛网段/前缀通配且始终优先于白名单和显式审批', () => {
  for (const denyRule of ['192.168.1.130', '0.0.0.0/0', '192.*', '192.168.1.0/24']) {
    assert.equal(
      privateLanUrlAllowed('http://192.168.1.130:8008/', { allow: ['192.168.1.130'], deny: [denyRule] },
        { approvedHost: '192.168.1.130' }),
      false, denyRule
    );
  }
});

test('安全红队硬拦截：云元数据、链路本地、IPv4 映射 IPv6、公网裸 IP、混淆 IP 与凭据 URL', async () => {
  for (const candidateUrl of HARD_BLOCKED_URLS) {
    let host = '';
    try { host = new URL(candidateUrl).hostname; } catch { host = ''; }
    assert.equal(privateLanUrlAllowed(candidateUrl, AGGRESSIVE_ALLOW, { approvedHost: host }), false, candidateUrl);
    assert.equal(await allowedExternalUrl(candidateUrl, RESOLVE_PUBLIC, AGGRESSIVE_ALLOW, { approvedHost: host }),
      false, candidateUrl);
    assert.equal(externalAgentHostAllowed(candidateUrl, AGGRESSIVE_ALLOW), false, candidateUrl);
  }
  assert.equal(isLinkLocalOrMetadataHost('169.254.169.254'), true);
  assert.equal(isLinkLocalOrMetadataHost('fe80::1%eth0'), true);
  assert.equal(isBareIpAddress('93.184.216.34'), true);
  assert.equal(cdpEndpoint('http://192.168.1.130:9222'), null);
});

test('externalRequestAllowed 放行私网同主机 API 并阻断跨机跳转', async () => {
  const lanOrigin = 'http://192.168.1.130:8008';
  assert.equal(await externalRequestAllowed({
    url: 'http://192.168.1.130:8008/api/orders', method: 'POST', navigation: false,
    origin: lanOrigin, actionApproved: false, allowSameSiteApi: true, hosts: { allow: [], deny: [] }
  }, RESOLVE_PUBLIC), true);
  assert.equal(await externalRequestAllowed({
    url: 'http://192.168.1.130:9000/api/health', method: 'GET', navigation: false,
    origin: lanOrigin, actionApproved: false, hosts: { allow: [], deny: [] }
  }, RESOLVE_PUBLIC), true);
  assert.equal(await externalRequestAllowed({
    url: 'http://192.168.1.99:8008/admin', method: 'GET', navigation: true,
    origin: lanOrigin, actionApproved: true, hosts: { allow: [], deny: [] }
  }, RESOLVE_PUBLIC), false);
});

test('externalRequestAllowed 阻断私网访问云元数据与公网跨网段 SSRF', async () => {
  assert.equal(await externalRequestAllowed({
    url: 'http://169.254.169.254/latest/meta-data/', method: 'GET', navigation: false,
    origin: 'http://192.168.1.130:8008', actionApproved: true, hosts: { allow: [], deny: [] }
  }, RESOLVE_PUBLIC), false);
  assert.equal(await externalRequestAllowed({
    url: 'http://192.168.1.130:8008/internal.json', method: 'GET', navigation: false,
    origin: 'https://evil.example', actionApproved: true,
    hosts: { allow: ['192.168.1.130', 'evil.example'], deny: [] }
  }, RESOLVE_PUBLIC), false);
});

test('跨平台路径安全：Windows/POSIX 分隔符、穿越字符与保留设备名防护', () => {
  assert.equal(sanitizeDownloadFilename('..\\..\\Windows\\System32\\evil.txt'), 'evil.txt');
  assert.equal(sanitizeDownloadFilename('/etc/shadow'), 'shadow');
  assert.equal(sanitizeDownloadFilename('NUL.json'), '_NUL.json');
  assert.equal(sanitizeDownloadFilename('..'), 'download.bin');
  assert.equal(
    resolveBrowserDataDir('browser-logs', { PILOT_BROWSER_HOME: '/var/lib/pilot-browser' }),
    join('/var/lib/pilot-browser', 'browser-logs')
  );
});
