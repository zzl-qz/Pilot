# Skills, Rules & Slash Commands

[English](skills-and-rules.md) | [简体中文](zh-CN/skills-and-rules.md)

> Last updated: 2026-12-15

Pilot separates **Project Rules** (repository conventions and constraints), **Long-Term Memory** (persisted facts in `MEMORY.md`), and **Skills** (reusable engineering workflows packaged as Markdown + optional references/scripts). All three inject guidance into the prompt layer—**none of them can bypass tool permissions, `CommandRiskGuard`, or OS sandboxes.**

---

## 1. Project Rules (`AGENTS.md` & Scoped Rules)

Project rules are loaded by `ProjectRuleLoader` using strict workspace-rooted boundaries:

- **Workspace root `AGENTS.md`**: Only `<workspace>/AGENTS.md` is read as the base project rule file. Parent directories outside the workspace, user home directories, or arbitrary filenames are ignored for rules so repositories stay self-contained.
- **`@import` Expansion**: `AGENTS.md` may include `@import path/to/file.md` or `@relative/file.md` (`.md`/`.txt`, up to depth 3, confined inside the workspace root with cycle detection).
- **Scoped Glob Rules (`.pilot/rules/`)**: Rules without `globs` load into base instructions; rules declaring `globs` are injected only when the active turn touches matching workspace paths (capped at 12,000 chars per scoped pass).
- **Monorepo Subdirectory `AGENTS.md`**: When a turn touches files inside a subdirectory containing its own `AGENTS.md`, Pilot automatically loads that subdirectory's rules on demand.
- **Separate Memory Channel**: `MEMORY.md` is loaded through a dedicated memory budget (independent of project rules so persistent facts do not crowd out coding rules). The agent's `remember` tool writes reviewable draft candidates rather than silently overwriting formal memory.

---

## 2. Three-Tier Skill Sources & Precedence

Skills are pure file bundles (`SKILL.md` + optional `references/` and `scripts/`). Discovery follows strict precedence from highest to lowest:

```text
PROJECT  >  USER (Pilot dir > External compat dirs)  >  BUILTIN
```

When two sources define the same skill name, the higher-precedence source shadows the lower one; on slash-command collisions, built-in skills yield automatically.

| Scope | Scanned Locations | Default Catalog Presence |
| --- | --- | --- |
| **`PROJECT`** | `<workspace>/.pilot/skills` plus compatible project dirs: `.agent/skills`, `.agents/skills`, `.claude/skills`, `.cursor/skills` | Eager (`eager = true`) |
| **`USER`** | 1. Pilot user dir (`pilot.skills.user-dir` > `PILOT_SKILLS_DIR` > `<dataDir>/skills`)<br>2. External user compat dirs (when `PILOT_SKILLS_DISCOVER_USER_COMPAT=true`, default): `~/.agents/skills`, `~/.agent/skills`, `~/.claude/skills`, `~/.cursor/skills` | Eager (`eager = true`) |
| **`BUILTIN`** | Classpath bundle (`pilot-core/src/main/resources/skills/index.txt`, 25 skills) | On-demand (`eager = false`) unless frontmatter sets `eager: true` or user pins it |

Enabled plugin bundles (`PluginBundleService`) also contribute their `skills/` directories into `PROJECT` (workspace scope) or `USER` scope automatically.

### External Skill Safety
- Pilot's own user directory (`<dataDir>/skills` or `PILOT_SKILLS_DIR`) takes precedence over external compatibility directories (`~/.agents/skills`, `~/.claude/skills`, etc.).
- Uninstalling a skill from the Pilot UI **never deletes** files in external compatibility directories.
- Set `PILOT_SKILLS_DISCOVER_USER_COMPAT=false` if you want strictly isolated Pilot-only skill discovery (also disabled in unit tests for determinism).

---

## 3. Built-In Skill Catalog (25 Skills)

Pilot ships with **25 built-in skills** registered in [`pilot-core/src/main/resources/skills/index.txt`](../pilot-core/src/main/resources/skills/index.txt) (expanded in Dec 2026 with `ego-browser`, 6 general engineering/research workflows, and an on-demand rule split for `human-craft` to keep base prompt overhead minimal):

| Category | Built-In Skills |
| --- | --- |
| **Engineering Quality & Review** | `code-review`, `bug-triage`, `refactor-check`, `security-audit`, `test-design`, `perf-profile`, `a11y-polish`, `release-readiness` |
| **Architecture & Planning** | `repo-architect`, `architect-mentor`, `api-design`, `plan-interview`, `deep-boost`, `git-workflow` |
| **Collaboration & Multi-Agent** | `parallel-teamwork`, `swarm`, `pair-mentor`, `lesson-learn` |
| **Browser, UI, Docs & Research** | `ego-browser` (`/ego-browser`), `frontend-craft`, `interactive-canvas`, `document-studio`, `data-analysis`, `deep-research`, `human-craft` |

Manage per-skill state in **Settings → Skills** (persisted atomically to `<dataDir>/skills-prefs.json` by `SkillPreferencesStore`). Preference precedence is:

```text
User disabled  >  User pinned  >  User unpinned  >  Frontmatter eager default
```

