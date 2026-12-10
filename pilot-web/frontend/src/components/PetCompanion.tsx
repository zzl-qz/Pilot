import { useCallback, useEffect, useRef, useState, type PointerEvent as ReactPointerEvent } from 'react';
import { useStore } from '../store.js';
import { runPhase } from '../lib/interaction.js';
import { safeLocalStorage } from '../lib/safe-storage.js';
import {
  clampPetPosition,
  petAvailableGutter,
  petBubbleAlignLeft,
  petViewOf,
  readPetPlacement,
  writePetPlacement,
  type PetMood,
  type PetPlacement,
  type PetSnapshot,
  type PetView
} from '../lib/pet-companion.js';
import { ActionButton } from './ui/ActionButton.js';
import { StatusPill, type StatusPillTone } from './ui/StatusPill.js';
import './pet-companion.css';

/** 折叠后的身位，与 lib 里坐标夹取的默认尺寸保持一致，保证拖到边上还能抓住。 */
const PET_SIZE = { width: 96, height: 112 };

const PILL_TONE: Record<PetMood, StatusPillTone> = {
  offline: 'neutral',
  waiting: 'warn',
  working: 'info',
  thinking: 'info',
  error: 'danger',
  done: 'ok',
  idle: 'neutral'
};

function viewportSize() {
  return { width: window.innerWidth, height: window.innerHeight };
}

/** 审批/选择卡都在输入框上方，把焦点送回输入区比另开一个面板更快。 */
function focusComposer() {
  const target = document.querySelector<HTMLElement>('#input-flow[contenteditable="true"], #input-flow textarea, #input-flow [contenteditable="true"]')
    || document.getElementById('input-flow');
  if (target) {
    target.focus();
    target.scrollIntoView?.({ block: 'nearest', behavior: 'smooth' });
    return;
  }
}

/**
 * 界面右下角的桌宠「doro」：读真实运行状态决定表情和台词，点开能直接批准、停止或看改动。
 * 折叠时只占角落一小块，不盖住对话与输入框。
 */
