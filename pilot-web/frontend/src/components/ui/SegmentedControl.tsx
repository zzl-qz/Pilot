import { useRef, type KeyboardEvent, type ReactNode } from 'react';
import { ActionButton } from './ActionButton.js';

export type SegmentedControlSize = 'xs' | 'sm' | 'md';

export interface SegmentedOption<T extends string = string> {
  value: T;
  label: string;
  icon?: ReactNode;
  count?: number;
  title?: string;
  disabled?: boolean;
  id?: string;
}

export interface SegmentedControlProps<T extends string = string> {
  value: T;
  options: readonly SegmentedOption<T>[];
  onChange: (value: T) => void;
  ariaLabel: string;
  size?: SegmentedControlSize;
  fullWidth?: boolean;
  className?: string;
  id?: string;
}

/**
 * 统一分段切换控件：
 * 支持键盘左右方向键 / Home / End 切换、计数徽标（tabular-nums）与克制选中高亮。
 */
export function SegmentedControl<T extends string = string>({
  value,
  options,
  onChange,
  ariaLabel,
  size = 'sm',
  fullWidth = false,
  className,
  id
}: SegmentedControlProps<T>) {
  const groupRef = useRef<HTMLDivElement>(null);

  const handleKeyDown = (event: KeyboardEvent<HTMLDivElement>) => {
    if (event.nativeEvent.isComposing || event.keyCode === 229) return;
    const enabled = options.filter((opt) => !opt.disabled);
    if (enabled.length < 2) return;
    const currentIndex = enabled.findIndex((opt) => opt.value === value);
    let nextIndex = -1;
    if (event.key === 'ArrowRight' || event.key === 'ArrowDown') {
      nextIndex = currentIndex < 0 ? 0 : (currentIndex + 1) % enabled.length;
    } else if (event.key === 'ArrowLeft' || event.key === 'ArrowUp') {
      nextIndex = currentIndex < 0 ? enabled.length - 1 : (currentIndex - 1 + enabled.length) % enabled.length;
    } else if (event.key === 'Home') {
      nextIndex = 0;
    } else if (event.key === 'End') {
      nextIndex = enabled.length - 1;
    } else {
      return;
    }
    event.preventDefault();
    const target = enabled[nextIndex];
    if (!target) return;
    onChange(target.value);
    const buttons = groupRef.current?.querySelectorAll<HTMLElement>('[data-segment-value]');
    buttons?.forEach((el) => {
      if (el.getAttribute('data-segment-value') === target.value) {
        el.focus({ preventScroll: true });
      }
    });
  };

  const classes = [
    'pilot-segmented',
    `pilot-segmented--${size}`,
    fullWidth ? 'pilot-segmented--full' : '',
    className ?? ''
  ].filter(Boolean).join(' ');

  return (
    <div
      ref={groupRef}
      id={id}
      className={classes}
      role="group"
      aria-label={ariaLabel}
      onKeyDown={handleKeyDown}
    >
      {options.map((opt) => {
        const selected = opt.value === value;
        const countText = opt.count !== undefined && opt.count > 0
          ? (opt.count > 99 ? '99+' : String(opt.count))
          : null;
        return (
          <ActionButton
            key={opt.value}
            id={opt.id}
            variant="ghost"
            size={size}
            active={selected}
            disabled={opt.disabled}
            icon={opt.icon}
            title={opt.title}
            label={countText ? `${opt.label} ${countText}` : opt.label}
            className={`pilot-segmented__item${selected ? ' is-selected' : ''}`}
            data-segment-value={opt.value}
            endContent={countText ? <span className="pilot-segmented__count tabular-nums">{countText}</span> : undefined}
            onClick={() => { if (!opt.disabled && !selected) onChange(opt.value); }}
          >
            {opt.label}
          </ActionButton>
        );
      })}
    </div>
  );
}
