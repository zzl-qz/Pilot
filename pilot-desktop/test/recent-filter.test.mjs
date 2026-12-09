import test from 'node:test';
import assert from 'node:assert/strict';
import {
  isSelfOrInternalRecent,
  removeRecentByUrl,
  sanitizeRecents,
  upsertRecent
} from '../recent-filter.mjs';

test('isSelfOrInternalRecent 拦截内部协议、marker、Pilot 端口/同源及自身标题', () => {
  // 默认 Pilot 本地端口（localhost / IPv4 / IPv6）
  assert.equal(isSelfOrInternalRecent('http://localhost:9999/', '首页'), true);
  assert.equal(isSelfOrInternalRecent('http://127.0.0.1:9999/chat', '首页'), true);
  assert.equal(isSelfOrInternalRecent('http://[::1]:9999/session/1', '首页'), true);

  // 动态 shellOrigin 精确拦截（同源），但不误杀同主机不同端口
  assert.equal(
    isSelfOrInternalRecent('http://127.0.0.1:19999/chat/s1', '某页面', 'http://127.0.0.1:19999'),
    true
  );
  assert.equal(
    isSelfOrInternalRecent('http://127.0.0.1:8080/dashboard', '后台管理系统', 'http://127.0.0.1:19999'),
    false
  );

  // 本机控制口 /marker/<id> 占位页与非 http(s) 协议、非法 URL
  assert.equal(isSelfOrInternalRecent('http://127.0.0.1:43210/marker/abc-1', 'Tab'), true);
  assert.equal(isSelfOrInternalRecent('http://localhost:43210/marker/tab_1', '新标签'), true);
  assert.equal(isSelfOrInternalRecent('http://[::1]:43210/marker/0123456789abcdef', ''), true);
  assert.equal(isSelfOrInternalRecent('about:blank', ''), true);
  assert.equal(isSelfOrInternalRecent('data:text/html,<h1>hi</h1>', 'Data'), true);
  assert.equal(isSelfOrInternalRecent('javascript:void(0)', 'JS'), true);
  assert.equal(isSelfOrInternalRecent('chrome://settings', 'Settings'), true);
  assert.equal(isSelfOrInternalRecent('file:///Users/smt/test.html', 'Local'), true);
  assert.equal(isSelfOrInternalRecent('not a url', ''), true);
  assert.equal(isSelfOrInternalRecent('', ''), true);

  // 壳体自身标题（包含/精确匹配，含多空白归一化）
  assert.equal(isSelfOrInternalRecent('http://localhost:5173/', 'Pilot · 本地编码代理'), true);
  assert.equal(isSelfOrInternalRecent('http://localhost:5173/cite', 'Pilot   工作台 · 详情'), true);

  // 合法本地开发端口与含 /marker/ 的真实外部站点 -> 保留
  assert.equal(isSelfOrInternalRecent('http://localhost:5173/', 'Vite App', 'http://127.0.0.1:19999'), false);
  assert.equal(isSelfOrInternalRecent('http://localhost:3000/app', 'Next.js Dev', 'http://127.0.0.1:9999'), false);
  assert.equal(isSelfOrInternalRecent('http://127.0.0.1:8080/api/docs', 'Swagger UI', 'http://127.0.0.1:9999'), false);
  assert.equal(isSelfOrInternalRecent('http://localhost:5173/api/marker/demo', 'Local Map Demo', 'http://127.0.0.1:9999'), false);
  assert.equal(isSelfOrInternalRecent('https://docs.mapbox.com/mapbox-gl-js/example/marker/demo', 'Mapbox Marker', 'http://127.0.0.1:9999'), false);
  assert.equal(isSelfOrInternalRecent('https://docs.mapbox.com/api/marker/v1', 'Mapbox API', 'http://127.0.0.1:9999'), false);
  assert.equal(isSelfOrInternalRecent('https://example.com/docs', 'Example Docs', 'http://127.0.0.1:9999'), false);
});

