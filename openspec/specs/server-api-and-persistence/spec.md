# 服务端 API、持久化与安全边界

## Purpose

定义 `pilot-server`（Spring Boot `4.0.9`）的聚合快照与 SSE 游标续传协议、SQLite WAL 会话与快照持久化、工作区文件边界与 409 乐观锁原子写入，以及本机与远程访问鉴权守卫行为。

## Requirements

### Requirement: 聚合快照端点与非阻塞 SSE 游标续传

服务端 MUST 提供 `/api/workbench/snapshot` 与 `/api/sessions/{id}/snapshot` 聚合端点以避免前端切换会话时产生连接风暴，并通过单一非阻塞 SSE 通道按递增事件序列号推送实时状态与 `event:heartbeat` 心跳帧，支持基于游标的断线续传。

#### Scenario: 前端断线重连后按游标补齐遗漏事件

- **WHEN** 浏览器或桌面端因网络波动断开 SSE 连接，并携带上次已消费的事件序列号重新订阅会话事件流
- **THEN** `SessionHistoryController` SHALL 仅回放大于该游标的持久化事件并继续无缝推送实时帧
- **AND** 断线期间正在运行的后端 `AgentLoop` 任务 SHALL 继续执行而不被中断

### Requirement: SQLite WAL 持久化与运行快照一致性

项目、会话、消息、事件、任务目标、计划与模型配置 MUST 通过 `SqliteStore` 持久化至本地 SQLite WAL 数据库（`.pilot/pilot.db`），写文件前快照与工作区状态指纹 MUST 基于 SHA-256 记录以支撑审阅、检查点恢复与服务重启后的状态重建。

#### Scenario: 并发读写与异常重启后恢复会话状态

- **WHEN** 多个会话并发写入事件流或服务在任务运行中途异常退出后重新启动
- **THEN** SQLite WAL 模式与事务边界 SHALL 防止读写锁死并保证已提交事件与会话元数据完整可读
- **AND** 启动恢复流程 SHALL 清理失效运行槽位并将未正常结束的运行标记为可诊断/可恢复状态

### Requirement: 工作区文件边界校验与 409 乐观锁原子保存

所有会话与 IDE 文件读写接口（如 `POST /api/sessions/{id}/file/save` 与 `POST /api/workspace/file/save`）MUST 通过 `PathValidator` 严格限制在工作区根目录内，禁止修改工作区根目录、`.git` 与 `.pilot` 保护目录及二进制/超 512 KB 文件，并基于 `expectedHash`（SHA-256）执行乐观锁检测后使用 `FileTrees.writeAtomic` 原子落盘。

#### Scenario: 并发外部修改触发 409 冲突保护

- **WHEN** 前端提交文件保存请求且携带的 `expectedHash` 与磁盘当前文件内容的 SHA-256 不一致
- **THEN** `SessionFilesController` SHALL 拒绝覆盖并返回 HTTP `409 Conflict` 提示文件已被外部修改
- **AND** 磁盘原有文件内容 SHALL 保持完整不受破坏

#### Scenario: 越界路径或受保护目录写入被拒绝

- **WHEN** 请求尝试通过 `../`、符号链接逃逸工作区，或尝试编辑/删除 `.git`、`.pilot` 目录中的文件
- **THEN** `PathValidator` 与 `IdeFileOperations` SHALL 拒绝请求并返回 `4xx` 错误响应

### Requirement: 本机与远程访问安全守卫

`RemoteAccessFilter` MUST 默认仅允许本机回环访问并启用 `LocalControlGuard`；当开启 `pilot.security.mode=token` 允许远程访问时，系统 MUST 强制校验静态令牌、按设备签发的可撤销令牌或一次性 `/connect?code=...` 换取的 HttpOnly `PILOT_ACCESS` Cookie，并叠加来源校验与滑动窗口限流；所有出站集成 MUST 经 `EndpointSecurity` 屏蔽云元数据地址（如 `169.254.169.254`、`metadata.google.internal`）。

#### Scenario: 未认证远程请求与超频请求被拦截

- **WHEN** 远程客户端在未携带有效令牌或 Cookie 时请求 API，或在开启令牌模式后超出每分钟速率上限
- **THEN** `RemoteAccessFilter` SHALL 返回明确 JSON 拒绝响应（浏览器首页引导至无数据登录页）并记录访问审计日志

#### Scenario: 出站请求指向云元数据主机被阻止

- **WHEN** 外部模型、Webhook 或搜索集成配置指向 `169.254.169.254` 等链路本地或云元数据主机
- **THEN** `EndpointSecurity.isCloudMetadataUrl` SHALL 识别并阻断该目标以防止 SSRF 凭据泄露
