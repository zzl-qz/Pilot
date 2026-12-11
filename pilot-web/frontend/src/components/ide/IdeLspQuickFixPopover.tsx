import { useEffect, useRef } from 'react';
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

/** JetBrains IDEA Alt+Enter 快速修复 / 自动导包浮层（LSP CodeAction + 一键交给 Pilot 修复）。 */
export function IdeLspQuickFixPopover({ payload, onApply, onAskPilot, onClose }: IdeLspQuickFixPopoverProps) {
  const popRef = useRef<HTMLDivElement | null>(null);

  useEffect(() => {
    if (!payload || typeof document === 'undefined') return;
    const onPointerDown = (event: PointerEvent) => {
      if (popRef.current && !popRef.current.contains(event.target as Node)) onClose();
    };
    const onKeyDown = (event: KeyboardEvent) => {
      if (event.key === 'Escape') {
        event.preventDefault();
        onClose();
      }
    };
    document.addEventListener('pointerdown', onPointerDown);
    document.addEventListener('keydown', onKeyDown);
    return () => {
      document.removeEventListener('pointerdown', onPointerDown);
      document.removeEventListener('keydown', onKeyDown);
    };
  }, [payload, onClose]);

  if (!payload) return null;

  return (
    <div
      ref={popRef}
      className="ide-lsp-quickfix-popover"
      role="menu"
      aria-label={`第 ${payload.line} 行快速修复`}
      data-workbench-menu-open="true"
      style={{ top: `${payload.anchor.top}px`, left: `${payload.anchor.left}px` }}
    >
      <div className="ide-lsp-qf-head">
        <span>Alt+Enter 快速修复 · L{payload.line}</span>
      </div>
      {payload.actions.length === 0 ? (
        <div className="ide-lsp-qf-empty">当前位置未返回 LSP 自动修复建议</div>
      ) : payload.actions.map((action, idx) => (
        <ActionButton
          key={`${action.title}-${idx}`}
          role="menuitem"
          size="xs"
          variant="ghost"
          className="ide-ctx-item"
          onClick={() => onApply(action)}
        >
          <span className="ide-ctx-label">
            <Icon name="check" />
            <span>{action.title}</span>
          </span>
        </ActionButton>
      ))}
      {onAskPilot && (
        <div className="ide-lsp-qf-foot">
          <ActionButton
            role="menuitem"
            size="xs"
            variant="ghost"
            className="ide-ctx-item"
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
