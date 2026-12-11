import './ide-icons.css';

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
  | 'keyboard'
  | 'nav-back'
  | 'nav-forward'
  | 'locate-file'
  | 'collapse-all'
  | 'file-plus'
  | 'folder-plus'
  | 'find-in-files'
  | 'goto-line'
  | 'evaluate';

type ToneName =
  | 'ok' | 'warn' | 'danger' | 'code' | 'doc' | 'data'
  | 'violet' | 'image' | 'archive' | 'accent' | 'muted';

const IDE_ICON_PATHS: Record<IdeIconName, string> = {
  play: 'M4.2 3 13 8 4.2 13Z',
  bug: 'M8 4.2a2.2 2.2 0 0 1 2.2 2.2v3.4a2.2 2.2 0 0 1-4.4 0V6.4A2.2 2.2 0 0 1 8 4.2ZM6.4 4.3 5 2.4 M9.6 4.3 11 2.4 M2.8 7.5h2.8 M10.4 7.5h2.8 M3.1 10.7 5.6 9.8 M12.9 10.7 10.4 9.8 M5.8 6.8h4.4',
  stop: 'M3.8 3.8h8.4v8.4H3.8Z',
  restart: 'M12.6 8.2a4.6 4.6 0 1 1-1.3-3.2 M12.8 2.6v2.7H10.1',
  attach: 'M6 10 10 6 M4.6 7.4l2.8-2.8a2.2 2.2 0 0 1 3.1 3.1l-.8.8 M11.4 8.6l-2.8 2.8a2.2 2.2 0 0 1-3.1-3.1l.8-.8',
  pause: 'M4.8 3.3h2.2v9.4H4.8Z M9 3.3h2.2v9.4H9Z',
  resume: 'M3.5 3.2v9.6 M6.8 3.2 13.2 8 6.8 12.8Z',
  'step-over': 'M2.8 9.2a5.2 5.2 0 0 1 9.6-1.4 M10 8.2h2.8V5.4 M3.2 12.8h9.6',
  'step-into': 'M8 2.4v7.6 M5.2 7.4 8 10.2l2.8-2.8 M3.2 13.2h9.6',
  'step-out': 'M8 10.2V2.6 M5.2 5.4 8 2.6l2.8 2.8 M3.2 13.2h9.6',
  sparkle: 'M8 1.8 9.5 6 13.7 7.5 9.5 9 8 13.2 6.5 9 2.3 7.5 6.5 6Z',
  terminal: 'M2.3 3.3h11.4v9.4H2.3Z M4.8 6.4 7 8 4.8 9.6 M8.2 9.6h3',
  alert: 'M8 2.3 13.9 12.9H2.1Z M8 6.2v3.1 M8 11.1h.01',
  stack: 'M2.8 4.2h10.4 M2.8 8h8.6 M2.8 11.8h6.4',
  'panel-left': 'M2.2 3h11.6v10H2.2Z M6 3v10',
  'panel-bottom': 'M2.2 3h11.6v10H2.2Z M2.2 9.2h11.6',
  'panel-right': 'M2.2 3h11.6v10H2.2Z M10 3v10',
  keyboard: 'M2 4h12v8H2Z M4.4 6.6h1 M7.5 6.6h1 M10.6 6.6h1 M4.8 9.6h6.4',
  'nav-back': 'M10.8 8H3.6 M6.8 4.6 3.4 8l3.4 3.4',
  'nav-forward': 'M5.2 8h7.2 M9.2 4.6 12.6 8l-3.4 3.4',
  'locate-file': 'M8 2.1v2.2 M8 11.7v2.2 M2.1 8h2.2 M11.7 8h2.2 M8 4.5a3.5 3.5 0 1 0 0 7 3.5 3.5 0 0 0 0-7Z M8 7.2a.8.8 0 1 0 0 1.6.8.8 0 0 0 0-1.6Z',
  'collapse-all': 'M5.2 3.2 8 6 10.8 3.2 M5.2 12.8 8 10l2.8 2.8 M3 8h10',
  'file-plus': 'M4 2.2h5.2L12.5 5.5v8.3H4Z M9 2.2v3.4h3.4 M8 7.4v4 M6 9.4h4',
  'folder-plus': 'M2.2 4.2h4.2l1.3 1.4h6.1v7.2H2.2Z M8 7.5v3.6 M6.2 9.3h3.6',
  'find-in-files': 'M2.4 3.4h6.2 M2.4 6.2h4.6 M2.4 9h3.8 M10.6 8.8a2.7 2.7 0 1 0 0 5.4 2.7 2.7 0 0 0 0-5.4Z M12.6 13.4l1.5 1.5',
  'goto-line': 'M2.8 4h10.4 M2.8 8h5.2 M2.8 12h10.4 M10 6.2 12.6 8 10 9.8',
  evaluate: 'M3 3h10v10H3Z M5.4 6.5h5.2 M5.4 9.5h3.2'
};

