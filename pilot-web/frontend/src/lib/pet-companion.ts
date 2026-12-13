/**
 * 桌宠 doro 的状态推断：把 store 里的真实运行切片翻译成姿态、台词与当前进度。
 *
 * <p>只做纯映射，不碰 React 与网络；这样宠物说的话始终来自真实状态，
 * 而不是随机卖萌——它得先知道你在干什么，才配叫「能干活的宠物」。
 */
export type PetMood = 'offline' | 'waiting' | 'working' | 'thinking' | 'error' | 'done' | 'idle';

export interface PetSnapshot {
  /** 与服务端的实时连接是否正常。 */
  connected: boolean;
  running: boolean;
  cancelling: boolean;
  /** 本会话待批准数（用户挡在审批卡上时宠物要喊人）。 */
  approvals: number;
  /** 本会话待选择数（ask_user 之类）。 */
  questions: number;
  /** 其他会话待批准数（跨会话感知用）。 */
  otherSessionApprovals?: number;
  /** 其他会话待选择数（跨会话感知用）。 */
  otherSessionQuestions?: number;
  /** 当前排队等待发送的任务数。 */
  queuedCount?: number;
  /** 本轮运行开始时间戳（毫秒）。 */
  runStartedAt?: number;
  /** 人话阶段，直接复用 lib/interaction 的 runPhase 结果，不再自己造一套文案。 */
  phase: string;
  /** 上一轮改动文件数，用于「干完了」姿态的进度文案。 */
  changedFiles: number;
  /** 上一轮结论（失败时含 error 字样），没跑过为空串。 */
  outcome: string;
  planDone: number;
  planTotal: number;
}

export interface PetView {
  mood: PetMood;
  /** 状态胶囊上的短标签，例如「干活中」。 */
  label: string;
  /** 气泡里那句台词，随 variant 轮换。 */
  line: string;
  /** 气泡里的真实进度，不含台词。 */
  detail: string;
}

const LABELS: Record<PetMood, string> = {
  offline: '掉线了',
  waiting: '等你点',
  working: '干活中',
  thinking: '想事情',
  error: '出错了',
  done: '干完了',
  idle: '待命中'
};

/**
 * 每个姿态几句台词。顺序即轮换顺序，同一个姿态连续待着时会换着说。
 * waiting / error 的话术带明确指向：点开就能处理，避免喊完人还是不知道该干嘛。
 */
const LINES: Record<PetMood, readonly string[]> = {
  offline: ['呜……连不上主人了', '线断啦，先等下再叫我'],
  waiting: ['主人，这里卡住了', '审批卡等你点头呢', '有个选择要你拍板'],
  working: ['doro 正在敲键盘', '手上有活，先别催', '一爪一个文件'],
  thinking: ['让 doro 理一下思路', '嗯……先看看代码', '在盘算从哪儿下手'],
  error: ['呜，这次挂了', '报错了，要不要再来一遍', '没跑通，得看看日志'],
  done: ['收工，检查都过了', '干完啦，来看看改动', '这轮齐活了'],
  idle: ['doro 在待命', '有活随时喊我', '趴在键盘上等你']
};

const PAT_LINES: readonly string[] = [
  '蹭蹭主人的手，元气充满啦！',
  'doro 收到鼓励了，继续陪你写代码~',
  '被夸得好开心，随时待命干活！',
  '咕噜咕噜…电量已充至 100%！'
];

function pick(lines: readonly string[], variant: number): string {
  if (lines.length === 0) return '';
  const index = Math.abs(Math.trunc(Number(variant) || 0)) % lines.length;
  return lines[index];
}

function waitingDetail(approvals: number, questions: number): string {
  const parts: string[] = [];
  if (approvals > 0) parts.push(`待批准 ${approvals} 项`);
  if (questions > 0) parts.push(`待选择 ${questions} 项`);
  return parts.join(' · ');
}

function otherWaitingCount(snapshot: PetSnapshot): number {
  const approvals = Math.max(0, Number(snapshot.otherSessionApprovals) || 0);
  const questions = Math.max(0, Number(snapshot.otherSessionQuestions) || 0);
  return approvals + questions;
}

/** runPhase 里这些阶段说明模型已经动手了，其余「正在…」只是思考或收尾。 */
const WORKING_PHASES = new Set([
  '正在读取',
  '正在修改',
  '正在测试',
  '正在执行命令',
  '正在等待命令',
  '正在浏览',
  '正在执行',
  '正在停止命令'
]);

function moodOf(snapshot: PetSnapshot): PetMood {
  if (!snapshot.connected) return 'offline';
  if (snapshot.approvals > 0 || snapshot.questions > 0) return 'waiting';
  if (snapshot.running) return WORKING_PHASES.has(snapshot.phase) ? 'working' : 'thinking';
  if (otherWaitingCount(snapshot) > 0) return 'waiting';
  if (snapshot.outcome === 'NEED_INPUT') return 'waiting';
  if (/error|fail/i.test(snapshot.outcome)) return 'error';
  if (snapshot.changedFiles > 0) return 'done';
  return 'idle';
}

