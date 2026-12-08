import { isValidElement, type ReactNode } from 'react';
import { Button, type ButtonProps } from '@astryxdesign/core/Button';

export type ActionButtonVariant = 'primary' | 'secondary' | 'ghost' | 'subtle' | 'danger';
export type ActionButtonSize = 'xs' | 'sm' | 'md' | 'lg';

export interface ActionButtonProps
  extends Omit<ButtonProps, 'label' | 'variant' | 'size' | 'isDisabled'> {
  /** Accessible label; falls back to `aria-label` or extracted text from children when omitted. */
  label?: string;
  variant?: ActionButtonVariant;
  size?: ActionButtonSize;
  /** Ergonomic alias for Astryx `isDisabled`. */
  disabled?: boolean;
  isDisabled?: boolean;
  /** Marks toggle/filter buttons in an active state. */
  active?: boolean;
  /** Native HTML title attribute (does not mount an Astryx popover layer). */
  title?: string;
  children?: ReactNode;
}

const ASTRYX_VARIANT: Record<ActionButtonVariant, ButtonProps['variant']> = {
  primary: 'primary',
  secondary: 'secondary',
  ghost: 'ghost',
  subtle: 'ghost',
  danger: 'destructive'
};

function extractNodeText(node: ReactNode): string {
  if (typeof node === 'string' || typeof node === 'number') return String(node);
  if (Array.isArray(node)) return node.map(extractNodeText).join('');
  if (isValidElement<{ children?: ReactNode }>(node)) return extractNodeText(node.props.children);
  return '';
}

export function ActionButton({
  label,
  variant = 'secondary',
  size = 'md',
  disabled,
  isDisabled,
  active,
  title,
  className,
  children,
  ...rest
}: ActionButtonProps) {
  const resolvedLabel = label ?? rest['aria-label'] ?? extractNodeText(children).trim();
  const resolvedSize: ButtonProps['size'] = size === 'xs' ? 'sm' : size;
  const classes = [
    'pilot-btn',
    `pilot-btn--${variant}`,
    `pilot-btn--${size}`,
    active ? 'is-active' : '',
    className ?? ''
  ].filter(Boolean).join(' ');

  const extra = {
    ...rest,
    ...(title !== undefined ? { title } : null),
    ...(active !== undefined && rest['aria-pressed'] === undefined ? { 'aria-pressed': active } : null)
  } as Omit<ButtonProps, 'label' | 'variant' | 'size' | 'isDisabled' | 'className' | 'children'>;

  return (
    <Button
      {...extra}
      label={resolvedLabel}
      variant={ASTRYX_VARIANT[variant]}
      size={resolvedSize}
      isDisabled={Boolean(disabled || isDisabled)}
      className={classes}
    >
      {children}
    </Button>
  );
}
