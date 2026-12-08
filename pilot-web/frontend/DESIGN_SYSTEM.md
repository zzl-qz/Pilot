# Pilot Frontend Design System Contract (Wave 4 · Style 1)

**Aesthetic North Star**: Antigravity / Linear Modern Minimalist Workbench — pure neutral dark charcoal & crisp light surfaces, 7%–16% hairlines, tight architectural radii, 4px spacing grid, IBM Plex typography, flat cards with floating-only shadows, zero cheap gradients/neon glows/glass blur.

---

## 1. Authoritative Cascade & Single Source of Truth

Single CSS entry enforced via `@import` at the top of `src/styles.css` (imported by `src/main.tsx` and all 30 Playwright smoke fixtures, preventing duplicate Vite `@font-face` emission):

1. `src/styles/tokens.css` — scale tokens, light/dark semantic tokens, 6 accent presets (with unset `data-theme` fallback), legacy/orphan compatibility aliases, and cycle-free `@astryxdesign/core` `[data-astryx-theme="neutral"]` bridge.
2. `src/styles/base.css` — `@font-face` (IBM Plex Sans/Mono), reset, neutral scrollbars, unified `:focus-visible`, `.tabular-nums`, `.pilot-shimmer`, core `@keyframes`, and `prefers-reduced-motion: reduce`.
3. `src/components/ui/primitives.css` — semantic styles for `src/components/ui/`.
4. `src/components/ui-theme.css` (via `UiProvider.tsx`) — tokenized `[role="tooltip"]` floating refinement.
5. `index.html` — synchronous preload script syncs `localStorage('pilot.theme' | 'pilot.accent')` + canvas/ink preload colors (`#ffffff/#3c3c40` light, `#161618/#c8c8cc` dark) before first paint to eliminate FOUC.

---

## 2. Semantic Token Quick Reference (`src/styles/tokens.css`)

| Group | Authoritative Tokens | Light | Dark (`\|B-R\| <= 4`) | Legacy Aliases (Stage 2 migrate off) |
|---|---|---|---|---|
| **Surfaces** | `--surface-ground` / `--surface-sidebar` | `#f6f6f8` / `#f6f6f8` | `#0e0e10` / `#121214` | `--side-bg`, `--toolbar-bg` |
| | `--surface-canvas` / `--surface-popover` | `#ffffff` / `#ffffff` | `#161618` / `#1c1c1e` | `--bg`, `--panel` |
| | `--surface-subtle` / `--surface-elevated` | `#f2f2f5` / `#e8e8ec` | `#1c1c1e` / `#232326` | `--bg-soft`, `--panel-2`, `--panel-3`, `--surface-2` |
| | `--surface-hover` / `--surface-active` | `rgba(0,0,0,.045/.08)` | `rgba(255,255,255,.055/.095)` | `--ui-hover`, `--ui-selected` |
| **Borders** | `--border-subtle` / `--border-default` / `--border-strong` | `rgba(0,0,0, 7%/12%/16%)` | `rgba(255,255,255, 7%/12%/16%)` | `--line-soft`, `--line`, `--border`, `--composer-edge` |
| | `--border-focus` | `var(--accent-primary)` | `var(--accent-primary)` | `--accent-line` |
| **Text** | `--ink-primary` / `--ink-secondary` / `--ink-tertiary` | `#141417` / `#3c3c40` / `#5d5d62` | `#f4f4f5` / `#c8c8cc` / `#9a9a9e` | `--ink`, `--text`, `--ink-2`, `--muted`, `--dim` |
| **Primary CTA** | `--action-primary-bg` / `--action-primary-ink` | `#141417` / `#ffffff` | `#f4f4f5` / `#111113` | `--color-accent`, `--color-on-accent` |
| **Accent** | `--accent-primary` (`sky`) / `--accent-ink` | `#005fcc` / `#ffffff` | `#5caeff` / `#0e0e10` | `--accent`, `--on-accent`, `--accent-soft` |
| **Status** | `--status-ok-ink` / `--status-warn-ink` / `--status-danger-ink` | `#146c3a` / `#8f4e00` / `#bd232a` | `#3dd68c` / `#f0b44c` / `#ff746c` | `--ok`, `--warn`, `--err`, `--danger` |
| | `--status-{ok,warn,danger,info}-{bg,border}` | `8%` bg / `24%` border | `12%` bg / `28%` border | Astryx `--color-*-muted` |
| **Scale** | `--space-1..12` | `4px` step (`4..48px`) | same | `--spacing-1..12` |
| | `--radius-{xs,sm,md,lg,pill}` (`--radius-full`) | `4 / 6 / 8 / 12 / 9999px` | same | `--r-sm(6)`, `--r-md(8)`, `--r-lg(12)` |
| | `--control-{xs,sm,row,md,lg,touch}` | `24 / 28 / 30 / 32 / 36 / 44px` | same | `--ui-control(32)`, `--ui-row(30)`, `--size-element-*` |
| | `--motion-{fast,base,slow}` (`--duration-*`) | `120 / 160 / 220ms` | same | Astryx `--duration-{fast,medium,slow}` |
| | `--text-{xs,sm,md,base,lg,xl,2xl}` | `11 / 12 / 13 / 14 / 16 / 20 / 24px` | same | floor `>= 11px` |
| | `--font-sans` / `--font-mono` | IBM Plex Sans (108c) / Mono (73c) | same | `--sans`, `--mono` (must stay `<= 160` chars!) |

