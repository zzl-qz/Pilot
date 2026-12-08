import type React from 'react';
import type { ToolIconKind } from '../../lib/tool-meta.js';

export function ProcessKindIcon({ kind }: { kind: ToolIconKind }) {
  let content: React.ReactNode;
  switch (kind) {
    case 'java':
      content = (
        <>
          <path d="M4.2 7.2h6.2v2.7a2.8 2.8 0 0 1-2.8 2.8H7a2.8 2.8 0 0 1-2.8-2.8V7.2Z" />
          <path d="M10.4 8h1.1a1.3 1.3 0 0 1 0 2.6h-1.1" />
          <path d="M6.2 4.8c0-.7.7-1 .7-1.7M8.5 4.8c0-.7.7-1 .7-1.7" />
          <path d="M3.6 13.8h7.6" />
        </>
      );
      break;
    case 'markdown':
      content = (
        <>
          <path d="M2.4 11.4V4.8l2.5 3.1 2.5-3.1v6.6" />
          <path d="M11.6 4.8v6.2m-2-2 2 2 2-2" />
        </>
      );
      break;
    case 'typescript':
    case 'javascript':
    case 'python':
    case 'code':
      content = <path d="m5.4 5.2-2.9 2.8 2.9 2.8m5.2-5.6 2.9 2.8-2.9 2.8M9 3.6 7 12.4" />;
      break;
    case 'style':
      content = <path d="M6 3 4.6 13M11.4 3 10 13M3 6.2h10M2.6 9.8h10" />;
      break;
    case 'json':
      content = <path d="M5.6 3.2c-1 0-1.4.5-1.4 1.4v1.8c0 .8-.4 1.3-1.2 1.6.8.3 1.2.8 1.2 1.6v1.8c0 .9.4 1.4 1.4 1.4M10.4 3.2c1 0 1.4.5 1.4 1.4v1.8c0 .8.4 1.3 1.2 1.6-.8.3-1.2.8-1.2 1.6v1.8c0 .9-.4 1.4-1.4 1.4" />;
      break;
    case 'markup':
      content = <path d="m5.5 4.8-3 3.2 3 3.2m5-6.4 3 3.2-3 3.2" />;
      break;
    case 'shell':
    case 'terminal':
      content = <path d="m3.5 5 3.2 3-3.2 3M8.2 11h4.3" />;
      break;
    case 'search':
      content = (
        <>
          <circle cx="7.2" cy="7.2" r="4.2" />
          <path d="m10.5 10.5 2.7 2.7" />
        </>
      );
      break;
    case 'folder':
      content = <path d="M2.4 4.4h3.7l1.5 1.5h6v6.5H2.4Z" />;
      break;
    case 'browser':
      content = (
        <>
          <circle cx="8" cy="8" r="5.4" />
          <path d="M2.8 8h10.4M8 2.6a8 8 0 0 1 0 10.8M8 2.6a8 8 0 0 0 0 10.8" />
        </>
      );
      break;
    case 'plan':
      content = <path d="m3 5 1.3 1.3L6.6 4M8.4 5.2H13M3 9.2l1.3 1.3L6.6 8.2M8.4 9.4H13M8.4 12.6H13" />;
      break;
    case 'agent':
      content = (
        <>
          <circle cx="8" cy="3.8" r="1.6" />
          <circle cx="4" cy="11.8" r="1.6" />
          <circle cx="12" cy="11.8" r="1.6" />
          <path d="M7.2 5.2 4.8 10.4M8.8 5.2l2.4 5.2" />
        </>
      );
      break;
    case 'file':
    default:
      content = <path d="M4.2 2.4h5l3.2 3.2v8H4.2Z M9.2 2.4v3.2h3.2" />;
      break;
  }
  return (
    <svg
      className={`process-kind-icon is-${kind}`}
      viewBox="0 0 16 16"
      fill="none"
      stroke="currentColor"
      strokeWidth="1.4"
      strokeLinecap="round"
      strokeLinejoin="round"
      aria-hidden="true"
    >
      {content}
    </svg>
  );
}
