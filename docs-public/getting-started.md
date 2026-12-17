# Getting Started

[English](getting-started.md) | [简体中文](zh-CN/getting-started.md)

> Last updated: 2026-12-15

Pilot runs locally by default: your workspace files, SQLite WAL event history, Shadow Git snapshots, and execution guardrails stay on your machine. Before trying Pilot on a production codebase, start with a disposable test repository so you can observe its approval cards, verification ledger, and checkpoints safely.

---

## Prerequisites

| Requirement | Details |
| --- | --- |
| **Operating System** | 64-bit **macOS**, **Windows**, or **Linux**. Automatic Linux runtime provisioning targets **glibc** distributions (musl distributions such as Alpine are not auto-provisioned). |
| **Git** | Required to clone the repository and enable Git status/diff/checkpoint features inside workspaces. |
| **Shell** | Bash on macOS/Linux; PowerShell or Command Prompt on Windows. *(Do not run `start.sh` from Windows Git Bash—use `start.cmd` instead.)* |
| **Network (first run)** | First launch automatically provisions **Java 25**, **Node.js 22**, and Electron desktop dependencies into Pilot's private cache (no system Maven required). |
| **Optional: Android / Mobile Bridge** | **Java 21**, Gradle (wrapper included), and Android SDK are only needed if you build the optional Android companion app or mobile bridge. See [Android & Mobile Bridge](../pilot-mobile/README.md). |
| **Optional: Self-Contained Desktop Build** | To package installers that bundle a trimmed JRE without host Java, see [Release Packaging](../scripts/package-desktop-release.mjs). |

---

## 1. Clone and Launch

```sh
git clone https://github.com/zzl-qz/Pilot.git
cd Pilot
```

### macOS / Linux

```sh
bash start.sh
```

### Windows (PowerShell or Command Prompt)

```powershell
.\start.cmd
```

First-time provisioning downloads the managed toolchains, builds the frontend and backend, and runs startup checks before launching. Pilot fails fast on build failures rather than silently serving a stale artifact.

When startup completes:
- The local server listens on **`http://127.0.0.1:9999`** (loopback only).
- The **Electron desktop workbench** launches automatically when desktop dependencies are available (`PILOT_DESKTOP_LAUNCH=true`). You can also open <http://localhost:9999> in any modern browser, with full Light and Dark Wave 4 themes.

![Pilot light desktop workbench showing active streaming run, markdown table, code block with CopyButton, and bottom status bar](images/pilot-workbench-light-desktop.png)
*Daytime light-theme desktop workbench showing an active streaming turn, structured markdown metrics table, syntax-highlighted TypeScript snippet with CopyButton, edited-files strip (`+26 -2`), and live sandbox/model/context budget footer.*

### Useful Launch Variations

| Goal | macOS / Linux | Windows (PowerShell) |
| --- | --- | --- |
| Custom port (if `9999` is busy) | `bash start.sh --server.port=10001` | `.\start.cmd --server.port=10001` |
| Prepare runtime & build only (no start) | `PILOT_START_CHECK_ONLY=true bash start.sh` | `$env:PILOT_START_CHECK_ONLY="true"; .\start.cmd` |
| Web-only (skip Electron window) | `PILOT_DESKTOP_LAUNCH=false bash start.sh` | `$env:PILOT_DESKTOP_LAUNCH="false"; .\start.cmd` |
| Open a directory via CLI (when server is running) | `node scripts/pilot-cli.mjs open /path/to/repo` | `node scripts/pilot-cli.mjs open C:\work\repo` |
| Run a single headless task from terminal | `node scripts/pilot-cli.mjs exec -C /path/to/repo -p "Run tests"` | `node scripts/pilot-cli.mjs exec -C C:\work\repo -p "Run tests"` |

---

## 2. Configure a Model Provider

You can explore the workbench immediately without an API key, or connect a live cloud or local model. Pilot's unified **`ModelAdapter`** supports **12 providers** across OpenAI Chat Completions (`/v1/chat/completions`), OpenAI Responses (`/v1/responses`), Anthropic Messages (`/v1/messages`), and Gemini wire protocols—complete with SSE streaming, Prompt Caching, per-model reasoning effort, usage tracking, per-endpoint 400/422 optional-field rejection caching, and automatic **local extractive compaction** for DeepSeek Flash/V4.

### Option A: Mock Mode (No API Key)

Open **Settings → Model** and select **Mock mode** to inspect the workbench UI, session states, approvals, and diff viewers. Mock mode does not call a real LLM and cannot validate code accuracy.

### Option B: Cloud Model via Environment Variables or Settings

