# Mobile-to-Host Latency Measurement

[English](mobile-latency-measurement.md) | [简体中文](zh-CN/mobile-latency-measurement.md)

> Last updated: 2026-12-15

Claims such as *"P2P direct preferred for lower latency"* require comparable measurements across three distinct network topologies rather than loopback tests on one machine:

| Scenario | Network Condition | Expected Behavior |
| --- | --- | --- |
| **A. Same LAN direct** | Phone and host on the same Wi-Fi | Fastest (~tens of ms connection setup) |
| **B. Cross-network direct** | Cellular + remote host with UDP hole-punching | Slower than LAN, still direct (no relay) |
| **C. Relay fallback** | Symmetric NAT or strict corporate firewall | Slowest; depends on iroh relay geography |

---

## 1. Live Path Transparency

The mobile task header and **Devices** view render the actual active transport and RTT reported by `RemoteClient.pathLabel()` (for example, `Direct · 12 ms` vs. `Relay · 68 ms`)—relayed traffic is never disguised as direct.

---

## 2. Running the `--measure` Harness

`pilot-mobile/bridge` includes a repeatable `--measure` harness that establishes `N` fresh connections against a host pairing ticket and calculates exact nearest-rank percentiles (`p50` and `p95` using `ceil(0.95 * n)` without interpolation; missing RTT observations remain `null`, never `0`).

> **Toolchain note**: Building `:bridge` requires **Java 21** (`pilot-mobile` Gradle toolchain).

**macOS / Linux:**

```sh
cd pilot-mobile
./gradlew :bridge:installDist
bridge/build/install/bridge/bin/bridge --measure <ticket> --samples 20 --label "A-LAN"
```

**Windows (PowerShell):**

```powershell
cd pilot-mobile
.\gradlew.bat :bridge:installDist
.\bridge\build\install\bridge\bin\bridge.bat --measure <ticket> --samples 20 --label "A-LAN"
```

### Example JSON Output

```json
{
  "label": "A-LAN",
  "path": "direct",
  "samples": 20,
  "connectMs": { "p50": 38, "p95": 61 },
  "firstByteMs": { "p50": 21, "p95": 44 },
  "rttMs": { "p50": 9, "p95": 14, "observed": 20 }
}
```

### Reporting Rules
- Never benchmark loopback endpoints on the same host and report them as "direct P2P".
- Always record device model, OS version, Wi-Fi/cellular band, geographic distance, and background traffic alongside the 20-sample JSON reports (`evaluation/MOBILE_LATENCY_<date>.md`).

---

## 3. Current Status

The `--measure` harness and exact nearest-rank percentile calculation are implemented and unit-tested (`LatencyMeasureTest`, 5 tests). Standardized three-topology physical field capture tables remain pending full multi-network real-device benchmark runs.

---

## Related Documentation

- [Mobile Approval End-to-End Demo](mobile-approval-demo.md) — End-to-end approval, disconnect, and receipt verification
- [Deployment & Operations](deployment-and-operations.md#4-android-mobile-companion-operations) — Configuring `PILOT_MOBILE_MODE` and custom `PILOT_MOBILE_RELAY`
- [Android & Mobile Bridge](../pilot-mobile/README.md) — Full Android companion build & bridge guide
