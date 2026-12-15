
const paths: Record<string, string> = {
  pin: 'm6 2 6 3-2 3v3l-3-1-3 2-1-3 3-2Z M5 11l-3 3',
  plus: 'M8 3v10 M3 8h10',
  unread: 'M13 7a5 5 0 1 1-4-4 M14 3a1 1 0 1 1-2 0 1 1 0 0 1 2 0',
  home: 'M2 7 8 2l6 5v7H9v-4H7v4H2Z',
  phone: 'M5 1h6a1 1 0 0 1 1 1v12a1 1 0 0 1-1 1H5a1 1 0 0 1-1-1V2a1 1 0 0 1 1-1Z M7 12h2',
  sidebar: 'M2 3h12v10H2Z M6 3v10',
  overview: 'M2 2.5h5v11H2Z M9.5 2.5H14v4H9.5Z M9.5 9H14v4.5H9.5Z',
  terminal: 'M1.5 3h13v10h-13z M4 6l2 2-2 2 M8 10h3',
  inbox: 'M3 3h10l2 7v4H1v-4Z M1 10h4l1 2h4l1-2h4',
  clock: 'M8 4v4l3 2 M14 8A6 6 0 1 1 2 8a6 6 0 0 1 12 0',
  settings: 'M2 4h4m4 0h4 M2 8h7m4 0h1 M2 12h2m4 0h6 M6 2v4 M9 6v4 M4 10v4',
  sun: 'M8 1v1 M8 14v1 M1 8h1 M14 8h1 M3 3l1 1 M12 12l1 1 M13 3l-1 1 M4 12l-1 1 M11 8a3 3 0 1 1-6 0 3 3 0 0 1 6 0',
  moon: 'M13 10A6 6 0 0 1 6 3a6 6 0 1 0 7 7Z',
  copy: 'M6 6h8v8H6Z M10 3V2H2v8h1',
  branch: 'M4 5v6 M12 5v2a4 4 0 0 1-4 4H6 M4 1a2 2 0 1 0 0 4 2 2 0 0 0 0-4 M12 1a2 2 0 1 0 0 4 2 2 0 0 0 0-4 M4 11a2 2 0 1 0 0 4 2 2 0 0 0 0-4',
  mic: 'M6 3a2 2 0 0 1 4 0v5a2 2 0 0 1-4 0Z M3.5 7v1a4.5 4.5 0 0 0 9 0V7 M8 12.5V15 M5.5 15h5',
  steer: 'M3 3v3a3 3 0 0 0 3 3h7 m-3-3 3 3-3 3',
  arrowUp: 'M8 12.5V3.5 M4.5 7 8 3.5 11.5 7',
  takeback: 'M12.5 4.5v3a3 3 0 0 1-3 3H3.5 M6.5 7.5 3.5 10.5l3 3',
  edit: 'm10 2 4 4-8 8H2v-4Z M8 4l4 4',
  trash: 'M2 4h12 M6 4V2h4v2 M4 4l1 10h6l1-10 M7 7v4 M9 7v4',
  more: 'M3 8h.01 M8 8h.01 M13 8h.01',
  chevron: 'm6 3 5 5-5 5',
  chevronDown: 'm4 6 4 4 4-4',
  checkCircle: 'M14 8A6 6 0 1 1 2 8a6 6 0 0 1 12 0 M5.5 8.2 7.2 10 10.7 6.3',
  alertTriangle: 'M8 2.4 14 13H2Z M8 6.2v3.4 M8 11.4h.01',
  alertCircle: 'M14 8A6 6 0 1 1 2 8a6 6 0 0 1 12 0 M8 5v3.6 M8 11h.01',
  folder: 'M2 4h4l2 2h6v7H2Z M2 4V3h4l2 2h6v1',
  folderOpen: 'M2 6V3h4l2 2h6v2 M2 7h13l-2 6H2Z',
  file: 'M4 2h5l3 3v9H4Z M9 2v4h3',
  note: 'M3 2h10v8l-4 4H3Z M13 10H9v4 M5.5 5h5 M5.5 7.5h3',
  code: 'm5 5-3 3 3 3 m6-6 3 3-3 3 M9 3 7 13',
  image: 'M2 2h12v12H2Z m0 9 4-4 3 3 2-2 3 3 M10 5h.01',
  refresh: 'M13 7a5 5 0 1 0 0 3 M13 2v5H8',
  close: 'm4 4 8 8 M12 4l-8 8',
  search: 'M11 11l3 3 M12 7a5 5 0 1 1-10 0 5 5 0 0 1 10 0',
  check: 'm3 8 3 3 7-7',
  palette: 'M14 8a6 6 0 1 0-6 6h1a2 2 0 0 0 0-4h3a2 2 0 0 0 2-2 M5 5h.01 M9 4h.01 M4 8h.01',
  model: 'M5 2h6v3h3v6h-3v3H5v-3H2V5h3Z M6 6h4v4H6Z',
  shield: 'M8 2 3 4v4c0 3 5 6 5 6s5-3 5-6V4Z m-3 6 2 2 3-4',
  skill: 'm8 1 2 5 5 2-5 2-2 5-2-5-5-2 5-2Z',
  agents: 'M5.5 6.5a2 2 0 1 0 0-4 2 2 0 0 0 0 4 M11 7a1.75 1.75 0 1 0 0-3.5 1.75 1.75 0 0 0 0 3.5 M2 13c0-2 1.5-3.2 3.5-3.2S9 11 9 13 M9.5 13c0-1.5 1.1-2.5 2.5-2.5S14.5 11.5 14.5 13',
  chart: 'M2 2v12h12 M5 11V7 M8 11V3 M11 11V5',
  pulse: 'M1 8h3l2-5 4 10 2-5h3',
  info: 'M8 7v5 M8 4h.01 M14 8A6 6 0 1 1 2 8a6 6 0 0 1 12 0',
  bell: 'M4 10.5V7a4 4 0 1 1 8 0v3.5l1.5 2H2.5ZM6.5 13a1.5 1.5 0 0 0 3 0',
  plug: 'M5 1v4 M11 1v4 M3 5h10v2a4 4 0 0 1-4 4H7a4 4 0 0 1-4-4Z M8 11v4',
  bookmark: 'M4 2.5h8v11l-4-2.6-4 2.6Z',
  quote: 'M3 5h10 M3 8h10 M3 11h6',
  globe: 'M14 8A6 6 0 1 1 2 8a6 6 0 0 1 12 0 M2 8h12 M8 2c1.8 1.6 2.7 3.7 2.7 6S9.8 12.4 8 14C6.2 12.4 5.3 10.3 5.3 8S6.2 3.6 8 2Z',
  heart: 'M8 13.5S2.5 9.8 2.5 5.8A3 3 0 0 1 8 4a3 3 0 0 1 5.5 1.8c0 4-5.5 7.7-5.5 7.7Z',
  external: 'M9 2.5h4.5V7 M7 9l6.5-6.5 M12.5 9.5v3a1 1 0 0 1-1 1h-8a1 1 0 0 1-1-1v-8a1 1 0 0 1 1-1h3'
};
export function Icon({ name, className = '' }: { name: string; className?: string }) {
  if (name === 'more') {
    return (
      <svg className={`ui-icon ${className}`} viewBox="0 0 16 16" fill="currentColor" aria-hidden="true">
        <circle cx="3.2" cy="8" r="1.25" />
        <circle cx="8" cy="8" r="1.25" />
        <circle cx="12.8" cy="8" r="1.25" />
      </svg>
    );
  }
  if (name === 'github') {
    return (
      <svg className={`ui-icon ${className}`} viewBox="0 0 16 16" fill="currentColor" aria-hidden="true">
        <path d="M8 0C3.58 0 0 3.58 0 8c0 3.54 2.29 6.53 5.47 7.59.4.07.55-.17.55-.38 0-.19-.01-.82-.01-1.49-2.01.37-2.53-.49-2.69-.94-.09-.23-.48-.94-.82-1.13-.28-.15-.68-.52-.01-.53.63-.01 1.08.58 1.23.82.72 1.21 1.87.87 2.33.66.07-.52.28-.87.51-1.07-1.78-.2-3.64-.89-3.64-3.95 0-.87.31-1.59.82-2.15-.08-.2-.36-1.02.08-2.12 0 0 .67-.21 2.2.82.64-.18 1.32-.27 2-.27s1.36.09 2 .27c1.53-1.04 2.2-.82 2.2-.82.44 1.1.16 1.92.08 2.12.51.56.82 1.27.82 2.15 0 3.07-1.87 3.75-3.65 3.95.29.25.54.73.54 1.48 0 1.07-.01 1.93-.01 2.2 0 .21.15.46.55.38A8.01 8.01 0 0 0 16 8c0-4.42-3.58-8-8-8Z" />
      </svg>
    );
  }
  return <svg className={`ui-icon ${className}`} viewBox="0 0 16 16" fill="none" stroke="currentColor" strokeWidth="1.4" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true"><path d={paths[name] || paths.file} /></svg>;
}

function resolveFileIcon(name: string, directory?: boolean, open?: boolean): string {
  if (directory) return open ? 'folderOpen' : 'folder';
  if (/\.(png|jpe?g|gif|webp|svg|ico)$/i.test(name)) return 'image';
  if (/\.(jsx?|tsx?|java|py|json|xml|html|css|sh|ya?ml)$/i.test(name)) return 'code';
  return 'file';
}

export function FileIcon({ name = '', directory, open }: { name?: string; directory?: boolean; open?: boolean }) {
  const icon = resolveFileIcon(name, directory, open);
  return <Icon name={icon} className={`file-kind ${directory ? 'is-folder' : ''}`} />;
}
