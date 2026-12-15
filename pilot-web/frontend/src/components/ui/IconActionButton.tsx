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
  /** Replaces the icon with a subtle inline spinner and marks `aria-busy="true"`. */
  loading?: boolean;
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
  loading = false,
  active,
  title,
  icon,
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
    loading ? 'is-loading' : '',
    className ?? ''
  ].filter(Boolean).join(' ');

  const extra = {
    ...rest,
    ...(title !== undefined ? { title } : null),
    ...(loading ? { 'aria-busy': true } : null),
    ...(active !== undefined && rest['aria-pressed'] === undefined ? { 'aria-pressed': active } : null)
  } as Omit<IconButtonProps, 'variant' | 'size' | 'isDisabled' | 'className' | 'icon'>;

  const resolvedIcon = loading
    ? <span className="pilot-btn__spinner" aria-hidden="true" />
    : icon;

  return (
    <IconButton
      {...extra}
      icon={resolvedIcon}
      variant={ASTRYX_VARIANT[variant]}
      size={resolvedSize}
      isDisabled={Boolean(disabled || isDisabled || loading)}
      className={classes}
    />
  );
}