---

## 3. Verified WCAG 2.1 AA Contrast Matrix (`>= 4.5:1`)

Enforced mathematically by `scripts/design-system.test.mjs` on every run:

| Pair | Light Ratio | Dark Ratio | Guard |
|---|---|---|---|
| `--ink-primary` on canvas / elevated | `18.39:1` / `15.05:1` | `16.44:1` / `14.26:1` | `>= 4.5:1` |
| `--ink-secondary` on canvas / elevated | `10.98:1` / `8.99:1` | `10.75:1` / `9.32:1` | `>= 4.5:1` |
| `--ink-tertiary` on canvas / elevated | `6.55:1` / `5.36:1` | `6.46:1` / `5.60:1` | `>= 4.5:1` |
| `--action-primary-ink` on `--action-primary-bg` | `18.39:1` | `17.16:1` | `>= 4.5:1` |
| `--status-ok-ink` on `--status-ok-bg` (over canvas) | `5.86:1` | `8.05:1` | `>= 4.5:1` |
| `--status-warn-ink` on `--status-warn-bg` (over canvas) | `5.75:1` | `8.09:1` | `>= 4.5:1` |
| `--status-danger-ink` on `--status-danger-bg` (over canvas) | `5.36:1` | `5.88:1` | `>= 4.5:1` |
| Astryx solid `--color-on-{success,warning,error,info}` | `6.49 / 6.45 / 6.11 / 5.98:1` | `10.06 / 10.18 / 7.16 / 8.22:1` | `>= 4.5:1` |
| `--accent-primary` (`sky`) on canvas / with `--accent-ink` | `5.98:1` / `5.98:1` | `7.68:1` / `8.22:1` | `>= 4.5:1` |
| All 6 accents (`sky/blue/violet/green/amber/rose`) & 5 `--ft-*` | `>= 5.8:1` | `>= 6.0:1` | `>= 4.5:1` |

---

## 4. Thin UI Primitives (`src/components/ui/`) & Raw `<button>` Replacement

All Stage 2 squads MUST replace raw `<button>` controls with `src/components/ui/` primitives (or `@astryxdesign/core/<Subpath>` directly — **never** root barrel `'@astryxdesign/core'`):

