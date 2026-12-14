import assert from 'node:assert/strict';
import {
  DEFAULT_PET_PREFERENCES,
  clampPetPosition,
  defaultPetPosition,
  formatPetElapsed,
  petAvailableGutter,
  petBubbleAlignLeft,
  petMoodOf,
  petPatLine,
  petViewOf,
  readPetEnabled,
  readPetPlacement,
  readPetPreferences,
  shouldAutoPeek,
  writePetEnabled,
  writePetPlacement,
  writePetPreferences
} from '../src/lib/pet-companion.ts';

const base = {
  connected: true,
  running: false,
  cancelling: false,
  approvals: 0,
  questions: 0,
  phase: '',
  changedFiles: 0,
  outcome: '',
  planDone: 0,
  planTotal: 0
};

// 状态优先级：断线 > 等审批 > 运行中 > 失败 > 有改动 > 待命
assert.equal(petMoodOf({ ...base, connected: false, running: true }), 'offline');
assert.equal(petMoodOf({ ...base, running: true, approvals: 1 }), 'waiting', '有审批时压过运行中');
assert.equal(petMoodOf({ ...base, running: true }), 'thinking', '运行中但还没动工具＝思考');
assert.equal(petMoodOf({ ...base, running: true, phase: '正在测试' }), 'working');
assert.equal(petMoodOf({ ...base, running: true, phase: '正在回复' }), 'thinking', '只在回话不算动手');
assert.equal(petMoodOf({ ...base, outcome: 'NEED_INPUT' }), 'waiting', '等补充也属于要人处理');
assert.equal(petMoodOf({ ...base, outcome: 'ERROR: build failed' }), 'error');
assert.equal(petMoodOf({ ...base, changedFiles: 3 }), 'done');
assert.equal(petMoodOf(base), 'idle');

// 台词随 variant 轮换，且始终来自对应姿态，不会串台
const workingA = petViewOf({ ...base, running: true, phase: '正在修改' }, 0);
const workingB = petViewOf({ ...base, running: true, phase: '正在修改' }, 1);
assert.equal(workingA.mood, 'working');
assert.equal(workingA.detail, '正在修改');
assert.notEqual(workingA.line, workingB.line);
assert.equal(petViewOf({ ...base, running: true, phase: '正在修改' }, -1).line, workingB.line, '负数 variant 也要落回合法台词');
assert.equal(petViewOf({ ...base, running: true, phase: '正在修改' }, 1).detail, workingB.detail, '台词轮换不影响进度文案');

// 进度文案读取真实数字
const waiting = petViewOf({ ...base, running: true, approvals: 2, questions: 1 });
assert.equal(waiting.detail, '待批准 2 项 · 待选择 1 项');
assert.equal(petViewOf({ ...base, changedFiles: 4 }).detail, '刚结束 · 动了 4 个文件');
assert.equal(petViewOf({ ...base, planDone: 3, planTotal: 5 }).detail, '计划 3/5');
assert.equal(petViewOf({ ...base, planDone: 9, planTotal: 5 }).detail, '计划 5/5', '进度不越界');
assert.equal(petViewOf({ ...base, cancelling: true, running: true }).detail, '正在收尾，马上停');
assert.equal(petViewOf({ ...base, running: true, phase: '等待选择' }).detail, '等待选择', '没有计数时用真实阶段兜底');

// 坐标夹取：小视口不越界，也不会被夹成负数
const clamped = clampPetPosition({ x: 5000, y: 5000 }, { width: 1200, height: 800 });
assert.deepEqual(clamped, { x: 1200 - 96 - 12, y: 800 - 108 - 12 });
assert.deepEqual(clampPetPosition({ x: -80, y: 0 }, { width: 1200, height: 800 }), { x: 12, y: 12 });
assert.deepEqual(clampPetPosition({ x: 40, y: 40 }, { width: 100, height: 100 }), { x: 12, y: 12 }, '视口比宠物还小时退到留白位置');

// 默认位置必须落在右下角安全留白区内，不悬停在正文/起步卡中段
const fallback = defaultPetPosition({ width: 1440, height: 900 });
assert.ok(fallback.x > 0 && fallback.y > 0);
assert.ok(fallback.x + 96 <= 1440 && fallback.y + 108 <= 900);
assert.ok(fallback.y >= 900 - 140, '默认停靠在底部输入栏旁，避免盖住起步卡与排队栏');

