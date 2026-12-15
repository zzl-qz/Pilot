import { useCallback, useEffect, useRef, useState } from 'react';
import { writeClipboard } from '../../lib/clipboard.js';
import { Icon } from '../Icon.jsx';
import { ActionButton, type ActionButtonSize, type ActionButtonVariant } from './ActionButton.js';
import { IconActionButton, type IconActionButtonSize } from './IconActionButton.js';

export interface CopyButtonProps {
  /** Text to copy, or lazy resolver invoked on click. */
  value: string | (() => string | Promise<string>);
  /** Default label (used as aria-label / tooltip, and visible text when `iconOnly` is false). */
  label?: string;
  /** Confirmation label shown for `resetMs` after copying succeeds. */
  copiedLabel?: string;
  /** Tooltip title when idle; defaults to `label`. */
  title?: string;
  variant?: ActionButtonVariant;
  size?: ActionButtonSize;
  /** Renders an `IconActionButton` when true, or labeled `ActionButton` when false. */
  iconOnly?: boolean;
  disabled?: boolean;
  /** Duration in ms to show the checkmark confirmation state. */
  resetMs?: number;
  className?: string;
  id?: string;
  onCopied?: (text: string) => void;
  onFailed?: (text: string) => void;
}

const DEFAULT_RESET_MS = 1500;

/**
 * 跨平台剪贴板复制按钮：
 * - 点击后就地切换为对勾微动效并在 `resetMs` 后自动复原；
 * - 剪贴板不可用时通过 `onFailed` 反馈，绝不静默失败。
 */
export function CopyButton({
  value,
  label = '复制',
  copiedLabel = '已复制',
  title,
  variant = 'ghost',
  size = 'sm',
  iconOnly = false,
  disabled = false,
  resetMs = DEFAULT_RESET_MS,
  className,
  id,
  onCopied,
  onFailed
}: CopyButtonProps) {
  const [copied, setCopied] = useState(false);
  const [copying, setCopying] = useState(false);
  const timerRef = useRef<ReturnType<typeof setTimeout> | undefined>(undefined);
  const aliveRef = useRef(true);

  useEffect(() => {
    aliveRef.current = true;
    return () => {
      aliveRef.current = false;
      clearTimeout(timerRef.current);
    };
  }, []);

  const handleCopy = useCallback(async () => {
    if (disabled || copying) return;
    setCopying(true);
    let resolved = '';
    try {
      resolved = typeof value === 'function' ? await value() : value;
      const ok = await writeClipboard(resolved);
      if (!aliveRef.current) return;
      if (!ok) {
        onFailed?.(resolved);
        return;
      }
      setCopied(true);
      clearTimeout(timerRef.current);
      timerRef.current = setTimeout(() => {
        if (aliveRef.current) setCopied(false);
      }, resetMs);
      onCopied?.(resolved);
    } catch {
      if (aliveRef.current) onFailed?.(resolved);
    } finally {
      if (aliveRef.current) setCopying(false);
    }
  }, [copying, disabled, onCopied, onFailed, resetMs, value]);

  const currentLabel = copied ? copiedLabel : label;
  const classes = [
    'pilot-copy-btn',
    copied ? 'is-copied' : '',
    className ?? ''
  ].filter(Boolean).join(' ');

  const icon = <Icon name={copied ? 'check' : 'copy'} className={copied ? 'pilot-copy-btn__check' : undefined} />;

  if (iconOnly) {
    const iconSize: IconActionButtonSize = size === 'lg' ? 'md' : size;
    return (
      <IconActionButton
        id={id}
        className={classes}
        variant={variant}
        size={iconSize}
        label={currentLabel}
        title={copied ? copiedLabel : (title ?? label)}
        disabled={disabled}
        loading={copying}
        icon={icon}
        data-copied={copied ? 'true' : undefined}
        onClick={() => { void handleCopy(); }}
      />
    );
  }

  return (
    <ActionButton
      id={id}
      className={classes}
      variant={variant}
      size={size}
      label={currentLabel}
      title={copied ? copiedLabel : (title ?? label)}
      disabled={disabled}
      loading={copying}
      icon={icon}
      data-copied={copied ? 'true' : undefined}
      onClick={() => { void handleCopy(); }}
    >
      {currentLabel}
    </ActionButton>
  );
}
