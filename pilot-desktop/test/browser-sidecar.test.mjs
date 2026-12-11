import test from 'node:test';
import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import { mkdtemp, rm, symlink } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { fileURLToPath } from 'node:url';
import {
  DEFAULT_MIRROR_QUALITY,
  DEFAULT_MIRROR_WIDTH,
  computeHistoryFlags,
  normalizePointerCommand,
  recordFallbackHistory,
  refFingerprintDrifted
} from '../../pilot-core/src/main/resources/browser/browser-sidecar.mjs';

test('ref 身份校验拦住「属性被复制到别的元素」的误点', () => {
  const button = { tag: 'button', role: 'button', label: '提交订单', id: '', testId: 'submit', placeholder: '' };
  // 同一个元素（页面补全了 id 也算同一个）：不算漂移
  assert.equal(refFingerprintDrifted(button, { ...button, id: 'submit-1' }), false);
  // 换成另一个元素：同 ref 但是别的按钮
  assert.equal(refFingerprintDrifted(button, { ...button, label: '删除订单', testId: 'delete' }), true);
  // 身份信息缺失时不误报
  assert.equal(refFingerprintDrifted(button, { tag: 'button' }), false);
  assert.equal(refFingerprintDrifted(null, button), false);
});

test('browser-sidecar 默认镜像分辨率与画质达到清晰可读标准', () => {
  assert.equal(DEFAULT_MIRROR_WIDTH, 1280);
  assert.equal(DEFAULT_MIRROR_QUALITY, 78);
});

test('computeHistoryFlags 正确计算前进/后退可用性并忽略初始 about:blank', () => {
  assert.deepEqual(computeHistoryFlags([], -1), { canGoBack: false, canGoForward: false });
  assert.deepEqual(computeHistoryFlags([{ url: 'about:blank' }], 0), { canGoBack: false, canGoForward: false });

  // about:blank -> real page: 不允许后退回空白页
  assert.deepEqual(
    computeHistoryFlags([{ url: 'about:blank' }, { url: 'https://a.example/' }], 1),
    { canGoBack: false, canGoForward: false }
  );

  // about:blank -> page1 -> page2 (当前在 page2)
  assert.deepEqual(
    computeHistoryFlags(
      [{ url: 'about:blank' }, { url: 'https://a.example/' }, { url: 'https://b.example/' }],
      2
    ),
    { canGoBack: true, canGoForward: false }
  );

  // 后退到 page1：禁止再退回 about:blank，但可前进到 page2
  assert.deepEqual(
    computeHistoryFlags(
      [{ url: 'about:blank' }, { url: 'https://a.example/' }, { url: 'https://b.example/' }],
      1
    ),
    { canGoBack: false, canGoForward: true }
  );

  // 无 about:blank 的普通栈：p0 -> p1 -> p2，当前在 p1 可进可退
  assert.deepEqual(
    computeHistoryFlags(
      [{ url: 'https://a.example/' }, { url: 'https://b.example/' }, { url: 'https://c.example/' }],
      1
    ),
    { canGoBack: true, canGoForward: true }
  );
});

test('recordFallbackHistory 准确追踪回退导航栈并处理截断与前进/后退', () => {
  let stack = recordFallbackHistory(null, 'about:blank');
  assert.deepEqual(stack, { entries: [], index: -1 });

  stack = recordFallbackHistory(stack, 'https://a.example/');
  stack = recordFallbackHistory(stack, 'https://b.example/');
  assert.deepEqual(stack, { entries: ['https://a.example/', 'https://b.example/'], index: 1 });

  // 历史后退命中前一项而不是追加
  stack = recordFallbackHistory(stack, 'https://a.example/', true);
  assert.equal(stack.index, 0);
  assert.equal(stack.entries.length, 2);

  // 历史前进命中后一项
  stack = recordFallbackHistory(stack, 'https://b.example/', true);
  assert.equal(stack.index, 1);

  // 后退后再打开新页面：截断分叉未来历史
  stack = recordFallbackHistory(stack, 'https://a.example/', true);
  stack = recordFallbackHistory(stack, 'https://c.example/', false);
  assert.deepEqual(stack, { entries: ['https://a.example/', 'https://c.example/'], index: 1 });
});

test('normalizePointerCommand 支持右键 contextmenu、中键、双击与滚轮参数归一化', () => {
  assert.deepEqual(normalizePointerCommand({ action: 'contextmenu', x: 100.4, y: 200.6 }), {
    action: 'contextmenu',
    button: 'right',
    clickCount: 1,
    x: 100,
    y: 201,
    deltaX: 0,
    deltaY: 0
  });

  assert.deepEqual(normalizePointerCommand({ action: 'click', button: 'right', x: 10, y: 20 }), {
    action: 'click',
    button: 'right',
    clickCount: 1,
    x: 10,
    y: 20,
    deltaX: 0,
    deltaY: 0
  });

  assert.deepEqual(normalizePointerCommand({ action: 'dblclick', x: 50, y: 60 }), {
    action: 'dblclick',
    button: 'left',
    clickCount: 2,
    x: 50,
    y: 60,
    deltaX: 0,
    deltaY: 0
  });

  assert.deepEqual(normalizePointerCommand({ action: 'wheel', x: 12, y: 34, deltaY: 180 }), {
    action: 'wheel',
    button: 'left',
    clickCount: 1,
    x: 12,
    y: 34,
    deltaX: 0,
    deltaY: 180
  });

  assert.deepEqual(normalizePointerCommand({ action: 'unknown', button: 'middle', clickCount: 99 }), {
    action: 'click',
    button: 'middle',
    clickCount: 3,
    x: 0,
    y: 0,
    deltaX: 0,
    deltaY: 0
  });
});

test('browser-sidecar 通过符号链接路径直接启动时仍能完成握手（如 macOS /tmp 或 /var 临时目录）', async (t) => {
  const dir = await mkdtemp(join(tmpdir(), 'pilot-sidecar-sym-'));
  const targetDir = fileURLToPath(new URL('../../pilot-core/src/main/resources/browser', import.meta.url));
  const linkDir = join(dir, 'linked-browser');
  try {
    await symlink(targetDir, linkDir, 'dir');
  } catch (error) {
    await rm(dir, { recursive: true, force: true });
    if (error && (error.code === 'EPERM' || error.code === 'ENOTSUP')) {
      t.skip('当前平台环境无创建符号链接权限');
      return;
    }
    throw error;
  }

  try {
    const child = spawn(process.execPath, [join(linkDir, 'browser-sidecar.mjs')], {
      stdio: ['pipe', 'pipe', 'pipe']
    });
    const firstLine = await new Promise((resolve, reject) => {
      let buf = '';
      const timer = setTimeout(() => {
        child.kill();
        reject(new Error(`sidecar 未在超时内输出握手: ${buf}`));
      }, 5000);
      child.stdout.on('data', (chunk) => {
        buf += String(chunk);
        const nl = buf.indexOf('\n');
        if (nl >= 0) {
          clearTimeout(timer);
          resolve(buf.slice(0, nl));
        }
      });
      child.on('exit', (code) => {
        clearTimeout(timer);
        reject(new Error(`sidecar 提前退出 (${code}): ${buf}`));
      });
    });
    const handshake = JSON.parse(firstLine);
    assert.equal(handshake.id, 0);
    assert.equal(handshake.ok, true);
    child.stdin.end(JSON.stringify({ id: 1, op: 'shutdown' }) + '\n');
    await new Promise((resolve) => child.once('exit', resolve));
  } finally {
    await rm(dir, { recursive: true, force: true });
  }
});