test('sanitizeRecents 清洗旧 recents.json 脏数据、去重并保持合法条目顺序', () => {
  const dirty = [
    null,
    { url: 'http://localhost:9999/', title: 'Pilot' },
    { url: 'http://127.0.0.1:19999/workbench', title: 'Workspace' },
    { url: 'http://127.0.0.1:50001/marker/tab-1', title: '' },
    { url: 'about:blank', title: '' },
    { url: 'http://localhost:5173/app', title: 'Pilot · 本地编码代理' },
    { url: 'http://localhost:5173/real', title: 'Vite App', favicon: 'https://v.dev/f.ico' },
    { url: 'http://localhost:5173/real/', title: 'Vite App Duplicate' },
    { url: 'https://example.com', title: 'Example' }
  ];
  const { items, changed } = sanitizeRecents(dirty, 'http://127.0.0.1:19999', 12);
  assert.equal(changed, true);
  assert.deepEqual(items, [
    { url: 'http://localhost:5173/real', title: 'Vite App', favicon: 'https://v.dev/f.ico' },
    { url: 'http://localhost:5173/real/', title: 'Vite App Duplicate', favicon: '' },
    { url: 'https://example.com', title: 'Example', favicon: '' }
  ]);

  // 已规范列表再次清洗应返回 changed=false
  const cleanAgain = sanitizeRecents(
    [{ url: 'http://localhost:3000/', title: 'Dev', favicon: '' }],
    'http://127.0.0.1:19999',
    12
  );
  assert.equal(cleanAgain.changed, false);
  assert.equal(cleanAgain.items.length, 1);
});

test('upsertRecent 在后续标题更新为 Pilot 壳体时反清先前临时记录，并正确置顶合法访问', () => {
  // 1) did-navigate 先以 URL 写入
  const first = upsertRecent(
    [{ url: 'https://docs.example.com/', title: 'Docs', favicon: '' }],
    { url: 'http://localhost:5173/', title: 'localhost:5173', favicon: '' },
    'http://127.0.0.1:19999',
    12
  );
  assert.equal(first.changed, true);
  assert.equal(first.items.length, 2);
  assert.equal(first.items[0].url, 'http://localhost:5173/');

  // 2) page-title-updated 到来发现是 Pilot 工作台前端热重载页 -> 清除此前临时记录
  const second = upsertRecent(
    first.items,
    { url: 'http://localhost:5173', title: 'Pilot · 本地编码代理', favicon: '' },
    'http://127.0.0.1:19999',
    12
  );
  assert.equal(second.changed, true);
  assert.deepEqual(second.items, [{ url: 'https://docs.example.com/', title: 'Docs', favicon: '' }]);

  // 3) 再次访问已存在的合法站点 -> 置顶且不重复
  const third = upsertRecent(
    [
      { url: 'http://localhost:3000/', title: 'App 1', favicon: '' },
      { url: 'https://docs.example.com/', title: 'Docs Old', favicon: '' }
    ],
    { url: 'https://docs.example.com', title: 'Docs New', favicon: 'https://docs.example.com/icon.png' },
    'http://127.0.0.1:19999',
    12
  );
  assert.equal(third.changed, true);
  assert.deepEqual(third.items, [
    { url: 'https://docs.example.com', title: 'Docs New', favicon: 'https://docs.example.com/icon.png' },
    { url: 'http://localhost:3000/', title: 'App 1', favicon: '' }
  ]);
});

test('removeRecentByUrl 支持精确与标准化 URL 移除（支持删除与清空契约）', () => {
  const initial = [
    { url: 'https://example.com', title: 'Example', favicon: '' },
    { url: 'http://localhost:5173/demo', title: 'Demo', favicon: '' }
  ];

  const miss = removeRecentByUrl(initial, 'https://not-found.example.com');
  assert.equal(miss.removed, false);
  assert.equal(miss.items.length, 2);

  // 传入末尾带 / 的等价 URL 也能匹配移除
  const hit = removeRecentByUrl(initial, 'https://example.com/');
  assert.equal(hit.removed, true);
  assert.deepEqual(hit.items, [{ url: 'http://localhost:5173/demo', title: 'Demo', favicon: '' }]);
});