export function PetCompanion() {
  const running = useStore((state) => state.running);
  const cancelling = useStore((state) => state.cancelling);
  const approvals = useStore((state) => Object.keys(state.pendingApprovals || {}).length);
  const questions = useStore((state) => Object.keys(state.pendingQuestions || {}).length);
  const outcome = useStore((state) => state.lastOutcome);
  const changedFiles = useStore((state) => state.changedFiles?.length ?? 0);
  const planTotal = useStore((state) => state.planItems?.length ?? 0);
  const planDone = useStore((state) => (state.planItems || []).filter((item) => item.status === 'completed').length);
  const connected = useStore((state) => state.ui.connection.status === 'ok');
  // 检视栏或模态弹窗打开时暂时避让，避免右下角桌宠遮挡预览/审阅区或浮在暗色遮罩外侧分心。
  const inspectorOpen = useStore((state) => Boolean(state.ui.inspectorOpen));
  const modalOpen = useStore((state) => Boolean(
    state.ui.settingsOpen
    || state.ui.paletteOpen
    || state.ui.searchOpen
    || state.ui.shortcutsOpen
    || state.ui.resultsOpen
    || state.ui.ideasOpen
    || state.ui.schedulesOpen
    || state.ui.mobileConnectionOpen
    || state.ui.notificationsOpen
    || state.ui.picker
    || state.ui.projectEditor
    || state.ui.skillsInstall
    || state.ui.confirm
    || state.ui.checkpointDialog
    || state.ui.sandboxModal
    || state.ui.workspaceConflict
  ));
  const sidebarOpen = useStore((state) => Boolean(state.ui.sidebarOpen));
  const [viewport, setViewport] = useState(viewportSize);
  // 只在真的跑起来时才算阶段文案，避免空闲时也反复扫对话行。
  const phase = useStore((state) => (state.running ? runPhase({
    running: state.running,
    cancelling: state.cancelling,
    pausing: state.pausing,
    queueHeld: state.queueHeld,
    pendingApprovals: state.pendingApprovals,
    pendingQuestions: state.pendingQuestions,
    thread: state.thread,
    lastOutcome: state.lastOutcome
  }) : ''));

  const [placement, setPlacement] = useState<PetPlacement>(() => {
    try { return readPetPlacement(viewportSize(), safeLocalStorage()); } catch { return readPetPlacement(viewportSize()); }
  });
  const [open, setOpen] = useState(false);
  const [dragging, setDragging] = useState(false);
  const [variant, setVariant] = useState(0);
  const dragRef = useRef<{ pointerId: number; offsetX: number; offsetY: number; moved: boolean } | null>(null);

  const snapshot: PetSnapshot = {
    connected,
    running,
    cancelling,
    approvals,
    questions,
    phase,
    changedFiles,
    outcome,
    planDone,
    planTotal
  };
  const view: PetView = petViewOf(snapshot, variant);
  const pillTone = PILL_TONE[view.mood];
  const bubbleBelow = placement.y < 260;
  const bubbleAlignLeft = petBubbleAlignLeft(placement.x);
  const gutter = petAvailableGutter(viewport.width, sidebarOpen);
  const compact = gutter >= 76 && gutter < 104;
  const cramped = gutter < 76;

  // 气泡开着时换着说几句，不然盯着同一行字太闷。
  useEffect(() => {
    if (!open) return;
    const timer = window.setInterval(() => setVariant((value) => value + 1), 9000);
    return () => window.clearInterval(timer);
  }, [open]);

  useEffect(() => {
    const onResize = () => {
      const nextViewport = viewportSize();
      setViewport(nextViewport);
      setPlacement((prev) => ({ ...prev, ...clampPetPosition(prev, nextViewport, PET_SIZE) }));
    };
    window.addEventListener('resize', onResize);
    return () => window.removeEventListener('resize', onResize);
  }, []);

  // 换姿态时才下载贴图会闪一下空白，先把几条动画条都拉进缓存。
  useEffect(() => {
    for (const src of Object.values(DORO_STRIP)) new Image().src = src;
  }, []);

  const persist = useCallback((next: PetPlacement) => {
    writePetPlacement(next, safeLocalStorage());
  }, []);

  const onPointerDown = (event: ReactPointerEvent<HTMLDivElement>) => {
    if (event.button !== 0) return;
    const rect = event.currentTarget.getBoundingClientRect();
    dragRef.current = {
      pointerId: event.pointerId,
      offsetX: event.clientX - rect.left,
      offsetY: event.clientY - rect.top,
      moved: false
    };
    if (!event.currentTarget.hasPointerCapture(event.pointerId)) {
      event.currentTarget.setPointerCapture(event.pointerId);
    }
    setDragging(true);
  };

  const onPointerMove = (event: ReactPointerEvent<HTMLDivElement>) => {
    const drag = dragRef.current;
    if (!drag || drag.pointerId !== event.pointerId) return;
    const next = clampPetPosition(
      { x: event.clientX - drag.offsetX, y: event.clientY - drag.offsetY },
      viewportSize(),
      PET_SIZE
    );
    if (Math.abs(next.x - placement.x) > 2 || Math.abs(next.y - placement.y) > 2) drag.moved = true;
    setPlacement((prev) => ({ ...prev, ...next }));
  };

  const activatePet = () => {
    if (placement.minimized) {
      const next = { ...placement, minimized: false };
      setPlacement(next);
      persist(next);
      setOpen(true);
      return;
    }
    setOpen((value) => !value);
  };

  const onPointerUp = (event: ReactPointerEvent<HTMLDivElement>) => {
    const drag = dragRef.current;
    if (!drag) return;
    dragRef.current = null;
    setDragging(false);
    if (event.currentTarget.hasPointerCapture(drag.pointerId)) {
      event.currentTarget.releasePointerCapture(drag.pointerId);
    }
    persist(placement);
    // 没拖动就是点了一下：展开/收起气泡；缩在角落时点一下先恢复身位。
    if (!drag.moved) activatePet();
  };

  const stopPet = () => {
    setOpen(false);
    // 最小化就真的缩到右下角，留着原坐标会让 doro 悬在对话中间。
    const viewport = viewportSize();
    const next = {
      ...clampPetPosition(
        { x: viewport.width - PET_SIZE.width - 20, y: viewport.height - PET_SIZE.height - 20 },
        viewport,
        PET_SIZE
      ),
      minimized: true
    };
    setPlacement(next);
    persist(next);
  };

  // 打开审阅栏、全屏/模态弹窗或窄窗无右侧留白时暂时避让，绝不遮挡正文、输入栏或卡片。
  if (inspectorOpen) return null;
  if (modalOpen || cramped) return null;

  return (
    <div
      className={`pet-root${dragging ? ' is-dragging' : ''}${placement.minimized ? ' is-minimized' : ''}${compact ? ' is-compact' : ''}`}
      data-mood={view.mood}
      style={{ left: placement.x, top: placement.y, width: PET_SIZE.width }}
    >
      {open && !placement.minimized && (
        <div
          className={`pet-bubble${bubbleBelow ? ' is-below' : ''}${bubbleAlignLeft ? ' is-align-left' : ''}`}
          role="status"
          aria-live="polite"
        >
          <div className="pet-bubble-head">
            <StatusPill tone={pillTone} size="sm" dot pulse={view.mood === 'working' || view.mood === 'waiting'}>
              {view.label}
            </StatusPill>
            <ActionButton
              size="xs"
              variant="ghost"
              className="pet-bubble-hide"
              label="收起"
              title="收起气泡（也可以直接点一下 doro）"
              onClick={() => setOpen(false)}
            />
            <ActionButton
              size="xs"
              variant="ghost"
              className="pet-bubble-hide"
              label="角落"
              title="缩到右下角，只留 doro"
              onClick={stopPet}
            />
          </div>
          <p className="pet-line">{view.line}</p>
          <p className="pet-detail">{view.detail}</p>
          <PetActions mood={view.mood} />
        </div>
      )}
      <div
        className="pet-stage"
        role="button"
        tabIndex={0}
        aria-label={`桌宠 doro：${view.label}，${open ? '点击收起' : '点击查看进度'}`}
        title={`${view.label} · ${view.detail}`}
        onPointerDown={onPointerDown}
        onPointerMove={onPointerMove}
        onPointerUp={onPointerUp}
        onPointerCancel={onPointerUp}
        onKeyDown={(event) => {
          if (event.key !== 'Enter' && event.key !== ' ') return;
          event.preventDefault();
          activatePet();
        }}
      >
        <DoroArt mood={view.mood} />
      </div>
    </div>
  );
}

