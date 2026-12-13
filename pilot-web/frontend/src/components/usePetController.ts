// 已遵守 Clean Code 规范版本：v1.0
import {
  useCallback, useEffect, useRef, useState,
  type PointerEvent as ReactPointerEvent, type RefObject
} from 'react';
import { safeLocalStorage } from '../lib/safe-storage.js';
import {
  PET_PREFS_EVENT, PET_RESET_EVENT, clampPetPosition, defaultPetPosition,
  notifyPetPreferencesChanged, petAvailableGutter, petPatLine, readPetPlacement,
  readPetPreferences, shouldAutoPeek, writePetPlacement, writePetPreferences,
  type PetMood, type PetPlacement, type PetPreferences, type PetSnapshot
} from '../lib/pet-companion.js';
import { PET_COMPACT_SIZE, PET_NORMAL_SIZE, viewportSize } from './usePetRuntime.js';

function useAutoTimeout(active: boolean, delayMs: number, onExpire: () => void): void {
  useEffect(() => {
    if (!active) return;
    const timer = window.setTimeout(onExpire, delayMs);
    return () => window.clearTimeout(timer);
  }, [active, delayMs, onExpire]);
}

function usePetResizeSync(
  setViewport: (next: { width: number; height: number }) => void,
  setPlacement: (updater: PetPlacement | ((prev: PetPlacement) => PetPlacement)) => void
): void {
  useEffect(() => {
    const onResize = () => {
      const next = viewportSize();
      setViewport(next);
      setPlacement((prev) => ({ ...prev, ...clampPetPosition(prev, next, PET_NORMAL_SIZE) }));
    };
    window.addEventListener('resize', onResize);
    return () => window.removeEventListener('resize', onResize);
  }, [setViewport, setPlacement]);
}

function usePetPrefsSync(setPrefs: (next: PetPreferences) => void): void {
  useEffect(() => {
    const onPrefs = (event: Event) => {
      const detail = (event as CustomEvent<PetPreferences>).detail;
      if (detail) setPrefs(detail);
    };
    window.addEventListener(PET_PREFS_EVENT, onPrefs);
    return () => window.removeEventListener(PET_PREFS_EVENT, onPrefs);
  }, [setPrefs]);
}

function usePetResetSync(
  setPlacement: (next: PetPlacement) => void,
  persistPlacement: (next: PetPlacement) => void
): void {
  useEffect(() => {
    const onReset = () => {
      const next = { ...defaultPetPosition(viewportSize()), minimized: false };
      setPlacement(next);
      persistPlacement(next);
    };
    window.addEventListener(PET_RESET_EVENT, onReset);
    return () => window.removeEventListener(PET_RESET_EVENT, onReset);
  }, [setPlacement, persistPlacement]);
}

function usePetOutsideDismiss(active: boolean, rootRef: RefObject<HTMLDivElement | null>, onClose: () => void): void {
  useEffect(() => {
    if (!active) return;
    const onPointerOutside = (event: PointerEvent) => {
      if (!rootRef.current?.contains(event.target as Node)) onClose();
    };
    const onKeyDown = (event: KeyboardEvent) => { if (event.key === 'Escape') onClose(); };
    document.addEventListener('pointerdown', onPointerOutside);
    document.addEventListener('keydown', onKeyDown);
    return () => {
      document.removeEventListener('pointerdown', onPointerOutside);
      document.removeEventListener('keydown', onKeyDown);
    };
  }, [active, rootRef, onClose]);
}

function usePetPeekState(open: boolean, mood: PetMood, autoPeek: boolean) {
  const [peekMood, setPeekMood] = useState<PetMood | null>(null);
  const prevMoodRef = useRef<PetMood | null>(null);
  useEffect(() => {
    const prevMood = prevMoodRef.current;
    prevMoodRef.current = mood;
    if (open) return;
    if (peekMood === 'waiting' && mood !== 'waiting') setPeekMood(null);
    if (autoPeek && shouldAutoPeek(prevMood, mood)) setPeekMood(mood);
  }, [mood, open, autoPeek, peekMood]);
  const clearPeek = useCallback(() => setPeekMood(null), []);
  useAutoTimeout(peekMood === 'done' || peekMood === 'error', 4500, clearPeek);
  return { peekMood, setPeekMood };
}

type DragTracker = { pointerId: number; offsetX: number; offsetY: number; moved: boolean };