Supported cloud providers out of the box include **OpenAI / Codex** (GPT-5 through 6.3 Astra), **Anthropic Claude**, **Google Gemini**, **DeepSeek** (Flash/V4), **Zhipu / Z.ai GLM** (4.5–5.4 + Coding Plan `/api/coding/paas/v4`), plus adapted Chat providers (**Qwen / DashScope**, **Kimi / Moonshot**, **OpenRouter**, **Groq**, **Mistral AI**, **MiniMax**, and **xAI Grok**).

Configure multiple named presets under **Settings → Model**, or pass environment variables when launching (never commit API keys into a workspace or Git):

**macOS / Linux:**

```sh
PILOT_MODEL_API_KEY="your-api-key" \
PILOT_MODEL_ENDPOINT="https://api.openai.com/v1/chat/completions" \
PILOT_MODEL_MODEL="gpt-4o-mini" \
PILOT_WORKSPACE="/absolute/path/to/test-repo" \
bash start.sh
```

**Windows (PowerShell):**

```powershell
$env:PILOT_MODEL_API_KEY = "your-api-key"
$env:PILOT_MODEL_ENDPOINT = "https://api.openai.com/v1/chat/completions"
$env:PILOT_MODEL_MODEL = "gpt-4o-mini"
$env:PILOT_WORKSPACE = "C:\work\sample-project"
.\start.cmd
```

For persistent local development settings, place overrides in the git-ignored file `pilot-server/src/main/resources/application-local.yaml` (see [Configuration Reference](configuration.md)).

### Option C: Keyless Local Model Servers

Leave `PILOT_MODEL_API_KEY` empty to omit authorization headers automatically—compatible with **Ollama**, **LM Studio**, **llama.cpp**, and **vLLM**.

---

## 3. Recommended First-Run Walkthrough

1. **Select a disposable workspace**: Create a new project in the sidebar and bind your test repository folder (up to 12 folders per project).
2. **Start conservative**: Pilot defaults to **`AUTO`** permission mode and **Smart-Direct workflow** (`pilot.workflow.plan-approval-before-edit=false`, executing directly without pausing for pre-edit plan sign-off). Switch to **`ASK`** or **`READ_ONLY`** while learning how approval cards and inline diffs work.
3. **Try a read-only planning turn**: Press **`Shift+Tab`** in the composer (or type `/plan` to attach a mode chip) to inspect files and produce an item-by-item plan with all write and side-effect tools stripped out. You can annotate individual plan items before switching to execution.
4. **Execute and inspect verification**:
   - Switch to `act` mode and ask Pilot to make a small change and run tests.
   - Review inline diffs in the **Approval Dock** (when in `ASK`) or right-hand **Changes** inspector.
   - Open the **Work Products / Deliverables** inspector to view the **Completion Bundle**, passing checks, and green `Verified` workspace fingerprint strip.
5. **Test checkpoints**: Try rewinding a change via **Checkpoints** (code only, conversation only, or both) to confirm how Shadow Git pre-write snapshots protect workspace edits.

![Pilot dark desktop sidebar with single-row status rings, filter pills, and live sandboxed inline-diff Approval Dock](images/pilot-inbox-desktop.png)
*Multi-session sidebar displaying Antigravity/Codex-style status rings (active spinner, red `Pending Approval` capsule, blue `Pending Choice` capsule, unread dots, filter pills) alongside a live sandboxed `RateLimitFilter.java` inline-diff Approval Dock.*

---

## 4. Local Data & Network Defaults

- **Loopback only by default**: `PILOT_SECURITY_MODE=local` and `PILOT_SERVER_ADDRESS=127.0.0.1` keep Pilot unreachable from other machines on your network.
- **Local runtime storage**: SQLite database (`.pilot/pilot.db` in WAL mode), attachments, snapshots, browser evidence, work products, and traces live in `.pilot/` under the launch directory (override with `PILOT_DATA_DIR`). On POSIX hosts, `pilot.db` and request dumps are restricted to `0600` (owner read/write only).
- **Redacted diagnostics**: Use **Settings → Diagnostics** to inspect your live runtime environment and export a redacted diagnostic bundle (`sanitized=true`) before filing a bug report.
- **Mobile pairing is opt-in**: Remote mobile bridging is off until you explicitly open **Connect Mobile** in the sidebar. Read [Security & Privacy](security.md#6-remote-access) before exposing Pilot beyond loopback.

---

## Related Documentation

- [User Guide](user-guide.md) — Day-to-day workflows, Wave 4 UI, Doro task workbench, slash commands, queueing, checkpoints, and schedules
- [Configuration Reference](configuration.md) — All YAML keys, environment variables, and `.pilot/` directory structure
- [Security & Privacy](security.md) — Permission tiers, OS sandboxes, redaction, and remote access rules
- [Troubleshooting & FAQ](troubleshooting.md) — Resolving startup, model, sandbox, or port issues
- [SOURCE_ENVIRONMENT.md](../SOURCE_ENVIRONMENT.md) — Managed Java 25 / Node.js 22 provisioning internals