// 气泡左右自适应对齐与窄窗留白检测
assert.equal(petBubbleAlignLeft(20), true, '拖到左侧边缘时气泡向右展开，避免裁出左视口');
assert.equal(petBubbleAlignLeft(1100), false, '位于右侧时气泡保持右对齐');
assert.ok(petAvailableGutter(1280, true) >= 104, '1280 宽桌面端有足够右侧留白显示桌宠');
assert.ok(petAvailableGutter(820, false) < 76, '820 窄窗无右侧留白时应自动避让');

// 位置持久化：坏数据回落默认值，读写闭环
const memory = new Map();
const storage = {
  getItem: (key) => (memory.has(key) ? memory.get(key) : null),
  setItem: (key, value) => { memory.set(key, value); }
};
assert.deepEqual(readPetPlacement({ width: 1440, height: 900 }, null), { ...fallback, minimized: false });
writePetPlacement({ x: 300, y: 200, minimized: true }, storage);
assert.deepEqual(readPetPlacement({ width: 1440, height: 900 }, storage), { x: 300, y: 200, minimized: true });
storage.setItem('pilot.pet', '{不是 JSON');
assert.deepEqual(readPetPlacement({ width: 1440, height: 900 }, storage), { ...fallback, minimized: false });
writePetPlacement({ x: 99999, y: -5, minimized: false }, storage);
const stored = readPetPlacement({ width: 1440, height: 900 }, storage);
assert.ok(stored.x <= 1440 - 96 - 12 && stored.y >= 12, '写入越界坐标后读回也会被夹取');

// 开关偏好：新用户默认关闭、老用户（有 pilot.pet 位置记录）平滑保留开启、显式设置优先生效
const freshMap = new Map();
const freshStorage = {
  getItem: (key) => (freshMap.has(key) ? freshMap.get(key) : null),
  setItem: (key, value) => { freshMap.set(key, value); }
};
assert.equal(readPetEnabled(freshStorage), false, '新用户默认关闭桌宠');
assert.equal(readPetEnabled(storage), false, '未显式开启时默认关闭桌宠');
writePetEnabled(true, storage);
assert.equal(readPetEnabled(storage), true, '显式开启后生效');
writePetEnabled(false, storage);
assert.equal(readPetEnabled(storage), false, '显式关闭后应隐藏');
writePetEnabled(true, freshStorage);
assert.equal(readPetEnabled(freshStorage), true, '新用户显式开启后生效');

// 跨会话等待感知、队列提示、耗时格式化、摸摸头与偏好持久化
assert.equal(petMoodOf({ ...base, otherSessionApprovals: 1 }), 'waiting', '空闲时其他会话有审批也要亮起等待态');
assert.equal(petViewOf({ ...base, otherSessionApprovals: 2 }).detail, '其他会话待处理 2 项');
assert.match(petViewOf({ ...base, running: true, phase: '正在测试', queuedCount: 3 }).detail, /排队 3 条/);
assert.equal(formatPetElapsed(0, 10000), '');
assert.equal(formatPetElapsed(1000, 16000), '15s');
assert.equal(formatPetElapsed(1000, 129000), '2m 08s');
assert.notEqual(petPatLine(1), petPatLine(2));
assert.equal(shouldAutoPeek('working', 'done'), true);
assert.equal(shouldAutoPeek('idle', 'working'), false);
assert.equal(shouldAutoPeek('waiting', 'waiting'), false);

assert.deepEqual(readPetPreferences(freshStorage), DEFAULT_PET_PREFERENCES);
writePetPreferences({ size: 'compact', autoPeek: false, patCount: 5 }, freshStorage);
assert.deepEqual(readPetPreferences(freshStorage), { size: 'compact', autoPeek: false, patCount: 5 });
freshStorage.setItem('pilot.pet.prefs', '{bad');
assert.deepEqual(readPetPreferences(freshStorage), DEFAULT_PET_PREFERENCES);

console.log('pet-companion: 全部断言通过');