/** 只做一件事：把话说清；具体动作按当前姿态给出真实可执行的那几个。 */
function PetActions({ mood }: { mood: PetMood }) {
  const cancelRun = useStore((state) => state.cancelRun);
  const pauseRun = useStore((state) => state.pauseRun);
  const continueRun = useStore((state) => state.continueRun);
  const regenerate = useStore((state) => state.regenerate);
  const resolveApproval = useStore((state) => state.resolveApproval);
  const cancelling = useStore((state) => state.cancelling);
  const pausing = useStore((state) => state.pausing);
  const [resuming, setResuming] = useState(false);
  const changedFiles = useStore((state) => state.changedFiles?.length ?? 0);
  const firstApproval = useStore((state) => Object.values(state.pendingApprovals || {})[0] ?? null);
  // 其他会话在等：点了先切过去，审批还得那边当面点，不在后台替用户拍板。
  const otherSessionId = useStore((state) => {
    const mine = state.sessionId;
    const item = (state.globalPendingApprovals || []).find((entry) => entry.sessionId && entry.sessionId !== mine);
    return item?.sessionId ?? null;
  });

  if (mood === 'waiting') {
    if (firstApproval) {
      return (
        <div className="pet-actions">
          <ActionButton
            size="xs"
            variant="secondary"
            label="拒绝"
            onClick={() => void resolveApproval(firstApproval.callId, false)}
          />
          <ActionButton
            size="xs"
            variant="primary"
            label={`批准 ${firstApproval.name}`}
            title={String(firstApproval.name || '')}
            onClick={() => void resolveApproval(firstApproval.callId, true)}
          />
        </div>
      );
    }
    if (otherSessionId) {
      return (
        <div className="pet-actions">
          <ActionButton size="xs" variant="primary" label="切到那个会话" onClick={() => void useStore.getState().activate(otherSessionId)} />
        </div>
      );
    }
    return (
      <div className="pet-actions">
        <ActionButton size="xs" variant="secondary" label="去回答" onClick={focusComposer} />
      </div>
    );
  }

  if (mood === 'working' || mood === 'thinking') {
    return (
      <div className="pet-actions">
        <ActionButton
          size="xs"
          variant="ghost"
          label={pausing ? '暂停中…' : '暂停'}
          disabled={pausing || cancelling}
          onClick={() => void pauseRun()}
        />
        <ActionButton
          size="xs"
          variant="secondary"
          label={cancelling ? '停止中…' : '停下'}
          disabled={cancelling}
          onClick={() => void cancelRun()}
        />
      </div>
    );
  }

  if (mood === 'error') {
    return (
      <div className="pet-actions">
        <ActionButton size="xs" variant="primary" label="重来一次" onClick={() => void regenerate()} />
      </div>
    );
  }

  if (mood === 'done') {
    return (
      <div className="pet-actions">
        <ActionButton
          size="xs"
          variant="secondary"
          label="看改动"
          onClick={() => useStore.getState().setUi({ inspectorOpen: true, inspectorTab: 'changes' })}
        />
      </div>
    );
  }

  return (
    <div className="pet-actions">
      <ActionButton size="xs" variant="ghost" label="去输入框" onClick={focusComposer} />
      {changedFiles > 0 && (
        <ActionButton
          size="xs"
          variant="ghost"
          label="看改动"
          onClick={() => useStore.getState().setUi({ inspectorOpen: true, inspectorTab: 'changes' })}
        />
      )}
      <ActionButton
        size="xs"
        variant="ghost"
        label={resuming ? '正在继续…' : '继续上次'}
        disabled={resuming}
        aria-busy={resuming || undefined}
        onClick={async () => {
          if (resuming) return;
          setResuming(true);
          try {
            await continueRun();
          } finally {
            setResuming(false);
          }
        }}
      />
    </div>
  );
}

