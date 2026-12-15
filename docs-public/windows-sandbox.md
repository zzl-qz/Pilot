# Windows Command Sandbox (Fail-Closed)

[English](windows-sandbox.md) | [简体中文](zh-CN/windows-sandbox.md)

> Last updated: 2026-12-15

On Windows, Pilot restricts where `run_command` processes can write using a **Restricted Token + Low Integrity Level** runner (`pilot-sandbox.exe`). Its design aligns with the `windows-acl` isolation model: **writes are restricted, reads and network remain unrestricted**, and whenever isolation cannot be established the command **refuses to run** rather than silently falling back to unsandboxed host execution.

---

## 1. Security Model

- **Restricted Token**: Restricting SIDs = `Logon SID + Everyone + Workspace Capability SID`, lowered to **Low** integrity level.
  - `Logon SID` and `Everyone` act as keep-alive SIDs: without them, `node`/`python` fail during startup with `0xC0000142` and `git` fails opening `NUL` with `Permission denied`.
  - Broad write access implied by `Everyone` is constrained by combining a **Low-integrity token** with **Low mandatory labels** only on explicitly authorized directories.
- **Directory Authorization**: ACLs are applied once at each authorized root (active workspace, `--write` build cache directories, and the run's private temporary directory). Windows propagates inheritable ACEs and Low integrity labels down the subtree, while denying `FILE_DELETE_CHILD` for `Everyone`.
- **Private Temp Isolation**: The private temporary directory must sit **outside** the workspace root. Upon creation, Pilot ensures current-user Full Control first (applying a Low mandatory label requires `WRITE_OWNER`).
- **Denied Writes**: Sandboxed commands can execute normally, but attempting to write outside authorized roots or modify `.git/config` returns `Access is denied`.

---

## 2. Enforcement Level: `partial` (Not `full`)

Pilot transparently classifies the Windows backend as **`partial`** enforcement—never `full`:

- NTFS hard links can expose an authorized file outside the workspace path;
- Filesystem reads are unrestricted (write-only containment);
- Directories whose ACLs were customized by other AppContainer tools may be unreadable from a Low-integrity process.

`GET /api/health` reports `sandbox.enforcement: "partial"` honestly, and the Diagnostics UI reflects this exact status without claiming full VM-grade isolation.

---

## 3. Fail-Closed Behavior & Diagnostics

If the sandbox runner binary is missing, token creation fails, the startup smoke probe fails, or ACL authorization cannot be applied:
- The command **does not execute** and returns exit code **`127`**.
- `stderr` includes structured `pilot-sandbox:` diagnostic lines.
- The tool result returns an explicit sandbox establishment failure error rather than silently running unsandboxed.
- `GET /api/health` exposes `sandbox.enabled`, `sandbox.available`, `sandbox.mode`, `sandbox.enforcement`, `sandbox.detail`, and `sandbox.repairHint` (also displayed live in **Settings → Diagnostics**).

---

## 4. Runner Placement & Build

Build the native Windows runner from source with:

```powershell
.\scripts\build-windows-sandbox.ps1
```

Placement precedence:
1. Explicit override via `PILOT_WINDOWS_SANDBOX_RUNNER`.
2. `<dataDir>/bin/pilot-sandbox.exe` (preferred; relocate via `PILOT_DATA_DIR` if needed).
3. Repository fallback `<repo>/.pilot/bin/pilot-sandbox.exe`.

> **Important**: Never place `pilot-sandbox.exe` inside a directory carrying a **Low** integrity label. If the runner itself launches at Low integrity, it cannot update workspace ACLs (`SetNamedSecurityInfo` fails with error `5` / `ACCESS_DENIED`).

---

## 5. ACL Repair & Rollback

When a workspace or parent directory has missing `WRITE_DAC` / `WRITE_OWNER` permissions or protected historical subtrees that did not inherit the workspace capability ACE / Low label, run the repair helper:

```powershell
.\scripts\repair-windows-sandbox-acl.ps1 -Path "C:\work\my-repo" -AllowRoot "C:\work\my-repo"
```

What `--repair-acl` does safely:
- Walks upward from the target path checking `WRITE_DAC` / `WRITE_OWNER`, grants current-user Full Control where missing, and reads back to verify.
- Performs a bounded subtree scan to restore missing capability ACEs or Low labels on protected SACL subdirectories.
- **Additive only**: never changes ownership, never deletes `DENY` ACEs, and never follows reparse points / junctions.

Artifacts written to `<repo>/.pilot/acl-repair/` by default:

| File | Contents |
| --- | --- |
| `acl-report.jsonl` | Per-directory outcome plus a `recap` entry (including `nextAction`) |
| `acl-backup.jsonl` | Pre-repair DACLs recorded as SDDL strings |
| `acl-restore.ps1` | Reverse-order rollback script invoking `--restore-acl <path> <sddl>` |

After repairing, re-run the failed command:
- If `recap.nextAction=stop`, an explicit `DENY` ACE or foreign owner exists and requires manual administrator resolution.
- If the scan hits its safety bound (`truncated`), re-run the script targeting the deeper failing subdirectory.

---

## 6. Three-Tier Command Sandbox Modes (Global → Project → Session)

Pilot provides three command sandbox modes across all platforms, selectable in **Settings → Command Sandbox** and overridable per project and per session:

| Mode | Behavior |
| --- | --- |
| `READ_ONLY` | Commands can only read; both workspace and build caches are read-only; only the run's private temp directory is writable. |
| `WORKSPACE_WRITE` *(default)* | Workspace, linked project directories, build caches, and private temp directory are writable; all other paths are read-only. |
| `FULL_ACCESS` | Runs directly on the host without OS sandboxing (explicit opt-in; labeled in tool outputs). |

### Resolution Precedence & APIs

Precedence is strictly **`SESSION > PROJECT > GLOBAL`**:

- **Global**: `PUT /api/settings/sandbox` with `{"mode": "READ_ONLY"}` (or legacy `{"enabled": false}`). Read via `GET /api/settings` (`sandboxMode`) and `GET /api/health` (`sandbox.mode`).
- **Project**: Project Editor offers `inherit` / `READ_ONLY` / `WORKSPACE_WRITE` / `FULL_ACCESS`. Supported on project creation, `PATCH /api/projects/{id}`, and `PUT /api/projects/{id}/security-preset` via `sandboxMode` (legacy `sandboxEnabled` stays synchronized via SQLite migration v5).
- **Session**: **Settings → Command Sandbox → Current Session** overrides subsequent commands for that session only:
  - `GET /api/sessions/{id}/sandbox-mode` returns `sandboxMode`, `sandboxEnabled`, and resolution source (`SESSION`, `PROJECT`, or `GLOBAL`).
  - `PUT /api/sessions/{id}/sandbox-mode` accepts `{"mode": "READ_ONLY"}` or clears the override with `{"mode": "inherit"}` / `{"mode": null}`.

Verified end-to-end on Windows via `RunCommandToolTest.sandboxModeDecidesWhetherTheToolMayWriteTheWorkspace` (confirming identical write commands are denied under `READ_ONLY` and succeed under `WORKSPACE_WRITE`).

---

## 7. Performance & Working Directory Fixes

- **Shared Cache SID Reuse**: Shared build caches (such as `.m2`) are authorized once using a fixed cache SID rather than re-writing cache ACLs per workspace. Measured repeat tool execution time dropped from **~37s → ~0.5s**.
- **Explicit `--workdir` Support**: The Windows runner supports `--workdir`, ensuring absolute working directories (such as linked extra project roots) are preserved instead of overwritten with the primary workspace root (`RunCommandToolTest.runsInExtraRootWhenWorkdirIsAbsolute`).
- **Isolated Smoke Probe**: Startup smoke probes use a system temporary directory distinct from the workspace root, eliminating false smoke failures when temp paths overlapped workspace trees.

---

## Related Documentation

- [Security & Privacy](security.md) — Full permission model and cross-platform sandbox overview
- [Scope & Boundaries](scope.md) — Explicit `partial` sandbox non-guarantees
- [Engineering Maturity & Improvement Status](improvement-status.md) — Test matrix covering Windows sandbox behavior
- [Troubleshooting & FAQ](troubleshooting.md) — Resolving sandbox startup, exit code `127`, and ACL errors