const FILLED_ICONS = new Set<IdeIconName>(['play', 'stop', 'pause']);

const SEMANTIC_ICON_TONE: Partial<Record<IdeIconName, ToneName>> = {
  play: 'ok',
  bug: 'ok',
  restart: 'ok',
  resume: 'ok',
  stop: 'danger',
  pause: 'warn',
  'step-over': 'code',
  'step-into': 'code',
  'step-out': 'code',
  sparkle: 'violet',
  alert: 'warn',
  'find-in-files': 'accent',
  'locate-file': 'accent'
};

export function IdeIcon({
  name,
  colored = false,
  className = ''
}: {
  name: IdeIconName;
  colored?: boolean;
  className?: string;
}) {
  const filled = FILLED_ICONS.has(name);
  const tone = colored ? SEMANTIC_ICON_TONE[name] : undefined;
  const toneClass = tone ? `ide-icon-tone--${tone}` : '';
  return (
    <svg
      className={`ui-icon ide-icon ${toneClass} ${className}`.trim()}
      viewBox="0 0 16 16"
      fill={filled ? 'currentColor' : 'none'}
      stroke="currentColor"
      strokeWidth={filled ? '0.9' : '1.45'}
      strokeLinecap="round"
      strokeLinejoin="round"
      aria-hidden="true"
    >
      <path d={IDE_ICON_PATHS[name]} />
    </svg>
  );
}

interface FileVisualSpec {
  tone: ToneName;
  badge?: string;
  shape?:
    | 'json' | 'xml' | 'yaml' | 'css' | 'sql' | 'image' | 'svg'
    | 'audio' | 'video' | 'archive' | 'font' | 'table' | 'binary'
    | 'lock' | 'text' | 'docker' | 'config' | 'generic';
}

const FILE_EXT_SPECS: Record<string, FileVisualSpec> = {};

function registerExts(exts: string[], spec: FileVisualSpec): void {
  for (const ext of exts) FILE_EXT_SPECS[ext] = spec;
}

