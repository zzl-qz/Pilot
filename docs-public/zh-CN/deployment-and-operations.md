# 部署与运维指南

[English](../deployment-and-operations.md) | [简体中文](deployment-and-operations.md)

> 最后更新：2026-12-15

Pilot 面向单台个人开发工作站或自托管单用户主机运行，支持 **macOS**、**Windows** 与 **Linux**。本文涵盖 Web / 服务端、无头 CLI / 守护进程、Electron 桌面自包含包、Android 移动桥接、持久化与保留策略、备份与离线恢复回滚、可观测性以及安全升级流程。

---

## 1. 部署形态选择

| 形态 | 适用场景 | 启动入口 |
| --- | --- | --- |
| **源码启动器（Web + 桌面）** | 日常本地开发或紧跟 `master` 分支 | `bash start.sh`（macOS / Linux）· `.\start.cmd`（Windows） |
| **无头 CLI 与后台守护进程** | 终端工作流、CI 脚本或常驻无头工作站 | `node scripts/pilot-cli.mjs exec -p "..."` / `daemon start`（同时支持 ACP 执行桥接） |
| **三平台自包含桌面发行包** | 目标机器不预装 Java / Node 环境 | `node scripts/package-desktop-release.mjs --verify`（内嵌精简 JDK 25 `jlink` JRE + 服务端 + Electron） |
| **TLS 反向代理后的远程 Web** | 单用户远程浏览器访问（非多租户） | `PILOT_SECURITY_MODE=token` + `PILOT_SERVER_ADDRESS=127.0.0.1`，前置 Caddy / Nginx / Tailscale |
| **桌面宿主 + Android 伴侣客户端** | 手机远程查看进度并处理待审批项 | 在工作台启用 **连接手机**（`pilot-mobile` iroh 1.1.0 桥接） |

---

## 2. 运行 Web、CLI 与后台守护进程

### 轻量 CLI（`scripts/pilot-cli.mjs`）
Pilot 内置跨平台 Node 22 CLI，支持交互打开目录、无头执行任务与后台守护进程管理：

```sh
# 检查本机或远程 Pilot 服务健康状态
node scripts/pilot-cli.mjs status

# 直接在工作台中打开指定工作区目录
node scripts/pilot-cli.mjs open /path/to/repo

# 无头执行任务并流式输出进度（按任务结果返回退出码）
node scripts/pilot-cli.mjs exec -C /path/to/repo -p "运行单元测试并汇总失败项"

# 管理后台无头守护进程
node scripts/pilot-cli.mjs daemon start --port 9999 --data-dir /data/pilot
node scripts/pilot-cli.mjs daemon status
node scripts/pilot-cli.mjs daemon stop
```

在 Windows PowerShell 中传入 Windows 路径即可（例如 `-C C:\work\repo` 与 `--data-dir C:\PilotData`）。Pilot 还支持面向外部编辑器与 Agent 宿主的 **ACP 执行桥接**（`17aef691`），以及在服务端在线期间于隔离 Git worktree 中运行周期性或一次性定时任务：

![Pilot 定时任务与自动化工作台弹窗：展示任务状态、模型/推理控制与隔离 worktree 路径](../images/pilot-schedules-automation-desktop.png)
*定时任务与自动化工作台弹窗：管理周期性与一次性任务，支持逐任务模型与推理强度绑定、隔离 worktree 路径、基线提交及执行历史。*

### 手动构建服务端 JAR

**macOS / Linux：**
```sh
./mvnw -B -ntp -pl pilot-server -am -DskipTests package
```

**Windows（PowerShell）：**
```powershell
.\mvnw.cmd -B -ntp -pl pilot-server -am -DskipTests package
```

仅迭代 Java 后端时可附加 `-DskipFrontend=true` 跳过前端重建。在 Java 25 上直接运行打包好的 JAR 时，须附带 `--enable-native-access=ALL-UNNAMED`（`sqlite-jdbc` 加载本地库所需）：

```sh
java --enable-native-access=ALL-UNNAMED -jar pilot-server/target/pilot-server-*.jar
```

---

## 3. Electron 桌面端与自包含打包

