import test from 'node:test';
import assert from 'node:assert/strict';

const originalWindow = globalThis.window;
globalThis.window = { fetch: async () => new Response('[]') };
const { api } = await import('../../../frontend/src/api.js');
const { syncBookmarks, normalizeBookmarks } = await import('../../../frontend/src/lib/bookmark-sync.js');
if (originalWindow === undefined) delete globalThis.window; else globalThis.window = originalWindow;

test('并发拉取书签合并为单次请求并校验返回格式', async t => {
  const originalBookmarks = api.bookmarks;
  t.after(() => { api.bookmarks = originalBookmarks; });
  let resolve;
  let calls = 0;
  api.bookmarks = async session => {
    calls++;
    assert.equal(session, 'race');
    return new Promise(done => { resolve = done; });
  };
  const first = syncBookmarks('race');
  const second = syncBookmarks('race');
  assert.equal(first, second);
  assert.equal(calls, 1);
  resolve([{ sequence: 1, title: '中文书签', preview: '', blockId: 'r1:0:0' }]);
  const result = await first;
  assert.equal(result[0].id, '1');
  assert.equal(result[0].blockId, 'r1:0:0');
  assert.throws(() => normalizeBookmarks({}), /格式无效/);
  assert.throws(() => normalizeBookmarks([null]), /格式无效/);
  assert.throws(() => normalizeBookmarks([{ sequence: '2', title: '无效游标' }]), /格式无效/);
});