registerExts(['java'], { tone: 'data', badge: 'J' });
registerExts(['kt', 'kts'], { tone: 'violet', badge: 'Kt' });
registerExts(['scala'], { tone: 'danger', badge: 'Sc' });
registerExts(['groovy'], { tone: 'code', badge: 'Gv' });
registerExts(['gradle'], { tone: 'doc', badge: 'Gr' });
registerExts(['ts', 'mts', 'cts'], { tone: 'code', badge: 'TS' });
registerExts(['tsx'], { tone: 'code', badge: 'TX' });
registerExts(['js', 'mjs', 'cjs'], { tone: 'warn', badge: 'JS' });
registerExts(['jsx'], { tone: 'warn', badge: 'JX' });
registerExts(['vue'], { tone: 'doc', badge: 'V' });
registerExts(['svelte'], { tone: 'danger', badge: 'Sv' });
registerExts(['astro'], { tone: 'violet', badge: 'As' });
registerExts(['py', 'pyi'], { tone: 'code', badge: 'Py' });
registerExts(['ipynb'], { tone: 'data', badge: 'NB' });
registerExts(['go'], { tone: 'code', badge: 'Go' });
registerExts(['rs'], { tone: 'data', badge: 'Rs' });
registerExts(['c'], { tone: 'code', badge: 'C' });
registerExts(['h'], { tone: 'violet', badge: 'H' });
registerExts(['cpp', 'cc', 'cxx'], { tone: 'code', badge: 'C+' });
registerExts(['hpp', 'hh'], { tone: 'violet', badge: 'H+' });
registerExts(['cs'], { tone: 'violet', badge: 'C#' });
registerExts(['swift'], { tone: 'data', badge: 'Sw' });
registerExts(['dart'], { tone: 'code', badge: 'Dt' });
registerExts(['rb'], { tone: 'danger', badge: 'Rb' });
registerExts(['php'], { tone: 'violet', badge: 'Ph' });
registerExts(['lua'], { tone: 'code', badge: 'Lu' });
registerExts(['r'], { tone: 'code', badge: 'R' });
registerExts(['zig'], { tone: 'warn', badge: 'Zg' });
registerExts(['sh', 'zsh', 'bash', 'fish', 'bat', 'cmd'], { tone: 'doc', badge: 'SH' });
registerExts(['ps1', 'psm1'], { tone: 'code', badge: 'PS' });
registerExts(['md', 'markdown'], { tone: 'doc', badge: 'MD' });
registerExts(['mdx'], { tone: 'doc', badge: 'MX' });
registerExts(['mmd', 'mermaid'], { tone: 'violet', badge: 'MM' });
registerExts(['txt', 'log'], { tone: 'muted', shape: 'text' });
registerExts(['diff', 'patch'], { tone: 'warn', badge: 'DF' });
registerExts(['json', 'jsonc', 'jsonl', 'ndjson'], { tone: 'warn', shape: 'json' });
registerExts(['geojson'], { tone: 'doc', shape: 'json' });
registerExts(['yml', 'yaml'], { tone: 'violet', shape: 'yaml' });
registerExts(['toml'], { tone: 'data', shape: 'config' });
registerExts(['properties'], { tone: 'doc', shape: 'config' });
registerExts(['env'], { tone: 'warn', shape: 'config' });
registerExts(['ini', 'conf', 'cfg'], { tone: 'archive', shape: 'config' });
registerExts(['proto'], { tone: 'code', badge: 'PB' });
registerExts(['graphql', 'gql'], { tone: 'violet', badge: 'GQ' });
registerExts(['prisma'], { tone: 'code', badge: 'Pr' });
registerExts(['tf', 'hcl', 'tfvars'], { tone: 'violet', badge: 'TF' });
registerExts(['xml', 'xsd', 'xsl', 'plist'], { tone: 'data', shape: 'xml' });
registerExts(['html', 'htm', 'xhtml'], { tone: 'danger', shape: 'xml' });
registerExts(['svg'], { tone: 'data', shape: 'svg' });
registerExts(['png', 'apng', 'jpg', 'jpeg', 'jfif', 'gif', 'webp', 'bmp', 'ico', 'cur', 'avif', 'tif', 'tiff'], { tone: 'image', shape: 'image' });
registerExts(['pdf'], { tone: 'danger', badge: 'PD' });
registerExts(['doc', 'docx'], { tone: 'code', badge: 'W' });
registerExts(['xls', 'xlsx', 'csv', 'tsv'], { tone: 'doc', shape: 'table' });
registerExts(['ppt', 'pptx'], { tone: 'data', badge: 'P' });
registerExts(['mp3', 'wav', 'ogg', 'opus', 'weba', 'm4a', 'flac', 'aac', 'wma', 'aiff', 'aif'], { tone: 'violet', shape: 'audio' });
registerExts(['mp4', 'm4v', 'webm', 'mov', 'ogv', 'mkv', 'avi'], { tone: 'accent', shape: 'video' });
registerExts(['woff2', 'woff', 'ttf', 'otf'], { tone: 'violet', shape: 'font' });
registerExts(['zip'], { tone: 'archive', shape: 'archive' });
registerExts(['jar', 'war', 'ear', 'xpi'], { tone: 'data', shape: 'archive' });
registerExts(['epub', 'apk', 'aar'], { tone: 'doc', shape: 'archive' });
registerExts(['whl', 'vsix', 'crx', 'nupkg'], { tone: 'code', shape: 'archive' });
registerExts(['sqlite', 'sqlite3', 'db', 'sql'], { tone: 'code', shape: 'sql' });
registerExts(['css', 'scss', 'less'], { tone: 'violet', shape: 'css' });
registerExts(['lock', 'pem', 'crt', 'key'], { tone: 'warn', shape: 'lock' });
registerExts(['wasm'], { tone: 'violet', shape: 'binary' });
registerExts(['class'], { tone: 'data', shape: 'binary' });
registerExts(['exe', 'dll', 'so', 'dylib', 'bin'], { tone: 'muted', shape: 'binary' });

