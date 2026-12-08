import { IconButton, type IconButtonProps } from '@astryxdesign/core/IconButton';
import type { ActionButtonVariant } from './ActionButton.js';

export type IconActionButtonSize = 'xs' | 'sm' | 'md';

export interface IconActionButtonProps
  extends Omit<IconButtonProps, 'variant' | 'size' | 'isDisabled'> {
  variant?: ActionButtonVariant;
  size?: IconActionButtonSize;
  /** Ergonomic alias for Astryx `isDisabled`. */
  disabled?: boolean;
  isDisabled?: boolean;
  /** Marks toggle icon buttons in an active state. */
  active?: boolean;
  /** Native HTML title attribute (does not mount an Astryx popover layer). */
  title?: string;
}

const ASTRYX_VARIANT: Record<ActionButtonVariant, IconButtonProps['variant']> = {
  primary: 'primary',
  secondary: 'secondary',
  ghost: 'ghost',
  subtle: 'ghost',
  danger: 'destructive'
};

export function IconActionButton({
  variant = 'ghost',
  size = 'sm',
  disabled,
  isDisabled,
  active,
  title,
  className,
  ...rest
}: IconActionButtonProps) {
  const resolvedSize: IconButtonProps['size'] = size === 'xs' ? 'sm' : size;
  const classes = [
    'pilot-btn',
    'pilot-icon-btn',
    `pilot-btn--${variant}`,
    `pilot-btn--${size}`,
    active ? 'is-active' : '',
    className ?? ''
  ].filter(Boolean).join(' ');

  const extra = {
    ...rest,
    ...(title !== undefined ? { title } : null),
    ...(active !== undefined && rest['aria-pressed'] === undefined ? { 'aria-pressed': active } : null)
  } as Omit<IconButtonProps, 'variant' | 'size' | 'isDisabled' | 'className'>;

  return (
    <IconButton
      {...extra}
      variant={ASTRYX_VARIANT[variant]}
      size={resolvedSize}
      isDisabled={Boolean(disabled || isDisabled)}
      className={classes}
    />
  );
}
