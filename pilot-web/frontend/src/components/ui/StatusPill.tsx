import type { HTMLAttributes, ReactNode, Ref } from 'react';

export type StatusPillTone = 'neutral' | 'ok' | 'warn' | 'danger' | 'info';
export type StatusPillSize = 'sm' | 'md';

export interface StatusPillProps extends Omit<HTMLAttributes<HTMLSpanElement>, 'children'> {
  ref?: Ref<HTMLSpanElement>;
  tone?: StatusPillTone;
  size?: StatusPillSize;
  /** Renders a restrained 6px indicator dot before the label. */
  dot?: boolean;
  /** Pulses the indicator dot when active (disabled under prefers-reduced-motion). */
  pulse?: boolean;
  /** Uses IBM Plex Mono + tabular-nums for numeric statuses / exit codes. */
  mono?: boolean;
  children: ReactNode;
}

export function StatusPill({
  ref,
  tone = 'neutral',
  size = 'sm',
  dot = false,
  pulse = false,
  mono = false,
  className,
  children,
  ...rest
}: StatusPillProps) {
  const classes = [
    'pilot-status-pill',
    `pilot-status-pill--${size}`,
    mono ? 'pilot-status-pill--mono' : '',
    className ?? ''
  ].filter(Boolean).join(' ');

  return (
    <span ref={ref} data-tone={tone} className={classes} {...rest}>
      {(dot || pulse) && <span className={`pilot-status-pill__dot${pulse ? ' is-pulsing' : ''}`} aria-hidden="true" />}
      <span className="pilot-status-pill__label">{children}</span>
    </span>
  );
}
