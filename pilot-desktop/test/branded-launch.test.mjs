import test from 'node:test';
import assert from 'node:assert/strict';
import { brandedExecutableFor } from '../branded-launch.mjs';

const electron = 'C:\\Pilot\\node_modules\\electron\\dist\\electron.exe';
const branded = 'C:\\Pilot\\node_modules\\electron\\dist\\Pilot.exe';

test('Windows 从 electron.exe 启动且存在品牌壳时返回 Pilot.exe', () => {
  assert.equal(brandedExecutableFor(electron, {
    platform: 'win32', exists: path => path === branded, env: {}
  }), branded);
});

test('品牌壳不存在时不重启，避免启动失败', () => {
  assert.equal(brandedExecutableFor(electron, {
    platform: 'win32', exists: () => false, env: {}
  }), null);
});

test('已经由品牌壳启动时不再重启', () => {
  assert.equal(brandedExecutableFor(branded, {
    platform: 'win32', exists: () => true, env: {}
  }), null);
});

test('非 Windows、smoke 与已重启标记下都不触发', () => {
  const options = { platform: 'linux', exists: () => true, env: {} };
  assert.equal(brandedExecutableFor(electron, options), null);
  assert.equal(brandedExecutableFor(electron, { ...options, platform: 'win32', smoke: true }), null);
  assert.equal(brandedExecutableFor(electron, {
    ...options, platform: 'win32', env: { PILOT_DESKTOP_RELAUNCHED: '1' }
  }), null);
});
