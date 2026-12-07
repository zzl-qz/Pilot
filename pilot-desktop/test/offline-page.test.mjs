import test from 'node:test';
import assert from 'node:assert/strict';
import { buildRecoveryExportUrl, isValidRecoveryExportUrl, offlinePage } from '../offline-page.mjs';

test('离线页显示实际服务并保留重试地址', () => {
  const page = offlinePage('http://localhost:12345/app?q=a&b=2');
  assert.match(page, /<code>http:\/\/localhost:12345<\/code>/);
  assert.match(page, /href="http:\/\/localhost:12345\/app\?q=a&amp;b=2"/);
  assert.match(page, /重新连接/);
});

test('无效和主动脚本地址回退，不能插入 HTML', () => {
  for (const value of ['javascript:alert(1)', 'invalid', 'data:text/html,<script>', 'http://user:password@localhost']) {
    assert.match(offlinePage(value), /href="http:\/\/127\.0\.0\.1:9999\/"/);
  }
  assert.doesNotMatch(offlinePage('http://localhost/?q="<script>'), /<script>/);
});

test('崩溃/无响应/加载失败恢复页展示安全状态说明与一次性诊断导出链接', () => {
  const nonce = '0123456789abcdef0123456789abcdef';
  const exportUrl = buildRecoveryExportUrl(nonce);
  assert.equal(isValidRecoveryExportUrl(exportUrl, nonce), true);
  assert.equal(isValidRecoveryExportUrl(exportUrl, 'fedcba9876543210fedcba9876543210'), false);
  assert.equal(buildRecoveryExportUrl('invalid-nonce'), '');

  const crashed = offlinePage('http://127.0.0.1:9999/', {
    kind: 'crashed',
    detail: 'reason=oom <script>alert(1)</script>',
    exportActionUrl: exportUrl
  });
  assert.match(crashed, /工作台页面意外中断/);
  assert.match(crashed, /重新加载工作台/);
  assert.match(crashed, /导出诊断快照/);
  assert.match(crashed, /pilot-recovery:\/\/export-diagnostics\?nonce=0123456789abcdef0123456789abcdef/);
  assert.doesNotMatch(crashed, /<script>/);

  // 非法或伪造的导出链接必须静默丢弃
  const badExport = offlinePage('http://127.0.0.1:9999/', {
    kind: 'unresponsive',
    exportActionUrl: 'javascript:alert(1)'
  });
  assert.match(badExport, /工作台暂时失去响应/);
  assert.doesNotMatch(badExport, /导出诊断快照/);
  assert.doesNotMatch(badExport, /javascript:/);
});
