# Deployment & Operations

[English](deployment-and-operations.md) | [简体中文](zh-CN/deployment-and-operations.md)

> Last updated: 2026-12-15

Pilot is designed to run locally on a single developer workstation or self-hosted single-user machine across **macOS**, **Windows**, and **Linux**. This guide covers operating Web/Server, headless CLI/Daemon, Electron Desktop packages, Android Mobile bridging, persistence, backups/offline restore, retention, observability, and upgrades.

---

## 1. Deployment Topologies

| Mode | When to Use | Launch Entry |
| --- | --- | --- |
| **Source Launcher (Web + Desktop)** | Local development or tracking `master` | `bash start.sh` (macOS/Linux) · `.\start.cmd` (Windows) |
| **Headless CLI & Background Daemon** | Terminal workflows, CI scripts, or always-on headless workstation | `node scripts/pilot-cli.mjs exec -p "..."` / `daemon start` (also supports ACP execution bridge) |
| **Self-Contained Desktop Release** | Running Pilot without host Java/Node setup | `node scripts/package-desktop-release.mjs --verify` (bundles trimmed JDK 25 `jlink` JRE + server + Electron) |
| **Remote Web behind TLS Reverse Proxy** | Single-user remote browser access (never multi-tenant) | `PILOT_SECURITY_MODE=token` + `PILOT_SERVER_ADDRESS=127.0.0.1` behind Caddy/Nginx/Tailscale |
| **Desktop Host + Android Mobile Companion** | Reviewing results and approving runs from your phone | Enable **Connect Mobile** in workbench (`pilot-mobile` iroh 1.1.0 bridge) |

---

## 2. Running Web, CLI & Daemon

### Thin CLI (`scripts/pilot-cli.mjs`)
Pilot ships a cross-platform Node 22 CLI supporting interactive opening, headless execution, and background daemon management:

```sh
# Check health of local or remote Pilot server
node scripts/pilot-cli.mjs status

# Open a workspace directly in the workbench
node scripts/pilot-cli.mjs open /path/to/repo

# Run a headless task and stream progress (returns task exit code)
node scripts/pilot-cli.mjs exec -C /path/to/repo -p "Run unit tests and summarize failures"

# Manage a headless background daemon
node scripts/pilot-cli.mjs daemon start --port 9999 --data-dir /data/pilot
node scripts/pilot-cli.mjs daemon status
node scripts/pilot-cli.mjs daemon stop
```

On Windows PowerShell, pass Windows paths (e.g., `-C C:\work\repo` and `--data-dir C:\PilotData`). Pilot also supports an **ACP execution bridge** (`17aef691`) for external editors and agent hosts, as well as recurring/one-shot schedules executed in isolated Git worktrees while the server is online:

![Pilot Schedules and Automation workbench dialog showing scheduled task states, model/effort controls, and isolated worktree path](images/pilot-schedules-automation-desktop.png)
*Schedules & Automation workbench dialog managing recurring and one-shot tasks with per-schedule model/effort bindings, isolated worktree paths, baseline commits, and execution history.*

### Building the Server JAR Manually

**macOS / Linux:**
```sh
./mvnw -B -ntp -pl pilot-server -am -DskipTests package
```

**Windows (PowerShell):**
```powershell
.\mvnw.cmd -B -ntp -pl pilot-server -am -DskipTests package
```

Skip frontend rebuilds when iterating on Java-only changes by passing `-DskipFrontend=true`. When running the shaded JAR directly on Java 25, include `--enable-native-access=ALL-UNNAMED` (required by `sqlite-jdbc`):

```sh
java --enable-native-access=ALL-UNNAMED -jar pilot-server/target/pilot-server-*.jar
```

---

## 3. Electron Desktop & Self-Contained Packaging

- Run the desktop host standalone against an existing server:
  - macOS/Linux: `PILOT_URL=http://127.0.0.1:9999 npm --prefix pilot-desktop start`
  - Windows PowerShell: `$env:PILOT_URL="http://127.0.0.1:9999"; npm --prefix pilot-desktop start`
- Build and verify a self-contained platform release bundle (trimmed JDK 25 via `jlink` + server JAR + Electron + mobile bridge):
  ```sh
  node scripts/package-desktop-release.mjs --verify
  ```
- Note on portable packages: Portable bundles default to a fresh `.pilot/` beside the package directory. To attach a portable bundle to existing history, set `PILOT_DATA_DIR` to your existing data directory before launching.
- For full packaging options and platform host verification (`node scripts/verify-desktop-host.mjs`), see [Desktop Host Guide](../pilot-desktop-tauri/README.md) and [Release Packaging](../scripts/package-desktop-release.mjs).

---

## 4. Android Mobile Companion Operations

- **Host-managed bridge**: `MobileConnectionService` starts, supervises, and cleans up the iroh 1.1.0 bridge subprocess automatically once pairing is enabled. Host identity and paired device authorizations live in `<dataDir>/mobile/` (up to 16 authorized phones per host).
- **Transport mode**:
  - `PILOT_MOBILE_MODE=auto` *(default)*: Prefers direct encrypted QUIC P2P and falls back to public iroh relays when behind symmetric NAT.
  - `PILOT_MOBILE_MODE=direct`: Disables public discovery and relays completely.
  - `PILOT_MOBILE_RELAY=https://relay.example.com:443`: Uses your own iroh relay (must be an iroh relay, not an HTTP proxy).
- **Platform notes**:
  - macOS Apple Silicon, Windows x64 (requires Microsoft Visual C++ x64 Runtime for `iroh_ffi.dll`), and Linux x64/ARM64 are supported for the bridge. Intel macOS and Windows ARM64 lack upstream iroh native libraries and fail explicitly when enabling the bridge.
  - Building the bridge from source requires **Java 21**: `node scripts/mobile.mjs build-bridge` (Android SDK is only needed to build the APK).
  - See [Android & Mobile Bridge](../pilot-mobile/README.md) for APK signing and smoke tests.

