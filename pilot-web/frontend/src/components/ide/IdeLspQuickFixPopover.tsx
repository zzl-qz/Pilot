import { useEffect, useRef, useState } from 'react';
import { formatShortcutSpec } from '../../lib/ide/ide-keymap.js';
import { isImeComposing } from '../../lib/ime-guard.js';
import { Icon } from '../Icon.js';
import { ActionButton } from '../ui/index.js';
import { IdeIcon } from './IdeIcons.js';
import type { LspCodeActionItem, LspQuickFixPayload } from './ide-lsp-extensions.js';

interface IdeLspQuickFixPopoverProps {
  payload: LspQuickFixPayload | null;
  onApply: (action: LspCodeActionItem) => void;
  onAskPilot?: () => void;
  onClose: () => void;
}

/** 跨平台快速修复 / 自动导包浮层（⌘./Ctrl+. 与 ⌥Enter/Alt+Enter + 全键盘 ↑↓Enter/Esc 导航）。 */
export function IdeLspQuickFixPopover({ payload, onApply, onAskPilot, onClose }: IdeLspQuickFixPopoverProps) {
  const popRef = useRef<HTMLDivElement | null>(null);
  const [activeIndex, setActiveIndex] = useState(0);

  const actionCount = payload?.actions.length ?? 0;
  const totalItems = actionCount + (onAskPilot ? 1 : 0);

  useEffect(() => {
    if (!payload) return;
    setActiveIndex(0);
    const raf = typeof requestAnimationFrame === 'function'
      ? requestAnimationFrame(() => popRef.current?.focus())
      : 0;
    return () => { if (raf && typeof cancelAnimationFrame === 'function') cancelAnimationFrame(raf); };
  }, [payload]);

  useEffect(() => {
    if (!payload || typeof document === 'undefined') return;
    const onPointerDown = (event: PointerEvent) => {
      if (popRef.current && !popRef.current.contains(event.target as Node)) onClose();
    };
    const onKeyDown = (event: KeyboardEvent) => {
      if (isImeComposing(event)) return;
      if (event.key === 'Escape') {
        event.preventDefault();
        onClose();
        return;
      }
      if (totalItems <= 0) return;
      if (event.key === 'ArrowDown') {
        event.preventDefault();
        setActiveIndex((prev) => (prev + 1) % totalItems);
      } else if (event.key === 'ArrowUp') {
        event.preventDefault();
        setActiveIndex((prev) => (prev - 1 + totalItems) % totalItems);
      } else if (event.key === 'Home') {
        event.preventDefault();
        setActiveIndex(0);
      } else if (event.key === 'End') {
        event.preventDefault();
        setActiveIndex(totalItems - 1);
      } else if (event.key === 'Enter') {
        event.preventDefault();
        const clamped = Math.min(activeIndex, totalItems - 1);
        if (clamped < actionCount) onApply(payload.actions[clamped]);
        else onAskPilot?.();
      }
    };
    document.addEventListener('pointerdown', onPointerDown);
    document.addEventListener('keydown', onKeyDown);
    return () => {
      document.removeEventListener('pointerdown', onPointerDown);
      document.removeEventListener('keydown', onKeyDown);
    };
  }, [payload, onClose, onApply, onAskPilot, actionCount, totalItems, activeIndex]);

  if (!payload) return null;

  const shortcutTitle = `${formatShortcutSpec('Mod+.')} / ${formatShortcutSpec('Alt+Enter')}`;
  const safeIndex = totalItems > 0 ? Math.min(activeIndex, totalItems - 1) : -1;

  return (
    <div
      ref={popRef}
      tabIndex={-1}
      className="ide-lsp-quickfix-popover"
      role="menu"
      aria-label={`第 ${payload.line} 行快速修复`}
      data-workbench-menu-open="true"
      style={{ top: `${payload.anchor.top}px`, left: `${payload.anchor.left}px` }}
    >
      <div className="ide-lsp-qf-head">
        <span>{shortcutTitle} 快速修复 · L{payload.line}</span>
      </div>
      {payload.actions.length === 0 ? (
        <div className="ide-lsp-qf-empty">当前位置未返回 LSP 自动修复建议</div>
      ) : payload.actions.map((action, idx) => {
        const isActive = idx === safeIndex;
        return (
          <ActionButton
            key={`${action.title}-${idx}`}
            role="menuitem"
            size="xs"
            variant="ghost"
            className={`ide-ctx-item${isActive ? ' is-active' : ''}`}
            data-selected={isActive ? 'true' : undefined}
            onMouseEnter={() => setActiveIndex(idx)}
            onClick={() => onApply(action)}
          >
            <span className="ide-ctx-label">
              <Icon name="check" />
              <span>{action.title}</span>
            </span>
          </ActionButton>
        );
      })}
      {onAskPilot && (
        <div className="ide-lsp-qf-foot">
          <ActionButton
            role="menuitem"
            size="xs"
            variant="ghost"
            className={`ide-ctx-item${safeIndex === actionCount ? ' is-active' : ''}`}
            data-selected={safeIndex === actionCount ? 'true' : undefined}
            onMouseEnter={() => setActiveIndex(actionCount)}
            onClick={onAskPilot}
          >
            <span className="ide-ctx-label">
              <IdeIcon name="sparkle" colored />
              <span>让 Pilot 修复此处问题…</span>
            </span>
          </ActionButton>
        </div>
      )}
    </div>
  );
}