Built-in skills cannot be deleted, only disabled or unpinned.

---

## 4. Three-Level Progressive Disclosure

To keep system prompts lean and protect Prompt Caching prefixes even with dozens of installed skills, Pilot loads skills in three stages (`SkillCatalog`, `SkillService`, `UseSkillTool`):

```mermaid
flowchart LR
    L1["Level 1: System Prompt Index (1-line name + description + /command for eager skills)"] -->|"Trigger match or /command"| L2["Level 2: Load SKILL.md Body (max 2,000 lines / 128 KB)"]
    L2 -->|"Need detailed reference or script"| L3["Level 3: use_skill(name, file) reads references/ or scripts/"]
```

1. **Level 1 (Catalog Index)**: Eager/pinned skills emit a single-line summary (`name + description + /command`); remaining on-demand built-in skills collapse into a single hint (`use_skill(query="...")`).
2. **Level 2 (Skill Body)**: Loaded on demand when invoked via `/command` or `use_skill(name="...")`. Hard file limits: **2,000 lines / 128 KB**.
3. **Level 3 (References & Scripts)**: Lists files under `references/` and `scripts/` at the bottom of the skill body; the agent reads individual files via `use_skill(name="...", file="...")` with `toRealPath()` confinement (rejecting `..` traversal, binary blobs, and symlink escapes).
4. **Compaction Survival**: `ContextCompactor` protects active `use_skill` outputs during Tier 1/2 pruning so loaded skill instructions do not disappear mid-run.

---

## 5. Slash Commands & `/<name>` Fallback

Typing `/` in the composer displays built-in mode commands (`/plan`, `/goal`, `/review`, `/browser`, `/ego-browser`, `/teamwork`, `/swarm`, `/pipeline`, `/grill-me`, `/boost`, `/btw`, `/effort`, `/compact`, `/schedule`), quick prompt commands (`/test`, `/fix`, `/run`, `/explain`), and all enabled skills:

- **Explicit `command` frontmatter**: Skills declaring `command: /my-skill` register under that command.
- **Automatic `/<name>` fallback**: External or user skills that omit `command` in their frontmatter automatically become invocable as `/<name>` in the composer menu—while safely yielding to reserved built-in system commands so core modes are never hijacked.
- **Inline Composer Chips**: Selected slash modes and skills render as removable chips directly inside the composer alongside attached files.
- **Automatic `act` switching**: Selecting `/ego-browser` or the `ego-browser` skill automatically switches the turn into `act` mode so browser actions can run without manual toggling.

![Pilot composer with slash command and skill menu open highlighting /ego-browser and attached file chip](images/pilot-skills-composer-desktop.png)
*Composer `/` popover highlighting `/ego-browser` under installed skills alongside `/design-review`, `/spring-audit`, `/release-check`, `/boost`, progressive on-demand `/swarm` & `/pipeline` hints, and an attached draft file chip (`checkout-qa-plan.md`).*

---

## 6. Authoring a Custom Skill

Create `<workspace>/.pilot/skills/my-audit/SKILL.md` (project-scoped) or `<dataDir>/skills/my-audit/SKILL.md` (personal user-scoped):

```markdown
---
name: my-audit
description: Audit REST controllers for input validation and error status consistency.
command: /my-audit
argument-hint: "[controller or module path]"
requires: tool.read_file@1, tool.search_text@1
requires-optional: tool.run_command@1
eager: false
---

# REST Input Audit Checklist

1. Locate target controllers under `pilot-server/src/main/java`.
2. Verify request records validate bounds and return deterministic 4xx codes.
3. Read `references/checklist.md` via `use_skill(name="my-audit", file="references/checklist.md")` if present.
```

### Frontmatter Fields & Fail-Closed Validation
- **`name`**: Lowercase pattern `^[a-z][a-z0-9_-]{0,63}$` (defaults to directory name).
- **`description`** *(required)*: Concise trigger summary shown in Level 1 catalog and composer autocomplete.
- **`command`** *(optional)*: Slash command trigger; if omitted, external skills fall back to `/<name>`.
- **`argument-hint`** *(optional)*: Placeholder shown next to the command in the composer.
- **`allowed-tools`** *(optional)*: Guidance hint for preferred tools (never expands actual user permissions).
- **`requires` / `requires-optional`** *(optional)*: Versioned capability contracts checked against `Contracts.java` (see [Plugin Contracts](plugin-contracts.md)).
- **Fail-Closed + Fail-Visible**: Skills with malformed YAML, missing `description`, oversized files (> 2,000 lines / 128 KB), or unsatisfied `requires` contracts are excluded from the model catalog and surfaced explicitly in `SkillCatalog.invalid()` and **Settings → Skills**.

---

## Related Documentation

- [Plugin Contracts](plugin-contracts.md) — Versioned `requires` contracts and pre-upgrade compatibility checks
- [User Guide](user-guide.md#slash-commands--inline-composer-chips) — Complete slash command reference in the workbench
- [Browser Automation & Ego Lite](browser-automation.md) — How the built-in `ego-browser` skill routes to Ego Lite
- [Configuration Reference](configuration.md) — `PILOT_SKILLS_DIR` and `PILOT_SKILLS_DISCOVER_USER_COMPAT`