function resolveFolderTone(name: string): { tone: ToneName; accentDot: boolean } {
  const lower = name.trim().toLowerCase();
  if (lower === 'src' || lower === 'main' || lower === 'java' || lower === 'frontend') {
    return { tone: 'code', accentDot: true };
  }
  if (lower === 'test' || lower === 'tests' || lower === '__tests__' || lower === 'spec') {
    return { tone: 'doc', accentDot: true };
  }
  if (lower === 'resources' || lower === 'config' || lower === '.pilot' || lower === '.github' || lower === 'scripts' || lower === 'tools') {
    return { tone: 'data', accentDot: true };
  }
  if (lower === 'docs' || lower === 'docs-public') {
    return { tone: 'doc', accentDot: true };
  }
  if (lower === 'images' || lower === 'assets' || lower === 'fonts' || lower === 'media') {
    return { tone: 'image', accentDot: true };
  }
  return { tone: 'archive', accentDot: false };
}

function resolveFileVisual(name: string): FileVisualSpec {
  const base = (name || '').split(/[\\/]/).pop() || '';
  const lower = base.toLowerCase();
  if (lower === 'pom.xml') return { tone: 'danger', badge: 'M' };
  if (lower === 'dockerfile' || lower.startsWith('dockerfile.')) return { tone: 'code', shape: 'docker' };
  if (lower.startsWith('docker-compose')) return { tone: 'code', shape: 'docker' };
  if (lower === 'package.json') return { tone: 'doc', shape: 'json' };
  if (lower === 'package-lock.json' || lower === 'yarn.lock' || lower === 'pnpm-lock.yaml' || lower === 'cargo.lock') return { tone: 'warn', shape: 'lock' };
  if (lower === 'tsconfig.json' || lower.startsWith('tsconfig.')) return { tone: 'code', badge: 'TS' };
  if (lower === 'readme.md' || lower === 'agents.md' || lower === 'contributing.md') return { tone: 'accent', badge: 'MD' };
  if (lower === 'license' || lower === 'license.md' || lower === 'license.txt') return { tone: 'warn', shape: 'lock' };
  if (lower === '.gitignore' || lower === '.gitattributes' || lower === '.dockerignore') return { tone: 'danger', shape: 'config' };
  if (lower === '.editorconfig' || lower === '.prettierrc' || lower === '.eslintrc') return { tone: 'violet', shape: 'config' };
  if (lower.startsWith('.env')) return { tone: 'warn', shape: 'config' };
  if (lower === 'makefile' || lower === 'gnumakefile') return { tone: 'data', badge: 'Mk' };
  if (lower === 'mvnw' || lower === 'mvnw.cmd' || lower === 'gradlew' || lower === 'gradlew.bat') return { tone: 'doc', badge: 'SH' };
  const dot = lower.lastIndexOf('.');
  if (dot > 0 && dot < lower.length - 1) {
    const ext = lower.slice(dot + 1);
    const spec = FILE_EXT_SPECS[ext];
    if (spec) return spec;
  }
  return { tone: 'muted', shape: 'generic' };
}

