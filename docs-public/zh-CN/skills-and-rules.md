# 技能、规则与斜杠命令

[English](../skills-and-rules.md) | [简体中文](skills-and-rules.md)

> 最后更新：2026-12-15

Pilot 将 **项目规则（Project Rules）**（仓库编码规范与约束）、**长期记忆（Long-Term Memory）**（沉淀在 `MEMORY.md` 的持久事实）与 **技能（Skills）**（封装为 Markdown + 可选参考资料/脚本的可复用工程流程）清晰分离。三者均作用于提示词层——**任何规则、记忆或技能都无法绕过工具权限、`CommandRiskGuard` 红线或 OS 命令沙箱。**

---

## 1. 项目规则（`AGENTS.md` 与作用域规则）

项目规则由 `ProjectRuleLoader` 按严格的工作区根目录边界加载：

- **工作区根 `AGENTS.md`**：仅读取 `<workspace>/AGENTS.md` 作为基础项目规则文件；忽略工作区外父目录、用户家目录或任意其他文件名，确保仓库自包含、可移植。
- **`@import` 展开**：`AGENTS.md` 支持 `@import path/to/file.md` 或 `@relative/file.md`（限 `.md`/`.txt`、最多嵌套 3 层、严格约束在工作区根内并带循环引用检测）。
- **Glob 作用域规则（`.pilot/rules/`）**：未声明 `globs` 的规则加载到基础指令中；声明了 `globs` 的规则仅在当前轮次触及匹配路径时按需注入（单次作用域注入上限 12,000 字符）。
- **Monorepo 子目录 `AGENTS.md`**：当任务涉及带有独立 `AGENTS.md` 的子目录时，Pilot 自动按需加载该子目录规则。
- **独立记忆通道**：`MEMORY.md` 走独立记忆预算（与项目规则隔离，避免长期事实挤占编码规范）。Agent 调用 `remember` 仅写入待审草稿，不会静默覆盖正式记忆。

---

## 2. 三层技能来源与覆盖优先级

技能是纯文件包（`SKILL.md` + 可选 `references/` 与 `scripts/`）。技能发现严格遵循以下从高到低的覆盖优先级：

```text
PROJECT  >  USER（Pilot 自有目录 > 外部兼容目录）  >  BUILTIN
```

当多个来源定义同名技能时，高优先级来源自动遮蔽低优先级来源；斜杠命令冲突时，内置技能自动让位。

| 作用域 | 扫描位置 | 默认目录注入方式 |
| --- | --- | --- |
| **`PROJECT`** | `<workspace>/.pilot/skills` 及兼容项目目录：`.agent/skills`、`.agents/skills`、`.claude/skills`、`.cursor/skills` | 主动注入目录（`eager = true`） |
| **`USER`** | 1. Pilot 用户目录（`pilot.skills.user-dir` > `PILOT_SKILLS_DIR` > `<dataDir>/skills`）<br>2. 外部兼容用户目录（`PILOT_SKILLS_DISCOVER_USER_COMPAT=true` 时，默认开启）：`~/.agents/skills`、`~/.agent/skills`、`~/.claude/skills`、`~/.cursor/skills` | 主动注入目录（`eager = true`） |
| **`BUILTIN`** | 随包内置索引（`pilot-core/src/main/resources/skills/index.txt`，共 25 项技能） | 按需检索（`eager = false`），除非 frontmatter 声明 `eager: true` 或被用户置顶 |

已启用的插件包（`PluginBundleService`）也会将其 `skills/` 目录自动并入 `PROJECT`（工作区级）或 `USER` 作用域。

### 外部兼容目录安全边界
- Pilot 自有用户目录（`<dataDir>/skills` 或 `PILOT_SKILLS_DIR`）优先级高于外部兼容目录（`~/.agents/skills`、`~/.claude/skills` 等）；
- 在 Pilot 界面中卸载技能**绝不会删除**外部兼容目录中的文件；
- 如需完全隔离、仅扫描 Pilot 自身目录，可设置 `PILOT_SKILLS_DISCOVER_USER_COMPAT=false`（单元测试中亦默认关闭以确保确定性）。

---

## 3. 内置技能目录（25 项技能）

Pilot 随包内置 **25 项精选技能**，登记于 [`pilot-core/src/main/resources/skills/index.txt`](../../pilot-core/src/main/resources/skills/index.txt)（2026 年 12 月新增 `ego-browser` 与 6 项通用工程/调研技能，并对 `human-craft` 实施按需规则拆分以保持基础提示词精简）：

| 分类 | 内置技能 |
| --- | --- |
| **工程质量与审查** | `code-review`、`bug-triage`、`refactor-check`、`security-audit`、`test-design`、`perf-profile`、`a11y-polish`、`release-readiness` |
| **架构设计与规划** | `repo-architect`、`architect-mentor`、`api-design`、`plan-interview`、`deep-boost`、`git-workflow` |
| **协作与多智能体** | `parallel-teamwork`、`swarm`、`pair-mentor`、`lesson-learn` |
| **浏览器、界面、文档与调研** | `ego-browser`（`/ego-browser`）、`frontend-craft`、`interactive-canvas`、`document-studio`、`data-analysis`、`deep-research`、`human-craft` |

可在 **设置 → 技能** 中管理每个技能的启用与置顶状态（由 `SkillPreferencesStore` 原子写入 `<dataDir>/skills-prefs.json`），生效优先级如下：

```text
用户禁用  >  用户置顶  >  用户取消置顶  >  frontmatter eager 默认值
```

