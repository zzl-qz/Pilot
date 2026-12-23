# 架构分层与工程治理

## Purpose

定义 Pilot 仓库的模块依赖方向、包级架构棘轮、单一真源协议与 SDK 生成流程、跨语言增量代码质量门禁，以及跨平台与 Git 分支协作治理基线，确保多模块与多端长期演进不发生依赖倒挂、契约漂移或质量退化。

## Requirements

### Requirement: 模块单向依赖与包级无环约束

Java 核心模块 MUST 严格遵守单向依赖方向 `pilot-kit ← pilot-core ← pilot-server`，禁止下层模块反向导入上层包；各业务包 MUST 按单一变化原因划分、保持包级依赖无环，且每个含源码的包 MUST 维护 `package-info.java` 职责声明。

#### Scenario: 下层模块反向依赖被质量门禁阻断

- **WHEN** 开发者在 `pilot-kit` 中导入 `com.pilot.core.*`，或在 `pilot-core` 中导入 `com.pilot.server.*`
- **THEN** `scripts/quality-gate.mjs` 的 `import-direction` 检查与 Maven 依赖边界 SHALL 判定失败并阻断合入

#### Scenario: 新增源码包缺少职责说明或引入包环

- **WHEN** 开发者在 `pilot-core` 或 `pilot-server` 新增 Java 包但未提供 `package-info.java`，或形成包级循环依赖
- **THEN** `PackageDependencyTest` SHALL 失败并指出违规包路径与依赖边

### Requirement: 单一真源协议与多端 SDK 生成

服务端 OpenAPI 文档、事件 Schema、前端生成类型以及 TypeScript/Python SDK MUST 以 `pilot-kit`、`pilot-core` 与 `pilot-server` 中的 Java 源码为唯一事实源，经 `node scripts/gen-schema.mjs` 生成，开发者 SHALL NOT 手工修改生成产物。

#### Scenario: 修改 Java 协议类型后校验契约新鲜度

- **WHEN** 开发者修改已暴露的 Java DTO、事件载荷或 `EventType` 定义后直接执行 `node scripts/gen-schema.mjs --check`
- **THEN** 校验脚本 SHALL 以非零状态退出并指出漂移的 `schema/`、`sdk/` 或 `*.generated.ts` 产物
- **AND** 重新执行 `node scripts/gen-schema.mjs` 后再次运行 `--check` SHALL 返回成功

### Requirement: 跨语言增量代码质量与格式门禁

所有代码变更 MUST 通过增量质量门禁 `node scripts/quality-gate.mjs`（拦截新增超 600 行单文件、TypeScript 显式 `any`、空 `catch` 静默吞异常、8 行及以上连续重复块、整段检查抑制与 UTF-8 BOM），Java 源码 MUST 同步通过 Spotless `3.11.0` 与 Checkstyle `14.4.0` 校验。

#### Scenario: 变更行引入坏味道时精准拦截而不阻塞存量

- **WHEN** 开发者在修改后的 Java 或 TypeScript 文件中新增空 `catch` 块、显式 `any` 或超过 600 行的新文件，并运行 `node scripts/quality-gate.mjs --changed`
- **THEN** 门禁 SHALL 以 `path:line [规则] 说明` 格式报告本次新增违例并退出非零状态
- **AND** 未触碰的历史存量文件债务 SHALL NOT 阻断本次独立修复

### Requirement: 跨平台兼容与 Git 分支治理

Web、桌面与后端能力 MUST 兼顾 Windows、macOS 与 Linux 三平台并使用标准跨平台接口，缺少原生能力时 SHALL 提供明确用户反馈与替代方案；Git 提交信息 MUST 使用中文并按功能点原子拆分，远端仓库 MUST 仅保留 `master`、`dev`、`S01` 三个分支。

#### Scenario: 浏览器缺少桌面原生能力时的优雅降级

- **WHEN** 用户在普通浏览器中触发仅桌面宿主具备的能力（如原生目录选择或本地剪贴板文件读取）
- **THEN** 前端 SHALL 通过能力检测识别当前运行环境并展示明确的替代操作提示
- **AND** 系统 SHALL NOT 静默失败或把纯路径文本误当成已添加附件

#### Scenario: 推送前校验分支与提交粒度

- **WHEN** 贡献者完成跨模块功能并准备提交与推送
- **THEN** 改动 SHALL 按独立功能点拆分为可独立验证的中文原子提交
- **AND** 贡献者 SHALL NOT 在远端创建或推送 `codex/*` 等临时分支