function renderFileShape(shape: NonNullable<FileVisualSpec['shape']>) {
  switch (shape) {
    case 'json':
      return (
        <>
          <rect x="1.5" y="1.5" width="13" height="13" rx="3" className="ide-file-icon-bg" />
          <path d="M6.4 4.6c-.9 0-1.2.4-1.2 1.2v1c0 .6-.4 1-.9 1.2.5.2.9.6.9 1.2v1c0 .8.3 1.2 1.2 1.2 M9.6 4.6c.9 0 1.2.4 1.2 1.2v1c0 .6.4 1 .9 1.2-.5.2-.9.6-.9 1.2v1c0 .8-.3 1.2-1.2 1.2" fill="none" stroke="currentColor" strokeWidth="1.25" strokeLinecap="round" />
        </>
      );
    case 'xml':
      return (
        <>
          <rect x="1.5" y="1.5" width="13" height="13" rx="3" className="ide-file-icon-bg" />
          <path d="M5.6 5.5 3.3 8l2.3 2.5 M10.4 5.5 12.7 8l-2.3 2.5 M8.8 4.8 7.2 11.2" fill="none" stroke="currentColor" strokeWidth="1.25" strokeLinecap="round" strokeLinejoin="round" />
        </>
      );
    case 'yaml':
      return (
        <>
          <rect x="1.5" y="1.5" width="13" height="13" rx="3" className="ide-file-icon-bg" />
          <path d="M4.4 5.2h4 M6.4 8h5.2 M4.4 10.8h4.8" fill="none" stroke="currentColor" strokeWidth="1.35" strokeLinecap="round" />
        </>
      );
    case 'css':
      return (
        <>
          <rect x="1.5" y="1.5" width="13" height="13" rx="3" className="ide-file-icon-bg" />
          <path d="M6.3 4.3 5.5 11.7 M10.5 4.3 9.7 11.7 M4.2 6.6h7.8 M3.9 9.6h7.8" fill="none" stroke="currentColor" strokeWidth="1.25" strokeLinecap="round" />
        </>
      );
    case 'sql':
      return (
        <>
          <ellipse cx="8" cy="4.4" rx="4.6" ry="1.8" className="ide-file-icon-bg" />
          <path d="M3.4 4.4v7.2c0 1 2.1 1.8 4.6 1.8s4.6-.8 4.6-1.8V4.4 M3.4 8c0 1 2.1 1.8 4.6 1.8s4.6-.8 4.6-1.8" fill="none" stroke="currentColor" strokeWidth="1.25" />
        </>
      );
    case 'image':
      return (
        <>
          <rect x="2" y="2.6" width="12" height="10.8" rx="2" className="ide-file-icon-bg" />
          <circle cx="5.6" cy="5.9" r="1.1" fill="currentColor" />
          <path d="M3.2 11.8 6.4 8.4l2.2 2 2-2.2 2.2 3.6" fill="none" stroke="currentColor" strokeWidth="1.2" strokeLinecap="round" strokeLinejoin="round" />
        </>
      );
    case 'svg':
      return (
        <>
          <rect x="1.8" y="1.8" width="12.4" height="12.4" rx="2.6" className="ide-file-icon-bg" />
          <path d="M4.2 11.4 8 4.4l3.8 7" fill="none" stroke="currentColor" strokeWidth="1.2" strokeLinecap="round" strokeLinejoin="round" />
          <circle cx="8" cy="4.4" r="1.1" fill="currentColor" />
          <circle cx="4.2" cy="11.4" r="1.1" fill="currentColor" />
          <circle cx="11.8" cy="11.4" r="1.1" fill="currentColor" />
        </>
      );
    case 'audio':
      return (
        <>
          <rect x="1.8" y="1.8" width="12.4" height="12.4" rx="2.8" className="ide-file-icon-bg" />
          <path d="M6.4 10.6V5.1l4.8-1v5.6" fill="none" stroke="currentColor" strokeWidth="1.25" strokeLinecap="round" strokeLinejoin="round" />
          <circle cx="5.2" cy="10.8" r="1.3" fill="currentColor" />
          <circle cx="10" cy="9.8" r="1.3" fill="currentColor" />
        </>
      );
    case 'video':
      return (
        <>
          <rect x="1.8" y="2.6" width="12.4" height="10.8" rx="2.2" className="ide-file-icon-bg" />
          <path d="M6.4 5.5 10.8 8 6.4 10.5Z" fill="currentColor" />
        </>
      );
    case 'archive':
      return (
        <>
          <rect x="2" y="2" width="12" height="12" rx="2.4" className="ide-file-icon-bg" />
          <path d="M8 2.4v2M8 6v2M8 9.6v2.2 M6.2 4.4h3.6" fill="none" stroke="currentColor" strokeWidth="1.25" strokeLinecap="round" />
        </>
      );
    case 'font':
      return (
        <>
          <rect x="1.8" y="1.8" width="12.4" height="12.4" rx="2.6" className="ide-file-icon-bg" />
          <path d="M4.6 11.4 8 4.4l3.4 7 M5.8 9.2h4.4" fill="none" stroke="currentColor" strokeWidth="1.3" strokeLinecap="round" strokeLinejoin="round" />
        </>
      );
    case 'table':
      return (
        <>
          <rect x="2" y="2.4" width="12" height="11.2" rx="2" className="ide-file-icon-bg" />
          <path d="M2.4 6.2h11.2 M2.4 9.8h11.2 M6.5 2.8v10.4" fill="none" stroke="currentColor" strokeWidth="1.15" />
        </>
      );
    case 'binary':
      return (
        <>
          <rect x="1.8" y="1.8" width="12.4" height="12.4" rx="2.4" className="ide-file-icon-bg" />
          <path d="M4.6 4.8h1.8v2.4H4.6Z M9.6 4.8v2.4 M4.6 9.2v2.4 M9.6 9.2h1.8v2.4H9.6Z" fill="none" stroke="currentColor" strokeWidth="1.2" strokeLinecap="round" strokeLinejoin="round" />
        </>
      );
    case 'lock':
      return (
        <>
          <rect x="3.2" y="7" width="9.6" height="6.8" rx="1.8" className="ide-file-icon-bg" />
          <path d="M5.4 7V5.2a2.6 2.6 0 0 1 5.2 0V7 M8 9.8v1.6" fill="none" stroke="currentColor" strokeWidth="1.25" strokeLinecap="round" />
        </>
      );
    case 'text':
      return (
        <>
          <rect x="2.4" y="1.8" width="11.2" height="12.4" rx="2" className="ide-file-icon-bg" />
          <path d="M4.8 5.2h6.4 M4.8 8h6.4 M4.8 10.8h4.2" fill="none" stroke="currentColor" strokeWidth="1.25" strokeLinecap="round" />
        </>
      );
    case 'docker':
      return (
        <>
          <rect x="1.5" y="1.5" width="13" height="13" rx="3" className="ide-file-icon-bg" />
          <path d="M4.2 7.6h1.8v1.8H4.2Z M6.8 7.6h1.8v1.8H6.8Z M9.4 7.6h1.8v1.8H9.4Z M6.8 5.2h1.8v1.8H6.8Z M3.6 10.6h8.8" fill="none" stroke="currentColor" strokeWidth="1.15" strokeLinecap="round" strokeLinejoin="round" />
        </>
      );
    case 'config':
      return (
        <>
          <rect x="1.5" y="1.5" width="13" height="13" rx="3" className="ide-file-icon-bg" />
          <circle cx="8" cy="8" r="2.2" fill="none" stroke="currentColor" strokeWidth="1.3" />
          <path d="M8 4v1.2 M8 10.8V12 M4 8h1.2 M10.8 8H12" stroke="currentColor" strokeWidth="1.3" strokeLinecap="round" />
        </>
      );
    default:
      return (
        <path
          d="M3.6 2.2h5.6L12.4 5.4v8.4H3.6Z M9 2.2v3.3h3.4 M5.6 8.2h4.8 M5.6 10.7h3.4"
          fill="none"
          stroke="currentColor"
          strokeWidth="1.25"
          strokeLinecap="round"
          strokeLinejoin="round"
        />
      );
  }
}

