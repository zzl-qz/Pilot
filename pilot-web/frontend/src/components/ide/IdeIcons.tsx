type IdeIconName =
  | 'play'
  | 'bug'
  | 'stop'
  | 'restart'
  | 'attach'
  | 'pause'
  | 'resume'
  | 'step-over'
  | 'step-into'
  | 'step-out'
  | 'sparkle'
  | 'terminal'
  | 'alert'
  | 'stack'
  | 'panel-left'
  | 'panel-bottom'
  | 'panel-right'
  | 'keyboard';

const IDE_ICON_PATHS: Record<IdeIconName, string> = {
  play: 'M4.5 3.2 12.8 8 4.5 12.8Z',
  bug: 'M8 4a2.2 2.2 0 0 1 2.2 2.2V10a2.2 2.2 0 0 1-4.4 0V6.2A2.2 2.2 0 0 1 8 4ZM6.4 4.2 5.2 2.4 M9.6 4.2 10.8 2.4 M3 7.5h2.6 M10.4 7.5H13 M3.3 10.6 5.6 9.8 M12.7 10.6 10.4 9.8 M5.8 6.8h4.4',
  stop: 'M4 4h8v8H4Z',
  restart: 'M12.6 8a4.6 4.6 0 1 1-1.2-3.1 M12.6 2.8v2.6H10',
  attach: 'M6 10 10 6 M4.6 7.4l2.8-2.8a2.2 2.2 0 0 1 3.1 3.1l-.8.8 M11.4 8.6l-2.8 2.8a2.2 2.2 0 0 1-3.1-3.1l.8-.8',
  pause: 'M5 3.5v9 M11 3.5v9',
  resume: 'M4 3.2v9.6 M7.2 3.2 13.2 8 7.2 12.8Z',
  'step-over': 'M3 10.5a5 5 0 0 1 9.5-1.5 M10.3 9h2.5V6.5 M8 12.5a1 1 0 1 0 0 .01',
  'step-into': 'M8 2.5v7.8 M5.2 7.8 8 10.6l2.8-2.8 M4 13.2h8',
  'step-out': 'M8 10.8V3 M5.2 5.6 8 2.8l2.8 2.8 M4 13.2h8',
  sparkle: 'M8 1.8 9.4 6 13.6 7.4 9.4 8.8 8 13 6.6 8.8 2.4 7.4 6.6 6Z',
  terminal: 'M2.5 3.5h11v9h-11Z M5 6.4 7.1 8 5 9.6 M8.2 9.6h2.8',
  alert: 'M8 2.4 13.8 12.8H2.2Z M8 6.4v3 M8 11.1h.01',
  stack: 'M3 4.5h10 M3 8h8.5 M3 11.5h6.5',
  'panel-left': 'M2.2 3h11.6v10H2.2Z M6 3v10',
  'panel-bottom': 'M2.2 3h11.6v10H2.2Z M2.2 9.2h11.6',
  'panel-right': 'M2.2 3h11.6v10H2.2Z M10 3v10',
  keyboard: 'M2 4h12v8H2Z M4.5 6.5h1 M7.5 6.5h1 M10.5 6.5h1 M5 9.5h6'
};

export function IdeIcon({ name, className = '' }: { name: IdeIconName; className?: string }) {
  const filled = name === 'play' || name === 'stop';
  return (
    <svg
      className={`ui-icon ide-icon ${className}`.trim()}
      viewBox="0 0 16 16"
      fill={filled ? 'currentColor' : 'none'}
      stroke="currentColor"
      strokeWidth={filled ? '1' : '1.45'}
      strokeLinecap="round"
      strokeLinejoin="round"
      aria-hidden="true"
    >
      <path d={IDE_ICON_PATHS[name]} />
    </svg>
  );
}