export function petMoodOf(snapshot: PetSnapshot): PetMood {
  return moodOf(snapshot);
}

export function petViewOf(snapshot: PetSnapshot, variant = 0): PetView {
  const mood = moodOf(snapshot);
  const phase = String(snapshot.phase || '').trim();
  const queued = Math.max(0, Number(snapshot.queuedCount) || 0);
  const queueSuffix = queued > 0 ? ` · 排队 ${queued} 条` : '';
  let detail = '';
  if (mood === 'waiting') {
    const localWaiting = waitingDetail(snapshot.approvals, snapshot.questions);
    const otherWaiting = otherWaitingCount(snapshot);
    detail = localWaiting || (otherWaiting > 0 ? `其他会话待处理 ${otherWaiting} 项` : phase || '等你回来继续');
  } else if (mood === 'working') {
    detail = `${phase || '正在干活'}${queueSuffix}`;
  } else if (mood === 'thinking') {
    detail = `${snapshot.cancelling ? '正在收尾，马上停' : phase || '模型在想，还没动工具'}${queueSuffix}`;
  } else if (mood === 'done') {
    detail = `刚结束 · 动了 ${snapshot.changedFiles} 个文件`;
  } else if (mood === 'idle') {
    if (snapshot.planTotal > 0) detail = `计划 ${Math.min(snapshot.planDone, snapshot.planTotal)}/${snapshot.planTotal}`;
    else detail = queued > 0 ? `待发送队列 ${queued} 条` : '没有正在跑的任务';
  } else if (mood === 'offline') {
    detail = '连接已断开，数据可能不是最新的';
  } else {
    detail = phase || '上一轮没跑通';
  }
  return { mood, label: LABELS[mood], line: pick(LINES[mood], variant), detail };
}

/** 根据累计摸摸头次数返回温暖互动回应文案。 */
export function petPatLine(count: number): string {
  const index = Math.max(0, Math.trunc(Number(count) || 1) - 1);
  return pick(PAT_LINES, index);
}

/** 将本轮开始时间戳格式化为简短耗时标签（如 15s / 2m 08s），未运行时返回空串。 */
export function formatPetElapsed(startedAt: number, now = Date.now()): string {
  if (!Number.isFinite(startedAt) || startedAt <= 0) return '';
  const totalSec = Math.max(0, Math.floor((now - startedAt) / 1000));
  if (totalSec < 60) return `${totalSec}s`;
  if (totalSec < 3600) {
    const mins = Math.floor(totalSec / 60);
    const secs = String(totalSec % 60).padStart(2, '0');
    return `${mins}m ${secs}s`;
  }
  const hours = Math.floor(totalSec / 3600);
  const mins = Math.floor((totalSec % 3600) / 60);
  return `${hours}h ${mins}m`;
}

/** 仅在切入待处理、完成或出错等重要节点时主动轻量冒泡，避免日常工作打扰。 */
export function shouldAutoPeek(prevMood: PetMood | null, nextMood: PetMood): boolean {
  if (!prevMood || prevMood === nextMood) return false;
  return nextMood === 'waiting' || nextMood === 'done' || nextMood === 'error';
}

export interface PetPlacement {
  x: number;
  y: number;
  minimized: boolean;
}

/** 宠物贴靠容器的边缘留白，避免压住滚动条与输入框。 */
const EDGE = 12;

/** 把拖动后的坐标收进可视区；宠物尺寸按折叠后的最小形态算，保证还能抓得住。 */
export function clampPetPosition(
  position: { x: number; y: number },
  viewport: { width: number; height: number },
  size: { width: number; height: number } = { width: 96, height: 108 }
): { x: number; y: number } {
  const maxX = Math.max(EDGE, Number(viewport.width) - size.width - EDGE);
  const maxY = Math.max(EDGE, Number(viewport.height) - size.height - EDGE);
  return {
    x: Math.round(Math.min(maxX, Math.max(EDGE, Number(position.x) || 0))),
    y: Math.round(Math.min(maxY, Math.max(EDGE, Number(position.y) || 0)))
  };
}

/** 默认停在右下角安全留白区：与居中 760px 对话/输入列错开，不压起步卡、排队栏与消息气泡。 */
export function defaultPetPosition(viewport: { width: number; height: number }): { x: number; y: number } {
  return clampPetPosition({ x: Number(viewport.width) - 108, y: Number(viewport.height) - 124 }, viewport);
}

/** 根据桌宠当前水平坐标决定气泡对齐方向，拖到屏幕左侧时向右展开，绝不裁出左视口。 */
export function petBubbleAlignLeft(x: number, bubbleWidth = 248): boolean {
  return Number(x) < bubbleWidth + 12;
}

/** 计算居中对话列右侧是否还有足够留白安放桌宠，避免窄窗/分屏下盖住消息或发送按钮。 */
export function petAvailableGutter(viewportWidth: number, sidebarOpen: boolean): number {
  const sidebarWidth = sidebarOpen && viewportWidth > 960 ? 288 : 0;
  const mainWidth = Math.max(0, viewportWidth - sidebarWidth);
  return Math.max(0, (mainWidth - 760) / 2);
}