function startDragTracker(
  event: ReactPointerEvent<HTMLDivElement>,
  dragRef: RefObject<DragTracker | null>,
  setDragging: (val: boolean) => void
): void {
  if (event.button !== 0) return;
  const rect = event.currentTarget.getBoundingClientRect();
  dragRef.current = {
    pointerId: event.pointerId, offsetX: event.clientX - rect.left,
    offsetY: event.clientY - rect.top, moved: false
  };
  if (!event.currentTarget.hasPointerCapture(event.pointerId)) {
    event.currentTarget.setPointerCapture(event.pointerId);
  }
  setDragging(true);
}

function moveDragTracker(
  event: ReactPointerEvent<HTMLDivElement>,
  dragRef: RefObject<DragTracker | null>,
  placement: PetPlacement,
  activeSize: { width: number; height: number }
) {
  const drag = dragRef.current;
  if (!drag || drag.pointerId !== event.pointerId) return null;
  const raw = { x: event.clientX - drag.offsetX, y: event.clientY - drag.offsetY };
  const next = clampPetPosition(raw, viewportSize(), activeSize);
  if (Math.abs(next.x - placement.x) > 2 || Math.abs(next.y - placement.y) > 2) drag.moved = true;
  return next;
}

function finishDragTracker(
  event: ReactPointerEvent<HTMLDivElement>,
  dragRef: RefObject<DragTracker | null>,
  setDragging: (val: boolean) => void
): boolean | null {
  const drag = dragRef.current;
  if (!drag) return null;
  dragRef.current = null;
  setDragging(false);
  if (event.currentTarget.hasPointerCapture(drag.pointerId)) {
    event.currentTarget.releasePointerCapture(drag.pointerId);
  }
  return drag.moved;
}

interface PetDragOptions {
  readonly placement: PetPlacement;
  readonly activeSize: { width: number; height: number };
  readonly setPlacement: (updater: PetPlacement | ((prev: PetPlacement) => PetPlacement)) => void;
  readonly onDropActivate: (next: PetPlacement, moved: boolean) => void;
}

function usePetDrag(opts: PetDragOptions) {
  const { placement, activeSize, setPlacement, onDropActivate } = opts;
  const [dragging, setDragging] = useState(false);
  const dragRef = useRef<DragTracker | null>(null);
  return {
    dragging,
    onPointerDown: (ev: ReactPointerEvent<HTMLDivElement>) => startDragTracker(ev, dragRef, setDragging),
    onPointerMove: (ev: ReactPointerEvent<HTMLDivElement>) => {
      const next = moveDragTracker(ev, dragRef, placement, activeSize);
      if (next) setPlacement((prev) => ({ ...prev, ...next }));
    },
    onPointerUp: (ev: ReactPointerEvent<HTMLDivElement>) => {
      const moved = finishDragTracker(ev, dragRef, setDragging);
      if (moved !== null) onDropActivate(placement, moved);
    }
  };
}

function usePetTickers(open: boolean, running: boolean, runStartedAt: number, peekMood: PetMood | null) {
  const [variant, setVariant] = useState(0);
  const [nowMs, setNowMs] = useState(() => Date.now());
  useEffect(() => {
    if (!open) return;
    const timer = window.setInterval(() => setVariant((val) => val + 1), 9000);
    return () => window.clearInterval(timer);
  }, [open]);
  useEffect(() => {
    if (!running || !runStartedAt || (!open && !peekMood)) return;
    setNowMs(Date.now());
    const timer = window.setInterval(() => setNowMs(Date.now()), 1000);
    return () => window.clearInterval(timer);
  }, [running, runStartedAt, open, peekMood]);
  return { variant, nowMs };
}

function usePatInteraction(prefs: PetPreferences, setPrefs: (next: PetPreferences) => void) {
  const [patReplyLine, setPatReplyLine] = useState('');
  const [patAnimating, setPatAnimating] = useState(false);
  useAutoTimeout(patAnimating, 900, useCallback(() => setPatAnimating(false), []));
  useAutoTimeout(Boolean(patReplyLine), 3200, useCallback(() => setPatReplyLine(''), []));
  const handlePat = () => {
    const nextPrefs = { ...prefs, patCount: prefs.patCount + 1 };
    setPrefs(nextPrefs);
    writePetPreferences(nextPrefs, safeLocalStorage());
    notifyPetPreferencesChanged(nextPrefs);
    setPatReplyLine(petPatLine(nextPrefs.patCount));
    setPatAnimating(true);
  };
  return { patReplyLine, patAnimating, handlePat };
}