/** JetBrains New UI 风格文件与语义目录彩色图标。 */
export function IdeFileIcon({
  name,
  directory = false,
  open = false,
  className = ''
}: {
  name: string;
  directory?: boolean;
  open?: boolean;
  className?: string;
}) {
  if (directory) {
    const folder = resolveFolderTone(name);
    return (
      <svg
        className={`ide-file-icon ide-icon-tone--${folder.tone} ${className}`.trim()}
        viewBox="0 0 16 16"
        aria-hidden="true"
      >
        {open ? (
          <path
            className="ide-file-icon-folder-fill"
            d="M1.8 4a1.2 1.2 0 0 1 1.2-1.2h3.4l1.3 1.4H13a1.2 1.2 0 0 1 1.2 1.2v.8H3.4L2 12.6V4Z M3.2 6.6h11l-1.3 5.8a1 1 0 0 1-1 .8H2.2l1-6.6Z"
          />
        ) : (
          <path
            className="ide-file-icon-folder-fill"
            d="M1.8 4.1a1.2 1.2 0 0 1 1.2-1.2h3.5l1.3 1.4H13a1.2 1.2 0 0 1 1.2 1.2v6.4a1.2 1.2 0 0 1-1.2 1.2H3a1.2 1.2 0 0 1-1.2-1.2V4.1Z"
          />
        )}
        {folder.accentDot && <circle cx="11.8" cy="10.8" r="1.5" fill="currentColor" />}
      </svg>
    );
  }

  const spec = resolveFileVisual(name);
  return (
    <svg
      className={`ide-file-icon ide-icon-tone--${spec.tone} ${className}`.trim()}
      viewBox="0 0 16 16"
      aria-hidden="true"
    >
      {spec.badge ? (
        <>
          <rect x="1.5" y="1.5" width="13" height="13" rx="3" className="ide-file-icon-bg" />
          <text x="8" y="8.4" fontSize={spec.badge.length > 1 ? '6.6' : '8.4'} className="ide-file-icon-text">
            {spec.badge}
          </text>
        </>
      ) : (
        renderFileShape(spec.shape ?? 'generic')
      )}
    </svg>
  );
}