- 独立启动桌面宿主以连接已运行的服务端：
  - macOS / Linux：`PILOT_URL=http://127.0.0.1:9999 npm --prefix pilot-desktop start`
  - Windows PowerShell：`$env:PILOT_URL="http://127.0.0.1:9999"; npm --prefix pilot-desktop start`
- 构建并校验三平台自包含发行包（精简 JDK 25 `jlink` 运行时 + 服务端 JAR + Electron + 移动桥接）：
  ```sh
  node scripts/package-desktop-release.mjs --verify
  ```
- **便携包数据目录说明**：便携发行包默认在包目录旁创建全新的 `.pilot/`。若希望复用既有历史数据，启动前设置 `PILOT_DATA_DIR` 指向原数据目录即可。
- 完整打包选项与宿主验收脚本（`node scripts/verify-desktop-host.mjs`）见[桌面端指南](../../pilot-desktop-tauri/README.md)与[自包含发行包构建脚本](../../scripts/package-desktop-release.mjs)。

---

## 4. Android 伴侣客户端与移动桥接运维

- **宿主托管桥接进程**：开启手机配对后，`MobileConnectionService` 自动拉起、看护并回收 iroh 1.1.0 桥接子进程。宿主机身份密钥与已授权手机记录保存在 `<dataDir>/mobile/`（单台宿主机最多授权 16 台设备）。
- **传输模式**：
  - `PILOT_MOBILE_MODE=auto` *（默认）*：优先端到端加密 QUIC P2P 直连，对称 NAT 等受限网络下自动回退至公共 iroh 中继；
  - `PILOT_MOBILE_MODE=direct`：完全禁用公共发现与公共中继；
  - `PILOT_MOBILE_RELAY=https://relay.example.com:443`：指定自建 iroh 中继地址（必须是 iroh 中继，非普通 HTTP 代理）。
- **平台兼容说明**：
  - 桥接组件支持 macOS Apple Silicon、Windows x64（`iroh_ffi.dll` 需安装 Microsoft Visual C++ x64 运行库）与 Linux x64 / ARM64；Intel macOS 与 Windows ARM64 缺少上游 iroh 原生库，启用时会明确报错提示。
  - 从源码构建桥接组件需要 **Java 21**：`node scripts/mobile.mjs build-bridge`（仅打包 Android APK 时才需要 Android SDK）。
  - APK 签名与移动端冒烟验证见 [Android 与移动连接](../../pilot-mobile/README.md)。

---

## 5. 持久化、保留策略与容量治理

- **SQLite WAL 模式**：`.pilot/pilot.db` 以 WAL 模式运行，保持事件序号单调递增，POSIX 权限默认 `0600`。**切勿在服务运行期间直接复制裸 `pilot.db` 文件**——请始终通过 Pilot 内置备份流程确保 WAL 静止并通过校验和验证。
- **保留与容量策略**（在 `application.yaml` 或环境变量中配置）：
  - `PILOT_RETENTION_SNAPSHOTS_MAX_MB=1024` *（默认）*：当 `.pilot/snapshots` 超出配额时自动回收最早的已完成运行快照，始终保留最新一轮与活跃运行；
  - `PILOT_RETENTION_DAYS=0` *（默认永久保留）*：设为正整数后每日清理超期事件、快照与 trace（保留会话记录本身）；
  - 细粒度窗口：`PILOT_RETENTION_BACKUPS_DAYS`、`PILOT_RETENTION_VALIDATION_DAYS` 与 `PILOT_RETENTION_ATTACHMENTS_DAYS`（仅清理已无关联会话的孤立附件）。

---

## 6. 备份、离线恢复与回滚

### 在线校验备份
随时可在 **设置 → 诊断** 中触发静止并带校验和核验的在线备份（也可停服后通过 `maintenance backup` 离线执行）。备份涵盖 `pilot.db`、附件、`mcp-trust.json` 以及可选的 `--workspace=<目录>` 归档。

### 离线维护命令行（`MaintenanceCli`）
维护命令在 **Spring Boot 初始化之前**执行，并获取 `.pilot-maintenance/` 独占锁。执行恢复或回滚前务必先停止运行中的 Pilot 服务。