---

## 5. Persistence, Retention & Capacity Management

- **SQLite WAL Mode**: `.pilot/pilot.db` operates in WAL mode with monotonic event sequence numbers and `0600` POSIX permissions. Do not copy `.pilot/pilot.db` raw while the server is active—always use Pilot's backup mechanism so WAL state is quiescent and verified.
- **Retention Policies** (configured in `application.yaml` or env vars):
  - `PILOT_RETENTION_SNAPSHOTS_MAX_MB=1024` *(default)*: Automatically reclaims oldest completed run snapshots when `.pilot/snapshots` exceeds the cap while always keeping the latest run and active runs.
  - `PILOT_RETENTION_DAYS=0` *(default: keep all)*: Set a positive integer to purge aged events, snapshots, and traces daily (sessions remain).
  - Granular windows: `PILOT_RETENTION_BACKUPS_DAYS`, `PILOT_RETENTION_VALIDATION_DAYS`, and `PILOT_RETENTION_ATTACHMENTS_DAYS` (only removes orphaned attachments with no registered session).

---

## 6. Backup, Offline Restore & Rollback

### Online Verified Backup
Trigger a quiesced, checksum-verified backup anytime via **Settings → Diagnostics** (or offline via `maintenance backup`). Backups include `pilot.db`, attachments, `mcp-trust.json`, and optional `--workspace=<dir>` archives.

### Offline Maintenance CLI (`MaintenanceCli`)
Maintenance commands run **before Spring Boot initializes** and acquire `.pilot-maintenance/` exclusive locks. Always stop the running Pilot server before restoring or rolling back.

```sh
# 1. Create an offline backup (optional repeatable --workspace flags)
java --enable-native-access=ALL-UNNAMED -jar pilot-server.jar \
  maintenance backup --data-dir=/path/to/.pilot --workspace=/path/to/repo

# 2. Verify / preflight a backup (dry-run — makes no changes)
java --enable-native-access=ALL-UNNAMED -jar pilot-server.jar \
  maintenance restore --data-dir=/path/to/.pilot --backup=20261215-100000

# 3. Apply the restore (archives previous DB/WAL files safely)
java --enable-native-access=ALL-UNNAMED -jar pilot-server.jar \
  maintenance restore --data-dir=/path/to/.pilot --backup=20261215-100000 --apply

# 4. Roll back an interrupted/incomplete restore
java --enable-native-access=ALL-UNNAMED -jar pilot-server.jar \
  maintenance rollback --data-dir=/path/to/.pilot
```

Advanced flags supported by `MaintenanceCli`:
- `--database=<file>` and `--attachments=<dir>` for externalized storage paths.
- `--workspace-map=<mapping.json>` when restoring archived workspaces onto new host paths.

---

## 7. Observability & Diagnostics

| Surface | Endpoint / Tool | What It Provides |
| --- | --- | --- |
| **Health Check** | `GET /api/health` | Server liveness, storage health, active `sandbox` (`enabled`, `available`, `mode`, `enforcement`, `detail`, `repairHint`) |
| **Metrics & Usage** | `GET /api/metrics`, `GET /api/usage` | Runtime counters, model token/cost accounting |
| **Live Diagnostics UI** | **Settings → Diagnostics** | Runtime mode (`classes` vs `jar`), `dataDir`, `tempDir`, sandbox status, plugin compatibility, backup controls |
| **Redacted Diagnostic Bundle** | `GET /api/diagnostics/export?sessionId=...` | Recursive `SecretScrubber`-redacted JSON (`sanitized=true`) containing environment summary, last 200 events, recent failed model requests, and startup recovery report |
| **CLI Diagnostic Check** | `node scripts/run-diagnostics.mjs --latest-failed` (or `<runId\|sessionId> [--json]`) | Read-only run diagnostic report from local `.pilot/` events and snapshots |
| **Read-Only Soak Test** | `node tools/soak-local.mjs --base http://127.0.0.1:9999 --seconds 30 --concurrency 4` | Stress-tests health/sessions/projects/settings with p50/p95/p99 latency reporting |

---

## 8. Safe Upgrades

Before upgrading Pilot to a new commit or release:
1. **Run Pre-Upgrade Compatibility Check**: Open **Settings → Diagnostics → Pre-Upgrade Check** (`GET /api/maintenance/plugin-compat`) to verify installed skills, hooks, and external plugins against published contracts.
2. **Take a Verified Backup**: Run a backup via Settings → Diagnostics or `maintenance backup`.
3. **Stop & Restart Cleanly**: Stop the running server (graceful shutdown waits up to `spring.lifecycle.timeout-per-shutdown-phase: 5s`), pull/build the updated artifacts (and rebuild the mobile bridge via `node scripts/mobile.mjs build-bridge` if mobile is used), and restart.
4. **Verify Health**: Check `GET /api/health` and confirm SQLite migrations and sandbox probes report healthy.

---

## Related Documentation

- [Configuration Reference](configuration.md) — Environment variables, ports, and `.pilot/` directory layout
- [Reliability: Persistence, Restart & Soak](reliability.md) — Crash recovery proofs and soak testing
- [Security & Privacy](security.md#6-remote-access) — Reverse proxy hardening for `PILOT_SECURITY_MODE=token`
- [Troubleshooting & FAQ](troubleshooting.md) — Diagnosing upgrade, restore, mobile bridge, or sandbox errors
- [Release Packaging](../scripts/package-desktop-release.mjs) — Building self-contained macOS/Windows/Linux bundles
