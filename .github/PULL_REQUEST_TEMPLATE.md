## Summary

<!-- Briefly describe what changed, why, and any linked issues (e.g. Closes #123). -->

## Type of Change

- [ ] Bug fix
- [ ] New feature / harness improvement
- [ ] Refactor / code quality improvement
- [ ] Documentation / evaluation update
- [ ] Security or cross-platform hardening

## Scope & Affected Modules

- [ ] `pilot-kit` / `pilot-core` / `pilot-server`
- [ ] `pilot-web` (frontend)
- [ ] `pilot-desktop-tauri` (Tauri)
- [ ] `pilot-mobile` (Android / bridge)
- [ ] `schema` / `sdk` / `examples`
- [ ] Documentation (`README*`, `docs-public/`, `docs/`, `site/`)

## Verification

Run the checks applicable to your change and tick what actually passed locally:

- [ ] `node scripts/dev-verify.mjs --quick` (docs + quality sync + frontend check/unit + desktop tests + backend compile/Spotless)
- [ ] `sh mvnw -B -ntp verify` or `.\mvnw.cmd -B -ntp verify` (full Maven verification)
- [ ] `node scripts/quality-gate.mjs --base HEAD~1` (changed-lines quality gate)
- [ ] `node scripts/gen-schema.mjs --check` (if Java DTOs, events, or RPC contracts changed)
- [ ] `node scripts/check-doc-links.mjs` (if documentation changed)
- [ ] Cross-platform review (Windows / macOS / Linux compatibility & failure/edge cases documented below)

### Verification Notes

- **Compatibility handling (Windows / macOS / Linux)**:
- **Automated / simulated tests executed**:
- **Physical OS verification scope (and explicitly untested platforms)**:

## Checklist

- [ ] Atomic, focused commits with clear Chinese commit messages (code identifiers and file paths may remain in English)
- [ ] No secrets, API keys, bearer tokens, or personal host paths in commits, screenshots, or artifacts
- [ ] Bilingual public docs updated (`docs-public/` + `docs-public/zh-CN/`, `README.md` + `README.zh-CN.md`) where behavior or configuration changed
- [ ] Follows [CODE_STANDARDS.md](../CODE_STANDARDS.md) and [CONTRIBUTING.md](../CONTRIBUTING.md)
