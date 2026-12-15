# 手机连电脑延迟测量

[English](../mobile-latency-measurement.md) | [简体中文](mobile-latency-measurement.md)

> 最后更新：2026-12-15

「*优先 P2P 直连以降低延迟*」这类表述需要依托三类不同网络拓扑的可比数据支撑，而不能用单机回环测试代替：

| 场景 | 网络条件 | 预期表现 |
| --- | --- | --- |
| **A. 同局域网直连** | 手机与电脑在同一 Wi-Fi | 最快（建连约几十毫秒级） |
| **B. 跨网络直连** | 蜂窝网络 + 远端电脑，UDP 打洞成功 | 慢于局域网，但仍走直连（不经中继） |
| **C. 中继回退** | 对称 NAT 或严格企业防火墙 | 最慢，取决于 iroh 中继节点地理位置 |

---

## 1. 实时链路透明展示

移动端任务页顶部与 **设备** 视图会直接展示由 `RemoteClient.pathLabel()` 上报的真实传输路径与 RTT（例如 `直连 · 12 ms` 或 `中继 · 68 ms`）——走中继的流量绝不会伪装为直连。

---

## 2. 运行 `--measure` 测量工具

`pilot-mobile/bridge` 内置可复现的 `--measure` 测量模式：针对宿主机配对票据连续建立 `N` 次全新连接，并按精确最近秩法计算分位数（`p50` 与 `p95 = ceil(0.95 * n)`，不做插值；缺失 RTT 观测值保持 `null`，绝不填 `0`）。

> **工具链提示**：构建 `:bridge` 需要 **Java 21**（`pilot-mobile` Gradle 工具链）。

**macOS / Linux：**

```sh
cd pilot-mobile
./gradlew :bridge:installDist
bridge/build/install/bridge/bin/bridge --measure <ticket> --samples 20 --label "A-LAN"
```

**Windows（PowerShell）：**

```powershell
cd pilot-mobile
.\gradlew.bat :bridge:installDist
.\bridge\build\install\bridge\bin\bridge.bat --measure <ticket> --samples 20 --label "A-LAN"
```

### JSON 输出示例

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

### 报告记录规范
- 切勿在同一台机器上测试回环端点并宣称为「P2P 直连」。
- 将 20 样本 JSON 结果归档到 `evaluation/MOBILE_LATENCY_<date>.md` 时，务必同步记录机型、系统版本、Wi-Fi/蜂窝频段、两地地理距离及背景流量情况。

---

## 3. 当前状态

`--measure` 测量工具与精确最近秩分位计算均已实现并通过单元测试（`LatencyMeasureTest`，5 项测试）。三类网络拓扑的标准化物理实机采集表仍在待补齐的多网络真机基准测试队列中。

---

## 相关文档

- [手机审批端到端演示](mobile-approval-demo.md) — 审批、断网核对与幂等回执端到端验证
- [部署与运维指南](deployment-and-operations.md#4-android-伴侣客户端与移动桥接运维) — 配置 `PILOT_MOBILE_MODE` 与自建 `PILOT_MOBILE_RELAY`
- [Android 与移动连接](../../pilot-mobile/README.md) — 完整 Android 伴侣构建与桥接指南
