# Support & Getting Help

Pilot is currently in **Development Preview**. Before opening a new issue, check the guides and diagnostic tools below—most setup, sandbox, model-endpoint, and browser issues can be resolved directly from these references.

## 1. Check Documentation First

| Topic | English | 简体中文 |
| --- | --- | --- |
| First launch & setup | [Getting Started](docs-public/getting-started.md) | [首次启动指南](docs-public/zh-CN/getting-started.md) |
| Configuration & environment variables | [Configuration Reference](docs-public/configuration.md) | [配置参考](docs-public/zh-CN/configuration.md) |
| Common errors & fixes | [Troubleshooting](docs-public/troubleshooting.md) | [故障排查](docs-public/zh-CN/troubleshooting.md) |
| Browser automation & Ego Lite (`/ego-browser`) | [Browser Automation](docs-public/browser-automation.md) | [浏览器自动化](docs-public/zh-CN/browser-automation.md) |
| Skills, rules & slash commands | [Skills & Rules](docs-public/skills-and-rules.md) | [技能与规则](docs-public/zh-CN/skills-and-rules.md) |
| Windows sandbox & platform limits | [Windows Sandbox](docs-public/windows-sandbox.md) · [Scope](docs-public/scope.md) | [Windows 沙箱](docs-public/zh-CN/windows-sandbox.md) · [范围与边界](docs-public/zh-CN/scope.md) |
| Source runtime provisioning | [Source Environment](SOURCE_ENVIRONMENT.md) | [源码环境自动准备](SOURCE_ENVIRONMENT.md) |
| Android companion & QR pairing | [Mobile README](pilot-mobile/README.md) | [移动端说明](pilot-mobile/README.md) |

## 2. Collect Sanitized Diagnostics

When reporting a bug, export redacted diagnostics rather than pasting raw session files or environment variables:

1. **From the Workbench UI**: Open **Settings → Diagnostics** and export a **Sanitized Bundle** (`GET /api/diagnostics/export` or `GET /api/diagnostics/export?sessionId=<id>`). The returned JSON always includes `"sanitized": true` with runtime topology, sandbox status, and redacted diagnostics (no model API keys).
2. **From the CLI (for a specific run or the latest failure)**:
   ```sh
   node scripts/run-diagnostics.mjs --latest-failed
   node scripts/run-diagnostics.mjs <runId|sessionId> [--json]
   ```
3. **Verify environment readiness (no server start)**:
   - macOS / Linux: `PILOT_START_CHECK_ONLY=true bash start.sh`
   - Windows (PowerShell): `$env:PILOT_START_CHECK_ONLY = "true"; .\start.cmd`

> **Privacy Reminder**: Always inspect logs and screenshots before uploading. Remove any API keys, bearer tokens, private URLs, local usernames/host paths, or proprietary repository code.

## 3. Filing an Issue or Feature Request

- **Bug Reports**: Use the [Bug Report template](.github/ISSUE_TEMPLATE/bug_report.yml) on GitHub Issues (`https://github.com/zzl-qz/Pilot/issues/new/choose`). Include OS/architecture, surface (Web, Electron Desktop, Android, Server/API), commit SHA (`git rev-parse --short HEAD`), reproduction steps, and redacted diagnostics.
- **Feature Requests**: Use the [Feature Request template](.github/ISSUE_TEMPLATE/feature_request.yml) and describe the workflow problem, proposed boundary, and cross-platform implications across Windows, macOS, and Linux.
- **Existing Issues**: Search open and closed issues before opening a duplicate.

## 4. Security Vulnerabilities

Do **not** report security vulnerabilities, exposed credentials, sandbox escapes, or exploitable bugs in public issues or pull requests. Follow the private disclosure guidance in [SECURITY.md](SECURITY.md).

## 5. Expectations

Pilot is maintained as an open-source engineering preview without a commercial SLA or guaranteed response window. Reproducible reports with clear steps, OS/version metadata, and sanitized logs are prioritized.