```sh
# 1. 创建离线备份（可重复传入多个 --workspace）
java --enable-native-access=ALL-UNNAMED -jar pilot-server.jar \
  maintenance backup --data-dir=/path/to/.pilot --workspace=/path/to/repo

# 2. 预检备份完整性（只读预演，不做任何写入）
java --enable-native-access=ALL-UNNAMED -jar pilot-server.jar \
  maintenance restore --data-dir=/path/to/.pilot --backup=20261215-100000

# 3. 正式应用恢复（自动将原 DB 与 WAL 安全归档至维护目录）
java --enable-native-access=ALL-UNNAMED -jar pilot-server.jar \
  maintenance restore --data-dir=/path/to/.pilot --backup=20261215-100000 --apply

# 4. 恢复中途异常时执行回滚
java --enable-native-access=ALL-UNNAMED -jar pilot-server.jar \
  maintenance rollback --data-dir=/path/to/.pilot
```

`MaintenanceCli` 支持的高级参数：
- `--database=<文件>` 与 `--attachments=<目录>`：用于外置数据库或附件目录场景；
- `--workspace-map=<映射.json>`：将归档工作区迁移恢复到新宿主机的目标路径时使用。

---

## 7. 可观测性与诊断工具

| 入口 | 接口 / 工具 | 提供信息 |
| --- | --- | --- |
| **健康检查** | `GET /api/health` | 服务存活、存储健康、当前 `sandbox` 状态（`enabled`、`available`、`mode`、`enforcement`、`detail`、`repairHint`） |
| **指标与用量** | `GET /api/metrics`、`GET /api/usage` | 运行时计数器、模型 Token 与费用统计 |
| **实时诊断界面** | **设置 → 诊断** | 运行时形态（`classes` / `jar`）、`dataDir`、`tempDir`、沙箱状态、插件兼容性体检与备份入口 |
| **脱敏诊断包** | `GET /api/diagnostics/export?sessionId=...` | 经 `SecretScrubber` 递归脱敏的 JSON（`sanitized=true`），含环境摘要、最近 200 条事件、失败模型请求与启动恢复报告 |
| **CLI 诊断检查** | `node scripts/run-diagnostics.mjs --latest-failed`（或 `<runId\|sessionId> [--json]`） | 本机命令行诊断自检脚本，排查最近失败或指定会话/运行 |
| **只读长稳压测** | `node tools/soak-local.mjs --base http://127.0.0.1:9999 --seconds 30 --concurrency 4` | 对 health / sessions / projects / settings 执行只读压测并输出 p50/p95/p99 延迟 |

---

## 8. 安全升级步骤

将 Pilot 升级到新提交或新版本前，建议按以下四步操作：
1. **运行升级前兼容性体检**：打开 **设置 → 诊断 → 升级前体检**（`GET /api/maintenance/plugin-compat`），核验已安装技能、钩子与外部插件对新契约的兼容性；
2. **创建校验备份**：通过「设置 → 诊断」或 `maintenance backup` 生成一份完整备份；
3. **优雅停服并更新**：停止运行中的服务（优雅关停最多等待 `spring.lifecycle.timeout-per-shutdown-phase: 5s`），拉取并重新构建产物（若使用手机连接，同步执行 `node scripts/mobile.mjs build-bridge`），再重新启动；
4. **核对健康状态**：请求 `GET /api/health`，确认 SQLite 迁移与命令沙箱探测均回报正常。

---

## 相关文档

- [配置参考](configuration.md) — 环境变量、端口与 `.pilot/` 目录结构
- [可靠性：持久化、重启与长稳](reliability.md) — 崩溃恢复验证与长稳测试
- [安全与隐私](security.md#6-远程访问) — `PILOT_SECURITY_MODE=token` 反向代理安全加固
- [故障排查与 FAQ](troubleshooting.md) — 升级、恢复、移动桥接与沙箱故障排查
- [自包含发行包构建脚本](../../scripts/package-desktop-release.mjs) — 构建 macOS / Windows / Linux 自包含桌面包
