import test from 'node:test';
import assert from 'node:assert/strict';
import { createStoreRuntime } from '../src/store/runtime.js';

test('StoreRuntime 隔离序号、提示定时器与待处理追踪态，reset 一次性彻底清理', async () => {
  const runtime = createStoreRuntime();
  let closed = 0;
  let circuitOpen = true;
  let resetCalls = 0;
  runtime.bindStreams({
    isCircuitOpen: () => circuitOpen,
    resetCircuit: () => {
      resetCalls += 1;
      circuitOpen = false;
    },
    closeAll: () => { closed += 1; }
  });

  assert.equal(runtime.isStreamCircuitOpen(), true);
  runtime.resetStreamCircuit();
  assert.equal(resetCalls, 1);
  assert.equal(runtime.isStreamCircuitOpen(), false);

  const s1 = runtime.nextLoadSequence('caps');
  const s2 = runtime.nextLoadSequence('caps');
  assert.equal(runtime.isLoadSequenceCurrent('caps', s1), false);
  assert.equal(runtime.isLoadSequenceCurrent('caps', s2), true);

  let expired = 0;
  let invoked = 0;
  runtime.scheduleNotice(() => { invoked += 1; }, 40, () => { expired += 1; });
  const firstTrack = runtime.updateInteractionTracking(3);
  assert.deepEqual(firstTrack, { prevCount: 0, wasInitialized: false });
  const secondTrack = runtime.updateInteractionTracking(5);
  assert.deepEqual(secondTrack, { prevCount: 3, wasInitialized: true });

  // reset 必须取消未到期的 notice 定时器、清空回调与请求序号、复位初始化态并关闭流
  runtime.reset();
  assert.equal(closed, 1);
  assert.equal(runtime.isLoadSequenceCurrent('caps', s2), false);
  assert.equal(runtime.takeNoticeCallback(), null);
  assert.deepEqual(runtime.updateInteractionTracking(1), { prevCount: 0, wasInitialized: false });

  await new Promise(resolve => setTimeout(resolve, 60));
  assert.equal(expired, 0, 'reset 后旧提示定时器不能再触发');
  assert.equal(invoked, 0);

  // 正常 takeNoticeCallback 只取一次并取消过期回调
  runtime.scheduleNotice(() => { invoked += 1; }, 30, () => { expired += 1; });
  const cb = runtime.takeNoticeCallback();
  assert.equal(typeof cb, 'function');
  cb();
  assert.equal(invoked, 1);
  assert.equal(runtime.takeNoticeCallback(), null);
  await new Promise(resolve => setTimeout(resolve, 50));
  assert.equal(expired, 0);
});
