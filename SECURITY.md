# Security Policy

Pilot is currently in **Development Preview** (`0.0.1-SNAPSHOT` server/core, `0.2.7-preview` Android companion). The repository does not publish a supported-release matrix or a formal response-time SLA; until a release policy is announced, security fixes target the default branch (`master`).

## Supported Scope

| Branch / Target | Security Fixes | Notes |
| --- | :---: | --- |
| `master` (HEAD) | Supported | Active development preview branch |
| Older commits / archived snapshots | Not supported | Upgrade to `master` |

### Product Security Boundaries

Pilot executes code, tools, and browser sessions locally on your machine. Please review our documented threat model and sandbox boundaries before evaluating or reporting findings:

- [Security & Privacy](docs-public/security.md) ([简体中文](docs-public/zh-CN/security.md)) — local loopback binding (`127.0.0.1:9999`), authentication modes (`local` vs. `token`), command sandboxes (macOS Seatbelt, Linux bubblewrap), `PathValidator`, `CommandRiskGuard`, and `SecretScrubber`.
- [MCP Trust Model](docs-public/design-mcp-trust.md) ([简体中文](docs-public/zh-CN/design-mcp-trust.md)) — SHA-256 launch-config and tool-definition pinning, `pilotPermissions`, and untrusted server annotation handling.
- [Windows Sandbox](docs-public/windows-sandbox.md) ([简体中文](docs-public/zh-CN/windows-sandbox.md)) — restricted-token runner capabilities and fallback behavior.
- [Scope & Boundaries](docs-public/scope.md) ([简体中文](docs-public/zh-CN/scope.md)) — local sandboxes are defense-in-depth and are **not** equivalent to multi-tenant VM isolation.

## Reporting a Vulnerability

Please do **not** disclose credentials, API keys, personal host paths, or exploitable vulnerability details in a public GitHub/Gitee issue, pull request, screenshot, or log.

1. **GitHub Private Vulnerability Reporting**: If enabled on the repository (`Security → Advisories → Report a vulnerability`), submit your report through that private channel.
2. **Maintainer Private Channel**: If GitHub Private Vulnerability Reporting is unavailable, contact the repository maintainer via the contact details on their repository profile and request a private channel before sharing technical details or proof-of-concept payloads. No public security email address is published in this repository.

### What to Include

To help reproduce and triage the issue safely, please provide:

- Affected component (e.g., `pilot-core` sandbox/path validation, `pilot-server` auth/SSE/MCP, `pilot-desktop` IPC boundary, `pilot-mobile` bridge/APK, browser sidecar).
- Commit SHA (`git rev-parse --short HEAD`), OS, architecture, and runtime versions (Java / Node / Electron / Android).
- Minimal reproduction steps and expected vs. actual security boundary behavior.
- Sanitized logs only (redacting API keys, tokens, and personal paths).

## Non-Security Bugs & Support

- For ordinary, non-sensitive bugs, see [CONTRIBUTING.md](CONTRIBUTING.md) and [SUPPORT.md](SUPPORT.md).
- For community conduct escalation, see [CODE_OF_CONDUCT.md](CODE_OF_CONDUCT.md).