/**
 * 每个姿态一条 8 帧的横条动画（图在 public/pet/），换姿态只换图，不再逐帧画矢量。
 * 图用的是现成的 doro 精灵表（粉丝画的梗图素材，8 列 × 11 行、每格 192×208），
 * 挑了站立、走动、张口、开心、犯困、睡着几组动作，每组补齐成 8 帧；要改造型改图就行，不用碰代码。
 */
const DORO_STRIP: Record<PetMood, string> = {
  idle: '/pet/doro-idle.webp',
  thinking: '/pet/doro-thinking.webp',
  working: '/pet/doro-working.webp',
  waiting: '/pet/doro-waiting.webp',
  error: '/pet/doro-error.webp',
  done: '/pet/doro-done.webp',
  offline: '/pet/doro-offline.webp'
};

function DoroArt({ mood }: { mood: PetMood }) {
  return (
    <div className="pet-doro" aria-hidden="true">
      <img className="pet-doro-frame" src={DORO_STRIP[mood]} alt="" draggable={false} />
      {/* 状态角标：贴图本身不会举手，靠这几个小符号把「等审批 / 在算 / 在使劲」说清楚 */}
      {mood === 'waiting' && (
        <svg className="pet-sign pet-sign-alert" viewBox="0 0 20 20">
          <circle cx="10" cy="10" r="8.6" fill="#f2b544" />
          <rect x="8.7" y="4.6" width="2.6" height="6.6" rx="1.3" fill="#3a2600" />
          <circle cx="10" cy="14.6" r="1.5" fill="#3a2600" />
        </svg>
      )}
      {mood === 'thinking' && (
        <svg className="pet-sign pet-sign-dots" viewBox="0 0 24 16">
          <circle cx="4" cy="11" r="2.4" fill="#c9a8d6" />
          <circle cx="12" cy="7" r="3" fill="#c9a8d6" />
          <circle cx="20" cy="3" r="3.4" fill="#c9a8d6" />
        </svg>
      )}
      {(mood === 'working' || mood === 'offline') && (
        <svg className="pet-sign pet-sign-sweat" viewBox="0 0 12 16">
          <path d="M6 0 C9 6 11 9 11 11.4 C11 14 8.9 16 6 16 C3.1 16 1 14 1 11.4 C1 9 3 6 6 0 Z" fill="#9fd0f5" />
        </svg>
      )}
    </div>
  );
}