function resolveSymbolVisual(kind: string): { letter: string; tone: ToneName } {
  const lower = String(kind || '').toLowerCase();
  if (lower.includes('interface')) return { letter: 'I', tone: 'doc' };
  if (lower.includes('record')) return { letter: 'R', tone: 'violet' };
  if (lower.includes('struct') || lower.includes('trait') || lower.includes('type')) return { letter: 'S', tone: 'violet' };
  if (lower.includes('enum')) return { letter: 'E', tone: 'data' };
  if (lower.includes('class')) return { letter: 'C', tone: 'code' };
  if (lower.includes('test')) return { letter: 'T', tone: 'ok' };
  if (lower.includes('constructor')) return { letter: 'm', tone: 'accent' };
  if (lower.includes('method')) return { letter: 'm', tone: 'code' };
  if (lower.includes('func')) return { letter: 'f', tone: 'accent' };
  if (lower.includes('const')) return { letter: 'c', tone: 'violet' };
  if (lower.includes('field') || lower.includes('prop') || lower.includes('var')) return { letter: 'v', tone: 'violet' };
  return { letter: 's', tone: 'muted' };
}

/** JetBrains IDEA 经典彩色圆形符号徽标（C/I/R/E/m/f/v）。 */
export function IdeSymbolBadge({ kind, className = '' }: { kind: string; className?: string }) {
  const visual = resolveSymbolVisual(kind);
  return (
    <svg
      className={`ide-sym-badge ide-icon-tone--${visual.tone} ${className}`.trim()}
      viewBox="0 0 16 16"
      aria-hidden="true"
    >
      <circle cx="8" cy="8" r="6.3" className="ide-sym-badge-ring" />
      <text x="8" y="8.2" fontSize="8.2" className="ide-sym-badge-text">
        {visual.letter}
      </text>
    </svg>
  );
}

