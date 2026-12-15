# Mobile Approval End-to-End Demo

[English](mobile-approval-demo.md) | [简体中文](zh-CN/mobile-approval-demo.md)

> Last updated: 2026-12-15

This walkthrough validates Pilot's remote Android companion approval workflow (`pilot-mobile` `0.2.7-preview` over iroh `1.1.0` encrypted QUIC).

---

## 1. What This Flow Proves

Remote mobile approval must uphold four invariants simultaneously:

1. Host approval requests reach the paired phone reliably.
2. Approving on mobile unblocks the exact waiting run on the host.
3. **Disconnecting mid-approval never blindly replays**—on reconnect, the app prompts the user to reconcile whether the host already received the decision.
4. Strict session/run attribution prevents approving Task A from advancing Task B.

![Pilot mobile dark-theme Result Inbox detail view with Goal Verified badge and acceptance checklist](images/pilot-result-detail-mobile.png)
*Dark-theme mobile Result Inbox detail view showing filter tabs (`Pending / Unread / All / Handled`), section tabs (`Acceptance / Changes / Workspace / References`), green `Goal Verified` badge, and passed acceptance criteria with isolated worktree commit evidence.*

![Pilot mobile light-theme Result Inbox detail view with crisp daytime contrast](images/pilot-result-detail-light-mobile.png)
*Light-theme mobile Result Inbox detail view delivering identical verification and worktree evidence with crisp daytime contrast.*

---

## 2. Setup

1. Launch Pilot on your host (`bash start.sh` on macOS/Linux or `.\start.cmd` on Windows) and switch permissions to **`ASK`** (`AUTO` skips routine file approvals).
2. Pair the Android client: in the desktop/web sidebar, open **Connect Mobile → Scan QR** (or paste the single-use 5-minute pairing code).
3. Open the mobile **Inbox** tab.

---

## 3. Verification Scenarios

### Scenario A: Happy Path
1. On desktop, prompt: `Create hello.txt in the workspace containing ok`.
2. Confirm the approval card appears in the mobile **Inbox** displaying the matching session and run attribution.
3. Tap **Approve** on mobile; verify `hello.txt` is created once on the host and both desktop and mobile display the exact same 8-character validation fingerprint prefix.

### Scenario B: Disconnect & Reconcile Path (Critical)
1. Prompt: `Create second.txt`.
2. Enable **Airplane Mode** on mobile, then tap **Approve**—the UI must **not** falsely report success.
3. Wait 10 seconds and disable Airplane Mode: mobile must display a **Reconcile submission status** prompt rather than silently auto-replaying the approval.
4. Reconcile; verify `second.txt` was created **at most once** (idempotent receipt returns the original response if already executed).

### Scenario C: Attribution & Deduplication
- **Multi-task isolation**: Trigger two approvals across two distinct tasks; approving Task A never advances Task B.
- **Double-tap idempotency**: Rapidly tapping **Approve** executes once and returns the same device-bound idempotent receipt.
- **Stale approval cleanup**: Rejecting on desktop removes the pending card on mobile without re-executing.

---

## 4. Current Status

Backend attribution, device-bound idempotent receipts (`pilot/remote/2`), encrypted pending-request persistence in Android Keystore, non-replaying disconnect reconciliation, and cross-surface validation fingerprints are implemented and covered by automated tests (`node scripts/mobile.mjs test` and `android-smoke.mjs`), with real-device cross-network user testing completed on `0.2.7-preview`. Broader OEM/camera-permission/long-run device coverage remains ongoing; see [Android & Mobile Bridge](../pilot-mobile/README.md).

---

## Related Documentation

- [Mobile-to-Host Latency Measurement](mobile-latency-measurement.md) — Measuring LAN direct, cross-network P2P, and relay RTTs
- [Deployment & Operations](deployment-and-operations.md#4-android-mobile-companion-operations) — Operating the host bridge and custom iroh relays
- [Security & Privacy](security.md#4-desktop--mobile-client-boundaries) — Mobile pairing security boundaries
- [Android & Mobile Bridge](../pilot-mobile/README.md) — Building the bridge and Android APK
