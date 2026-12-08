import React, { useEffect, useLayoutEffect, useRef } from 'react';
import { Dialog } from '@astryxdesign/core/Dialog';
import { restoreFocus } from '../lib/interaction.js';
import { DialogCloseButton } from './DialogHeader.jsx';
import './modals.css';

interface ModalProps {
  id: string;
  title: React.ReactNode;
  onClose: () => void;
  children: React.ReactNode;
  wide?: boolean;
  width?: number;
  footer?: React.ReactNode;
  dismissible?: boolean;
  initialFocus?: string;
  purpose?: 'info' | 'form';
}

export function Modal({ id, title, onClose, children, wide, width, footer, dismissible = true, initialFocus, purpose = 'info' }: ModalProps) {
  const dialog = useRef<HTMLDialogElement>(null);
  const close = useRef<(() => void) | null>(null);
  close.current = dismissible ? onClose : null;

  useLayoutEffect(() => {
    const previous = document.activeElement;
    return () => {
      // 原入口可能随窗口缩窄或菜单关闭而移除。保留新弹窗或操作已主动设置的焦点。
      requestAnimationFrame(() => {
        const active = document.activeElement;
        const focusLost = !active || active === document.body || !active.isConnected;
        if (focusLost && !document.querySelector('dialog[open], [aria-modal="true"], [data-workbench-menu-open]')) {
          restoreFocus(previous === document.body ? null : previous);
        }
      });
    };
  }, []);

  useEffect(() => {
    const node = dialog.current;
    if (!node) return;
    const target = initialFocus ?? (wide ? '.pilot-dialog-content' : 'input:not([disabled]):not([type=radio]):not([type=checkbox]), textarea:not([disabled])');
    const frame = requestAnimationFrame(() => {
      if (node.contains(document.activeElement) && document.activeElement !== node.querySelector('.dialog-close')) return;
      const focusTarget = node.querySelector<HTMLElement>(target) ?? node.querySelector<HTMLElement>('.pilot-dialog-content');
      focusTarget?.focus({ preventScroll: true });
    });
    return () => cancelAnimationFrame(frame);
  }, [initialFocus, wide]);

  const titleId = `${id}-title`;
  const preferredWidth = width ?? (wide ? 880 : 560);
  const content = <div className={`modal-box pilot-dialog-frame${wide ? ' is-wide' : ''}`}>
    <header className="pilot-dialog-header">
      <h1 id={titleId}>{title}</h1>
      <DialogCloseButton onClose={() => close.current?.()} disabled={!dismissible} />
    </header>
    <div className={wide ? 'pilot-dialog-content is-wide' : 'pilot-dialog-content'} tabIndex={-1}>{children}</div>
    {footer && <footer className="pilot-dialog-footer">{footer}</footer>}
  </div>;

  return <Dialog ref={dialog} id={id} className={`pilot-dialog${purpose === 'form' ? ' modal-form' : ''}`} isOpen aria-labelledby={titleId}
    width={preferredWidth} maxHeight="100dvh" padding={0} purpose={dismissible ? purpose : 'required'}
    onOpenChange={open => { if (!open) close.current?.(); }}
    onKeyDown={event => {
      if (event.key !== 'Escape') return;
      // 原生 cancel 只发给最上层弹窗。拦住冒泡，避免触发工作台的 Esc 停止任务。
      if (event.nativeEvent.isComposing || event.keyCode === 229) event.preventDefault();
      event.stopPropagation();
    }}>{content}</Dialog>;
}