/** JetBrains IDEA 运行配置类型图标（Spring Boot / Java / Compound / npm / Maven / Python / Go / Shell）。 */
export function IdeRunKindIcon({ kind, className = '' }: { kind: string; className?: string }) {
  const lower = String(kind || '').toLowerCase();
  if (lower.includes('spring')) {
    return (
      <svg className={`ide-run-kind-icon ide-icon-tone--ok ${className}`.trim()} viewBox="0 0 16 16" aria-hidden="true">
        <rect x="1.5" y="1.5" width="13" height="13" rx="3.5" className="ide-file-icon-bg" />
        <path d="M5 11.4c3.8.3 6.3-1.8 6.4-6.4-2.8.8-5.1 2.2-6 4.7 M5 11.4c.4-1.8 1.5-3.2 3.6-4.2" fill="none" stroke="currentColor" strokeWidth="1.35" strokeLinecap="round" strokeLinejoin="round" />
      </svg>
    );
  }
  if (lower.includes('java') || lower.includes('junit')) {
    return (
      <svg className={`ide-run-kind-icon ide-icon-tone--data ${className}`.trim()} viewBox="0 0 16 16" aria-hidden="true">
        <rect x="1.5" y="1.5" width="13" height="13" rx="3.5" className="ide-file-icon-bg" />
        <path d="M4.6 7h5.2v2.4a2.4 2.4 0 0 1-2.4 2.4H7a2.4 2.4 0 0 1-2.4-2.4V7Z M9.8 7.5h1.2a1.2 1.2 0 0 1 0 2.4H9.8 M6.4 4.2c0 .8.8 1 .8 1.7 M8.4 4.2c0 .8.8 1 .8 1.7" fill="none" stroke="currentColor" strokeWidth="1.2" strokeLinecap="round" strokeLinejoin="round" />
      </svg>
    );
  }
  if (lower === 'compound') {
    return (
      <svg className={`ide-run-kind-icon ide-icon-tone--violet ${className}`.trim()} viewBox="0 0 16 16" aria-hidden="true">
        <rect x="1.5" y="1.5" width="13" height="13" rx="3.5" className="ide-file-icon-bg" />
        <path d="M5 4.8 9.2 7.4 5 10Z M8.2 6.8 11.8 9l-3.6 2.2" fill="none" stroke="currentColor" strokeWidth="1.25" strokeLinecap="round" strokeLinejoin="round" />
      </svg>
    );
  }
  if (lower.includes('npm') || lower.includes('node') || lower.includes('vite') || lower.includes('jest')) {
    return (
      <svg className={`ide-run-kind-icon ide-icon-tone--doc ${className}`.trim()} viewBox="0 0 16 16" aria-hidden="true">
        <rect x="1.5" y="1.5" width="13" height="13" rx="3.5" className="ide-file-icon-bg" />
        <path d="M8 3.6 11.8 5.8v4.4L8 12.4 4.2 10.2V5.8Z" fill="none" stroke="currentColor" strokeWidth="1.25" strokeLinejoin="round" />
      </svg>
    );
  }
  if (lower.includes('maven') || lower.includes('gradle')) {
    return (
      <svg className={`ide-run-kind-icon ide-icon-tone--danger ${className}`.trim()} viewBox="0 0 16 16" aria-hidden="true">
        <rect x="1.5" y="1.5" width="13" height="13" rx="3.5" className="ide-file-icon-bg" />
        <text x="8" y="8.4" fontSize="8" className="ide-file-icon-text">{lower.includes('gradle') ? 'G' : 'M'}</text>
      </svg>
    );
  }
  if (lower.includes('python') || lower.includes('pytest')) {
    return (
      <svg className={`ide-run-kind-icon ide-icon-tone--code ${className}`.trim()} viewBox="0 0 16 16" aria-hidden="true">
        <rect x="1.5" y="1.5" width="13" height="13" rx="3.5" className="ide-file-icon-bg" />
        <text x="8" y="8.4" fontSize="6.8" className="ide-file-icon-text">Py</text>
      </svg>
    );
  }
  if (lower.includes('go') || lower.includes('rust') || lower.includes('cargo')) {
    return (
      <svg className={`ide-run-kind-icon ide-icon-tone--code ${className}`.trim()} viewBox="0 0 16 16" aria-hidden="true">
        <rect x="1.5" y="1.5" width="13" height="13" rx="3.5" className="ide-file-icon-bg" />
        <text x="8" y="8.4" fontSize="6.8" className="ide-file-icon-text">{lower.includes('go') ? 'Go' : 'Rs'}</text>
      </svg>
    );
  }
  return (
    <svg className={`ide-run-kind-icon ide-icon-tone--muted ${className}`.trim()} viewBox="0 0 16 16" aria-hidden="true">
      <rect x="1.5" y="1.5" width="13" height="13" rx="3.5" className="ide-file-icon-bg" />
      <path d="M4.8 6 7 8 4.8 10 M8.2 10h3" fill="none" stroke="currentColor" strokeWidth="1.3" strokeLinecap="round" strokeLinejoin="round" />
    </svg>
  );
}