- **`ActionButton`** (`@astryxdesign/core/Button`): `variant: 'primary' | 'secondary' | 'ghost' | 'subtle' | 'danger'`, `size: 'xs'(24px) | 'sm'(28px) | 'md'(32px) | 'lg'(36px)`. Accepts `disabled`, `active`, `title`, `id`, `type`, `data-*`, `aria-*`, `ref`; safely derives accessible `label` from `label ?? aria-label ?? extracted children text`.
- **`IconActionButton`** (`@astryxdesign/core/IconButton`): required `icon` + `label`, `size: 'xs' | 'sm' | 'md'`, 5 variants, `active`, `disabled`, auto-expands tap target on `pointer: coarse`.
- **`StatusPill`**: `tone: 'neutral' | 'ok' | 'warn' | 'danger' | 'info'`, `size: 'sm'(20px) | 'md'(24px)`, optional `dot`, `pulse` (auto-enables dot), `mono`. Locks `flex: none; white-space: nowrap` to never crush or wrap.
- **`PanelHeader`**: `title`, optional `subtitle`, `count` (`tabular-nums`), `meta`, trailing `actions`, `compact` (36px vs 44px), `borderless`.
- **`EmptyState`** (`@astryxdesign/core/EmptyState`): `title`, `description`, `icon` (16px linear icon frame), single `action`, `compact` (default `true`), `borderless`. Zero emojis, zero decorative illustrations.

**Astryx Gotcha**: Pass native `title` (not `tooltip`) on disabled buttons unless keyboard-reachable tooltip focus is explicitly required; Astryx `tooltip + isDisabled` omits native `disabled` (uses `aria-disabled="true"`) and renders a Fragment sibling.

---

## 5. Strict Guardrails & Forbidden Patterns

- **Zero hardcoded colors** in new/touched CSS (use `var(--surface-*)`, `var(--ink-*)`, `var(--border-*)`, `var(--status-*)`).
- **Zero dark blue-gray/slate slop**: all dark neutrals MUST satisfy `|B - R| <= 12` (target `<= 4`).
- **Zero CSS variable self-cycles**: never declare `--foo: var(--foo)` inside `[data-astryx-theme="neutral"]` (use distinct source tokens like `--radius-pill` / `--motion-*`).
- **Zero cheap effects**: no decorative gradients, no neon box-shadow glows, no `backdrop-filter: blur(...)`, no shadows on flat cards (`--shadow-card: none`; shadows only on Composer/menus/popovers/modals/tooltips).
- **Typography & density**: minimum font size `11px` (`--text-xs`); apply `.tabular-nums` / `font-variant-numeric: tabular-nums` to all counters, timers, percentages, and line numbers; keep `--font-sans` & `--font-mono` `<= 160` chars (`sandbox-widget.ts` sanitizer).
- **Zero contract regressions**: preserve DOM IDs (`#run-state`, `#input-flow`, `#send`, `#sidebar-toggle`, `#workspace-name`, `#panel-tabs`, `#preview-body`, `#gutter-right`, `.modal#palette`), `--navigation-w: 52px`, `--toolbar-h: 44px`, and `prefers-reduced-motion: reduce` stopping `#run-state::before` & `.pilot-shimmer`.

---

## 6. Stage 2 CSS Split & Ownership Map (Squads B / C / D / E)

Remaining legacy rules in `src/styles.css` (~5,100 lines) will be migrated cleanly into domain stylesheets by Stage 2 squads without overlapping files:

| Squad | Domain Ownership | CSS Target | Primary Cleanup Focus |
|---|---|---|---|
| **Squad B** | App Shell, Topbar, NavigationRail, Sidebar, WorkspaceDialog | `workbench-shell.css` + `sidebar.css` | Replace shell raw `<button>`s, align light chrome (`harness.css`), migrate `--bg`/`--line` → semantic tokens |
| **Squad C** | Thread, Composer, MessageQueue, Docks, PlanReview | `conversation.css` | Split oversized `conversation.css`, migrate composer/turn/queue buttons to `ActionButton` / `IconActionButton`, unify `StatusPill` |
| **Squad D** | Inspector, Changes, Preview, WorkProducts, Browser, SideChat | `inspector/*.css` + `work-products.css` | Replace inspector headers with `PanelHeader`, empty states with `EmptyState`, migrate remaining inspector rules out of `styles.css` |
| **Squad E** | Settings, Modals, Automation, Results, Search, Mobile | `settings.css`, `modals.css`, `results.css`, `automation.css` | Replace raw modal/settings buttons, drop `backdrop-filter: blur`, update pre-existing `results-smoke.mjs` Astryx `#262626`/`#000000` assertions to semantic tokens |
