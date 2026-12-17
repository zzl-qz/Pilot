# pilot-web

> React 19 + TypeScript 6 + Vite 6 workbench frontend (`pilot-web/frontend/`), packaged into `pilot-web/src/main/resources/static/` and embedded directly by `pilot-server`.

[← Repository Root](../README.md) · [Onboarding Map](../ONBOARDING.md) · [User Guide](../docs-public/user-guide.md) · [Desktop Host](../pilot-desktop-tauri/README.md)

---

## Responsibility

`pilot-web` delivers Pilot's browser and Electron desktop workbench UI:

- **Conversation & Streaming Workbench**: Zero-jitter streaming Markdown rendering, inline skill/mode command chips (`/plan`, `/review`, `/browser`, `/ego-browser`, and `/<name>` external skill fallback), queue management (pause, in-place edit, drag reorder), and submission receipt notices.
- **Session Navigation & Split View**: Single-row sidebar session status indicators (spinner, approval/choice capsules, timestamps), project folders, search/filtering, and dual-session split-pane view with isolated drafts.
- **Review & Inline IDE**: Word-level split diff review with hunk-level accept/reject, selection quote annotations, CodeMirror 6 inline editor, and multi-format previews (images, PDF via `pdfjs-dist`, SVG sanitized with `dompurify`, archives, SQLite, hex viewer).
- **Live Browser Mirror & Controls**: Real-time browser mirror panel, frame-level annotation feedback, instant **Take Control / Stop** preemption, and MCP/skills/settings/diagnostics panels.
- **Cross-Platform Resilience**: Explicit browser capability detection (clipboard, file drag-and-drop, voice input) with clear fallback actions across Windows, macOS, and Linux.

## Directory Layout

```text
pilot-web/
├── pom.xml                       Maven module descriptor (packaging: pom)
├── src/main/resources/static/    Built production assets embedded into pilot-server
├── src/test/js/                  Legacy/lightweight JS unit tests (commands, skills)
└── frontend/
    ├── package.json              React 19.3.1, TypeScript 6, Vite 6, Zustand 5, Immer 10, CodeMirror 6
    ├── scripts/                  Build, typecheck, unit tests & Playwright E2E/smoke suites
    └── src/
        ├── main.tsx              Application entry point
        ├── store.ts              Zustand/Immer composition root
        ├── store/                Domain slices (sessions, history, streams, input, run-controls,
        │                         run-state, panels, appearance, checkpoints-worktree, etc.)
        ├── api.ts & api/         Domain-split HTTP/SSE clients (client, sessions, settings, workbench, workspace)
        ├── thread-reducer.ts     SSE protocol=2 event stream state reducer
        ├── components/           UI primitives (SelectField, CopyButton, etc.) & workbench views
        ├── lib/                  Slash commands (commands.ts), skills (skills.ts), markdown & helpers
        ├── styles/               Domain-split CSS stylesheets with preserved cascade order
        └── types/                TypeScript interfaces & generated/server.generated.ts + events.generated.ts
```

## Development, Build & Test Commands

Run from the repository root (requires Node.js 22+):

```sh
# Install locked dependencies
npm --prefix pilot-web/frontend ci

# Start Vite dev server on http://localhost:5173 (proxies /api -> http://localhost:9999)
npm --prefix pilot-web/frontend run dev:ui

# TypeScript typecheck + production build (outputs to pilot-web/src/main/resources/static/)
npm --prefix pilot-web/frontend run check

# Fast pure-logic unit tests (no browser required)
npm --prefix pilot-web/frontend run test:unit

# Regenerate / verify single-source TypeScript schemas from Java sources
npm --prefix pilot-web/frontend run generate:schema
npm --prefix pilot-web/frontend run check:schema

# Full state-sync regression suite (unit + check + desktop tests + Chrome/Electron smokes)
npm --prefix pilot-web/frontend run test:state-sync
```

> **Note**: During Maven builds (`sh mvnw verify` / `.\mvnw.cmd verify`), `pilot-server` automatically runs `node scripts/build.mjs --if-needed` in `pilot-web/frontend/`. Pass `-DskipFrontend=true` for backend-only iterations.

## Related Documentation

- [User Guide](../docs-public/user-guide.md)
- [Skills & Rules](../docs-public/skills-and-rules.md)
- [Browser Automation](../docs-public/browser-automation.md)
- [Contributing & Frontend State Boundaries](../CONTRIBUTING.md)