内置技能不可删除，仅支持禁用或取消置顶。

---

## 4. 三级渐进式披露

即便安装了数十个技能，Pilot 也通过三级渐进式披露（`SkillCatalog`、`SkillService`、`UseSkillTool`）保持系统提示词精炼，减少对 Prompt Caching 前缀的扰动：

```mermaid
flowchart LR
    L1["一级：系统提示词索引 (eager 技能仅占单行 name + description + /command)"] -->|"命中触发条件或 /command"| L2["二级：按需加载 SKILL.md 正文 (上限 2,000 行 / 128 KB)"]
    L2 -->|"需要详细参考或脚本"| L3["三级：use_skill(name, file) 按需读取 references/ 或 scripts/"]
```

1. **一级（目录索引）**：`eager` 与已置顶技能各占单行摘要（`name + description + /command`）；其余按需内置技能折叠为一条统一提示（`use_skill(query="...")`）。
2. **二级（技能正文）**：通过 `/command` 或 `use_skill(name="...")` 触发时才加载正文，硬上限为 **2,000 行 / 128 KB**。
3. **三级（参考资料与脚本）**：正文末尾列出 `references/` 与 `scripts/` 文件清单，Agent 通过 `use_skill(name="...", file="...")` 逐个读取，路径经 `toRealPath()` 严格限定在技能目录内（拦截 `..` 穿越、二进制文件与符号链接越界）。
4. **压缩存活保护**：`ContextCompactor` 在一/二级裁剪阶段自动保护当前生效的 `use_skill` 返回内容，防止长任务中途丢失技能规范。

---

## 5. 斜杠命令与 `/<name>` 回落唤起

在输入框输入 `/` 会同时列出内置模式命令（`/plan`、`/goal`、`/review`、`/browser`、`/ego-browser`、`/teamwork`、`/swarm`、`/pipeline`、`/grill-me`、`/boost`、`/btw`、`/effort`、`/compact`、`/schedule`）、快捷指令（`/test`、`/fix`、`/run`、`/explain`）以及所有已启用技能：

- **显式 `command` 字段**：在 frontmatter 中声明 `command: /my-skill` 的技能以该命令注册。
- **自动 `/<name>` 回落**：未显式声明 `command` 的外部或用户技能会自动回落为 `/<name>` 供输入框直接唤起，同时自动避让内置系统保留命令，避免劫持核心模式。
- **输入框内联徽章**：选中的模式与技能会以可删除的内联徽章呈现在输入框内，与附件徽章并列。
- **自动切至 `act` 模式**：选中 `/ego-browser` 或 `ego-browser` 技能时，输入栏会自动切入 `act` 执行模式，无需手动切换。

![Pilot 输入框斜杠命令与技能菜单：高亮 /ego-browser 与已附带文件徽章](../images/pilot-skills-composer-desktop.png)
*输入框 `/` 弹层高亮显示已安装技能中的 `/ego-browser`，同列展示 `/design-review`、`/spring-audit`、`/release-check`、`/boost`、按需渐进式 `/swarm` 与 `/pipeline` 提示，以及已附带的草稿文件徽章（`checkout-qa-plan.md`）。*

---

## 6. 编写自定义技能

在 `<workspace>/.pilot/skills/my-audit/SKILL.md`（项目级）或 `<dataDir>/skills/my-audit/SKILL.md`（个人用户级）中创建技能文件：

```markdown
---
name: my-audit
description: 审计 REST 控制器的入参校验与错误状态码一致性。
command: /my-audit
argument-hint: "[控制器或模块路径]"
requires: tool.read_file@1, tool.search_text@1
requires-optional: tool.run_command@1
eager: false
---

# REST 入参审计清单

1. 在 `pilot-server/src/main/java` 中定位目标控制器。
2. 检查请求记录类的边界校验与确定性 4xx 返回码。
3. 如存在参考文件，通过 `use_skill(name="my-audit", file="references/checklist.md")` 读取。
```

### Frontmatter 字段与 Fail-Closed 校验
- **`name`**：小写标识符，匹配 `^[a-z][a-z0-9_-]{0,63}$`（缺省时取目录名）。
- **`description`** *（必填）*：一级目录与输入框自动补全展示的精炼触发描述。
- **`command`** *（可选）*：斜杠命令触发词；缺省时外部技能自动回落至 `/<name>`。
- **`argument-hint`** *（可选）*：输入框中紧随命令展示的参数占位提示。
- **`allowed-tools`** *（可选）*：优先推荐的工具提示（绝不扩大实际用户权限）。
- **`requires` / `requires-optional`** *（可选）*：针对 `Contracts.java` 校验的版本化能力契约（见[插件契约](plugin-contracts.md)）。
- **Fail-Closed + 显式可见**：YAML 格式错误、缺少 `description`、文件超限（> 2,000 行 / 128 KB）或 `requires` 契约不满足的技能不会进入模型目录，并会明确显示在 `SkillCatalog.invalid()` 与 **设置 → 技能** 中。

---

## 相关文档

- [插件契约](plugin-contracts.md) — 版本化 `requires` 契约与升级前体检
- [功能与工作台指南](user-guide.md#斜杠命令与输入框内联徽章) — 工作台完整斜杠命令速查
- [浏览器自动化与 Ego Lite](browser-automation.md) — 内置 `ego-browser` 技能如何定向路由至 Ego Lite
- [配置参考](configuration.md) — `PILOT_SKILLS_DIR` 与 `PILOT_SKILLS_DISCOVER_USER_COMPAT`