interface PetStorage { getItem(key: string): string | null; setItem(key: string, value: string): void }

const STORAGE_KEY = 'pilot.pet';
export const PET_ENABLED_KEY = 'pilot.pet.enabled';

/**
 * 读取桌面伙伴显示开关：
 * - 显式保存过 `'1'` 时开启；
 * - 默认关闭以保持编码界面简洁。
 */
export function readPetEnabled(storage?: PetStorage | null): boolean {
  if (!storage || typeof storage.getItem !== 'function') return false;
  try {
    return storage.getItem(PET_ENABLED_KEY) === '1';
  } catch {
    return false;
  }
}

export function writePetEnabled(enabled: boolean, storage?: PetStorage | null): void {
  if (!storage || typeof storage.setItem !== 'function') return;
  try {
    storage.setItem(PET_ENABLED_KEY, enabled ? '1' : '0');
  } catch {
    return;
  }
}

/** 读本地保存的位置；坏数据当没存过，回到右下角。 */
export function readPetPlacement(
  viewport: { width: number; height: number },
  storage?: PetStorage | null
): PetPlacement {
  const fallback = { ...defaultPetPosition(viewport), minimized: false };
  if (!storage || typeof storage.getItem !== 'function') return fallback;
  try {
    const saved = JSON.parse(storage.getItem(STORAGE_KEY) || 'null');
    if (!saved || typeof saved !== 'object') return fallback;
    const x = Number(saved.x);
    const y = Number(saved.y);
    if (!Number.isFinite(x) || !Number.isFinite(y)) return fallback;
    return { ...clampPetPosition({ x, y }, viewport), minimized: saved.minimized === true };
  } catch {
    return fallback;
  }
}

export function writePetPlacement(placement: PetPlacement | null | undefined, storage?: PetStorage | null): void {
  if (!storage || typeof storage.setItem !== 'function') return;
  try {
    storage.setItem(STORAGE_KEY, JSON.stringify({
      x: Math.round(Number(placement?.x) || 0),
      y: Math.round(Number(placement?.y) || 0),
      minimized: placement?.minimized === true
    }));
  } catch {
    // 存不下只影响下次启动的位置，不阻断当前拖动。
    return;
  }
}

export type PetSize = 'normal' | 'compact';

export interface PetPreferences {
  size: PetSize;
  autoPeek: boolean;
  patCount: number;
}

export const PET_PREFS_KEY = 'pilot.pet.prefs';
export const PET_PREFS_EVENT = 'pilot:pet-prefs-change';
export const PET_RESET_EVENT = 'pilot:pet-reset-position';
export const DEFAULT_PET_PREFERENCES: PetPreferences = { size: 'normal', autoPeek: true, patCount: 0 };

/** 读取桌宠尺寸、主动冒泡与累计互动偏好，损坏数据时安全回退默认值。 */
export function readPetPreferences(storage?: PetStorage | null): PetPreferences {
  if (!storage || typeof storage.getItem !== 'function') return { ...DEFAULT_PET_PREFERENCES };
  try {
    const raw = storage.getItem(PET_PREFS_KEY);
    if (!raw) return { ...DEFAULT_PET_PREFERENCES };
    const parsed = JSON.parse(raw);
    if (!parsed || typeof parsed !== 'object') return { ...DEFAULT_PET_PREFERENCES };
    return {
      size: parsed.size === 'compact' ? 'compact' : 'normal',
      autoPeek: parsed.autoPeek !== false,
      patCount: Math.max(0, Math.trunc(Number(parsed.patCount) || 0))
    };
  } catch (readError) {
    console.debug('[pet] 读取桌宠偏好失败，已回退默认偏好', readError);
    return { ...DEFAULT_PET_PREFERENCES };
  }
}

/** 持久化桌宠尺寸、主动冒泡与累计互动偏好。 */
export function writePetPreferences(prefs: PetPreferences, storage?: PetStorage | null): void {
  if (!storage || typeof storage.setItem !== 'function') return;
  try {
    storage.setItem(PET_PREFS_KEY, JSON.stringify({
      size: prefs.size === 'compact' ? 'compact' : 'normal',
      autoPeek: prefs.autoPeek !== false,
      patCount: Math.max(0, Math.trunc(Number(prefs.patCount) || 0))
    }));
  } catch (writeError) {
    console.debug('[pet] 写入桌宠偏好失败', writeError);
  }
}

export function notifyPetPreferencesChanged(prefs: PetPreferences): void {
  if (typeof window !== 'undefined' && typeof CustomEvent === 'function') {
    window.dispatchEvent(new CustomEvent(PET_PREFS_EVENT, { detail: prefs }));
  }
}

export function notifyPetPositionReset(): void {
  if (typeof window !== 'undefined' && typeof CustomEvent === 'function') {
    window.dispatchEvent(new CustomEvent(PET_RESET_EVENT));
  }
}