function usePetActivation(opts: {
  readonly placement: PetPlacement;
  readonly setPlacement: (next: PetPlacement) => void;
  readonly persistPlacement: (next: PetPlacement) => void;
  readonly setOpen: (val: boolean | ((prev: boolean) => boolean)) => void;
  readonly setPeekMood: (mood: PetMood | null) => void;
}) {
  const { placement, setPlacement, persistPlacement, setOpen, setPeekMood } = opts;
  return useCallback(() => {
    setPeekMood(null);
    if (placement.minimized) {
      const next = { ...placement, minimized: false };
      setPlacement(next);
      persistPlacement(next);
      setOpen(true);
      return;
    }
    setOpen((val) => !val);
  }, [placement, persistPlacement, setPlacement, setOpen, setPeekMood]);
}

function resolvePetLayoutMetrics(viewportWidth: number, prefs: PetPreferences, sidebarOpen: boolean) {
  const gutter = petAvailableGutter(viewportWidth, sidebarOpen);
  const isCompact = prefs.size === 'compact' || (gutter >= 76 && gutter < 104);
  const cramped = gutter < 76;
  const activeSize = isCompact ? PET_COMPACT_SIZE : PET_NORMAL_SIZE;
  return { isCompact, cramped, activeSize };
}

function usePetLifecycleSync(opts: {
  readonly setViewport: (next: { width: number; height: number }) => void;
  readonly setPlacement: (updater: PetPlacement | ((prev: PetPlacement) => PetPlacement)) => void;
  readonly setPrefs: (next: PetPreferences) => void;
  readonly persistPlacement: (next: PetPlacement) => void;
  readonly outsideActive: boolean;
  readonly rootRef: RefObject<HTMLDivElement | null>;
  readonly onClose: () => void;
}): void {
  usePetResizeSync(opts.setViewport, opts.setPlacement);
  usePetPrefsSync(opts.setPrefs);
  usePetResetSync(opts.setPlacement, opts.persistPlacement);
  usePetOutsideDismiss(opts.outsideActive, opts.rootRef, opts.onClose);
}

function usePetLocalState(sidebarOpen: boolean) {
  const [viewport, setViewport] = useState(viewportSize);
  const [placement, setPlacement] = useState<PetPlacement>(() => readPetPlacement(viewportSize(), safeLocalStorage()));
  const [prefs, setPrefs] = useState<PetPreferences>(() => readPetPreferences(safeLocalStorage()));
  const [open, setOpen] = useState(false);
  const metrics = resolvePetLayoutMetrics(viewport.width, prefs, sidebarOpen);
  const persistPlacement = useCallback((next: PetPlacement) => writePetPlacement(next, safeLocalStorage()), []);
  return { viewport, setViewport, placement, setPlacement, prefs, setPrefs, open, setOpen, metrics, persistPlacement };
}

/**
 * 整合 Doro 桌宠的拖拽停靠、展开气泡、主动冒泡、摸摸头互动与跨标签偏好同步。
 *
 * @example
 * const pet = usePetController(rootRef, snapshot, mood, sidebarOpen);
 */
export function usePetController(
  rootRef: RefObject<HTMLDivElement | null>,
  snapshot: PetSnapshot,
  mood: PetMood,
  sidebarOpen: boolean
) {
  const local = usePetLocalState(sidebarOpen);
  const { setOpen, setPlacement, persistPlacement, placement, metrics } = local;
  const onClose = useCallback(() => setOpen(false), [setOpen]);
  usePetLifecycleSync({ ...local, outsideActive: local.open && !placement.minimized, rootRef, onClose });
  const peek = usePetPeekState(local.open, mood, local.prefs.autoPeek);
  const tickers = usePetTickers(local.open, snapshot.running, snapshot.runStartedAt || 0, peek.peekMood);
  const pat = usePatInteraction(local.prefs, local.setPrefs);
  const activatePet = usePetActivation({ ...local, setPeekMood: peek.setPeekMood });
  const onDropActivate = (next: PetPlacement, moved: boolean) => { persistPlacement(next); if (!moved) activatePet(); };
  const drag = usePetDrag({ placement, activeSize: metrics.activeSize, setPlacement, onDropActivate });
  return { ...local, ...local.metrics, ...peek, ...tickers, ...pat, activatePet, drag };
}
