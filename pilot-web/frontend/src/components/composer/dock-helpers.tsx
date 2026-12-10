import type React from 'react';
import { useEffect, useRef, useState } from 'react';
import { formatCountdown } from '../../lib/attention.js';
import { isImeComposing } from '../../lib/ime-guard.js';
import { isModalBlockingShortcuts } from '../../lib/interaction.js';
import { StatusPill } from '../ui/index.js';

export function isTypingElement(target: EventTarget | null): boolean {
  const el = target instanceof HTMLElement ? target : null;
  if (!el) return false;
  if (el.isContentEditable || el.closest('[contenteditable="true"]')) return true;
  return Boolean(el.closest('input, textarea, select'));
}

export function isAltDockShortcut(event: KeyboardEvent): boolean {
  if (isImeComposing(event) || event.getModifierState?.('AltGraph')) return false;
  if (!event.altKey || event.ctrlKey || event.metaKey || event.shiftKey) return false;
  return !isModalBlockingShortcuts() && !isTypingElement(event.target);
}

export function useExpiryTick(hasExpiry: boolean) {
  const [, setTick] = useState(0);
  useEffect(() => {
    if (!hasExpiry) return;
    const timer = setInterval(() => setTick((value) => value + 1), 1000);
    return () => clearInterval(timer);
  }, [hasExpiry]);
}

export function useImeEnterGuard() {
  const composingRef = useRef(false);
  const inputProps = {
    onCompositionStart: () => { composingRef.current = true; },
    onCompositionEnd: () => { composingRef.current = false; },
    onKeyDown: (event: React.KeyboardEvent<HTMLInputElement>) => {
      if ((isImeComposing(event) || composingRef.current) && event.key === 'Enter') {
        event.preventDefault();
      }
    }
  };
  return { composingRef, inputProps };
}

export function DockMetaBadges({
  index,
  total,
  expiresAt,
  now
}: {
  index: number;
  total: number;
  expiresAt?: string | number | null;
  now: number;
}) {
  const countdown = formatCountdown(expiresAt, now);
  return (
    <>
      {total > 1 && (
        <StatusPill tone="neutral" size="sm" mono className="approval-count">
          {index + 1} / {total}
        </StatusPill>
      )}
      {countdown && (
        <StatusPill
          tone={countdown.remainingSeconds <= 60 ? 'warn' : 'neutral'}
          size="sm"
          mono
          className={`approval-countdown${countdown.remainingSeconds <= 60 ? ' is-urgent' : ''}`}
        >
          {countdown.label}
        </StatusPill>
      )}
    </>
  );
}
