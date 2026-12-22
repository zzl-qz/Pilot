// 已遵守 Clean Code 规范版本：v1.0
import { useEffect, useRef } from 'react';
import { useStore } from '../store.js';
import {
  clampPetPosition, defaultPetPosition, formatPetElapsed, notifyPetPreferencesChanged,
  petBubbleAlignLeft, petMoodOf, petViewOf, writePetPreferences, type PetMood, type PetSnapshot, type PetView
} from '../lib/pet-companion.js';
import { safeLocalStorage } from '../lib/safe-storage.js';
import { PetCompanionBubble, type PetBubbleCallbacks } from './PetCompanionBubble.js';
import { DORO_STRIP, DoroArt, PetPeekToast } from './PetDoroArt.js';
import { type StatusPillTone } from './ui/StatusPill.js';
import { usePetController } from './usePetController.js';
import { PET_NORMAL_SIZE, selectHasModalOpen, usePetRuntimeSnapshot, viewportSize } from './usePetRuntime.js';
import './pet-companion.css';

const PILL_TONE: Record<PetMood, StatusPillTone> = {
  offline: 'neutral', waiting: 'warn', working: 'info', thinking: 'info', error: 'danger', done: 'ok', idle: 'neutral'
};

function minimizeToCorner(pet: ReturnType<typeof usePetController>): void {
  pet.setOpen(false);
  const vp = viewportSize();
  const base = { x: vp.width - PET_NORMAL_SIZE.width - 20, y: vp.height - PET_NORMAL_SIZE.height - 20 };
  const next = { ...clampPetPosition(base, vp, PET_NORMAL_SIZE), minimized: true };
  pet.setPlacement(next);
  pet.persistPlacement(next);
}

function toggleAutoPeekPref(pet: ReturnType<typeof usePetController>): void {
  const next = { ...pet.prefs, autoPeek: !pet.prefs.autoPeek };
  pet.setPrefs(next);
  writePetPreferences(next, safeLocalStorage());
  notifyPetPreferencesChanged(next);
}

function resetPetPosition(pet: ReturnType<typeof usePetController>): void {
  const next = { ...defaultPetPosition(viewportSize()), minimized: false };
  pet.setPlacement(next);
  pet.persistPlacement(next);
}

function buildBubbleCallbacks(pet: ReturnType<typeof usePetController>): PetBubbleCallbacks {
  return {
    onPat: pet.handlePat,
    onMinimize: () => minimizeToCorner(pet),
    onClose: () => pet.setOpen(false),
    onToggleAutoPeek: () => toggleAutoPeekPref(pet),
    onResetPosition: () => resetPetPosition(pet),
    onOpenSettings: () => {
      pet.setOpen(false);
      useStore.getState().setUi({ settingsOpen: true, settingsSection: 'appearance' });
    }
  };
}

function PetStageButton({ pet, view }: {
  readonly pet: ReturnType<typeof usePetController>;
  readonly view: PetView;
}) {
  return (
    <div className="pet-stage" role="button" tabIndex={0}
      aria-label={`桌宠 doro：${view.label}，${pet.open ? '点击收起' : '点击查看进度'}`}
      title={`${view.label} · ${view.detail}`}
      onPointerDown={pet.drag.onPointerDown} onPointerMove={pet.drag.onPointerMove}
      onPointerUp={pet.drag.onPointerUp} onPointerCancel={pet.drag.onPointerUp}
      onKeyDown={(event) => {
        if (event.key === 'Enter' || event.key === ' ') { event.preventDefault(); pet.activatePet(); }
      }}>
      <DoroArt mood={view.mood} minimized={pet.placement.minimized} patBurst={pet.patAnimating} />
    </div>
  );
}

function computeSurfaceState(pet: ReturnType<typeof usePetController>, snapshot: PetSnapshot) {
  const origin = defaultPetPosition(pet.viewport);
  const canReset = Math.abs(pet.placement.x - origin.x) > 16 || Math.abs(pet.placement.y - origin.y) > 16;
  const elapsed = snapshot.running ? formatPetElapsed(snapshot.runStartedAt || 0, pet.nowMs) : '';
  return { canReset, bubbleBelow: pet.placement.y < 260, alignLeft: petBubbleAlignLeft(pet.placement.x), elapsed };
}

function ExpandedBubble({ pet, snapshot, view, layout }: {
  readonly pet: ReturnType<typeof usePetController>;
  readonly snapshot: PetSnapshot;
  readonly view: PetView;
  readonly layout: ReturnType<typeof computeSurfaceState>;
}) {
  return (
    <PetCompanionBubble view={view} pillTone={PILL_TONE[view.mood]}
      displayLine={pet.patReplyLine || view.line} bubbleBelow={layout.bubbleBelow}
      bubbleAlignLeft={layout.alignLeft} elapsedLabel={layout.elapsed}
      planDone={snapshot.planDone} planTotal={snapshot.planTotal}
      prefs={pet.prefs} canResetPosition={layout.canReset} callbacks={buildBubbleCallbacks(pet)} />
  );
}

function PetActivePopover({ pet, snapshot, view }: {
  readonly pet: ReturnType<typeof usePetController>;
  readonly snapshot: PetSnapshot;
  readonly view: PetView;
}) {
  if (pet.placement.minimized) return null;
  const layout = computeSurfaceState(pet, snapshot);
  if (pet.open) return <ExpandedBubble pet={pet} snapshot={snapshot} view={view} layout={layout} />;
  if (!pet.peekMood) return null;
  return (
    <PetPeekToast view={view} bubbleBelow={layout.bubbleBelow} bubbleAlignLeft={layout.alignLeft}
      onExpand={() => { pet.setPeekMood(null); pet.setOpen(true); }}
      onDismiss={() => pet.setPeekMood(null)} />
  );
}

function usePreloadDoroStrips(): void {
  useEffect(() => {
    for (const src of Object.values(DORO_STRIP)) new Image().src = src;
  }, []);
}

function buildPetRootClass(pet: ReturnType<typeof usePetController>): string {
  return [
    'pet-root', pet.drag.dragging && 'is-dragging', pet.placement.minimized && 'is-minimized',
    pet.isCompact && 'is-compact', pet.patAnimating && 'is-patted'
  ].filter(Boolean).join(' ');
}

/**
 * 界面右下角的桌面伙伴「doro」：实时映射运行状态与跨会话审批，支持摸摸头、主动轻提示、贴角和快捷操作。
 *
 * @example
 * <PetCompanion />
 */
export function PetCompanion() {
  usePreloadDoroStrips();
  const snapshot = usePetRuntimeSnapshot();
  const inspectorOpen = useStore((state) => Boolean(state.ui.inspectorOpen && !state.ui.ideMode));
  const modalOpen = useStore(selectHasModalOpen);
  const sidebarOpen = useStore((state) => Boolean(state.ui.sidebarOpen));
  const rootRef = useRef<HTMLDivElement>(null);
  const pet = usePetController(rootRef, snapshot, petMoodOf(snapshot), sidebarOpen);
  if (inspectorOpen || modalOpen || pet.cramped) return null;
  const view = petViewOf(snapshot, pet.variant);
  return (
    <div ref={rootRef} className={buildPetRootClass(pet)} data-mood={view.mood}
      style={{ left: pet.placement.x, top: pet.placement.y, width: pet.activeSize.width }}>
      <PetActivePopover pet={pet} snapshot={snapshot} view={view} />
      <PetStageButton pet={pet} view={view} />
    </div>
  );
}
