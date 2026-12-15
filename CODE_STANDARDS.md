# Pilot 代码整洁度硬性规范（CODE_STANDARDS）

> **规范版本**：`v1.1`  
> **适用范围**：本仓库全部**新建及显式重构**的生产代码（Java 25 / TypeScript / React TSX / Node `.mjs` / Kotlin / CSS / Python）。自动生成文件（`*.generated.*`）仅豁免体积限制，且顶部须带 `AUTO-GENERATED` 标记。  
> **存量与增量边界**：仓库中历史演进遗留的存量文件按**增量门禁**演进（由 CI `node scripts/quality-gate.mjs --base <sha>` 只拦截本次改动新增的坏味道，不要求在一次小修复中顺手重写无关旧文件）；新增/重构模块优先对齐本规范与内置 [human-craft](pilot-core/src/main/resources/skills/human-craft/SKILL.md) 编码红线。  
> **核心理念**：代码首先写给**人类（刚入行的程序员在 5 分钟内能顺畅读懂）**，其次才给机器执行。**命名直白不绕弯，函数短小像目录，错误清晰带证据。**

---

## 0. 文件头强制声明

凡新建或按本规范重构的**每一个源码文件**，首行必须包含以下规范声明（兼容首行 shebang；`scripts/clean-code-rules.mjs` 当前按精确字面量 `已遵守 Clean Code 规范版本：v1.0` 校验）：

```java
// 已遵守 Clean Code 规范版本：v1.0
```

```ts
// 已遵守 Clean Code 规范版本：v1.0
```

```css
/* 已遵守 Clean Code 规范版本：v1.0 */
```

```python
# 已遵守 Clean Code 规范版本：v1.0
```

---

## 1. 铁律一：命名规范与禁令

### 1.1 禁止无意义缩写

严禁在变量、参数、字段、函数、类名中使用截断式或有歧义的缩写，包括但不限于：
`svc`、`mgr`、`hdl`、`ctx`、`cfg`、`req`、`res`、`msg`、`btn`、`err`、`tmp`、`val`、`idx`、`len`、`str`、`obj`、`arr`、`fn`、`cb`、`el`、`doc`、`win`、`nav`、`pos`、`seq`、`sb`、`opts`、`ws`、`dl`、`disp`、`perm`、`repl`、`col`、`num`、`buf`。

**唯一允许的行业公认专有名词白名单**（须作为完整词根且无歧义）：
`id`、`url`、`uri`、`http`、`json`、`html`、`css`、`sql`、`api`、`sdk`、`cli`、`ast`、`lsp`、`git`、`diff`、`sse`、`eof`、`utf8`、`sha256`、`os`、`io`、`ip`、`pid`、`uid`、`dom`、`ime`、`ui`。
React `useRef` 句柄禁止裸写 `ref`，须带清晰前缀（如 `scrollContainerRef`）。

### 1.2 禁止拼音命名

严禁任何汉语拼音或中英混拼标识符（如 `yonghu`、`wenjian`、`shujuList`）。统一使用直白、准确的日常英文单词。

### 1.3 禁止单字母变量（仅循环索引 `i` 例外）

- **唯一例外**：标准计数型 `for` 循环的索引变量 `i`。
- 嵌套循环的 `j`/`k`、`catch (IOException e)`、Lambda 参数 `(s) -> ...`、独立局部变量与参数**一律禁止单字母**，须写清语义全称（如 `rowIndex`、`ioError`、`state`、`filePath`）。

### 1.4 函数名必须包含动词

所有非组件函数/方法必须以明确动词表达动作（如 `calculateTotalPrice`、`resolveWorkspaceRoot`、`parseLineAnchor`，禁止 `price`、`workspaceRoot`、`lineAnchor`）。
- React 组件使用 PascalCase 名词，自定义 Hook 以 `use` + 明确动作/状态开头，事件回调以 `handle` / `on` + 动作开头。
- 仅 Java `record` 语言自动生成的组件访问器除外。

### 1.5 布尔变量与判定函数必须以 `is` / `has` / `can` 开头

- 所有内部布尔变量、字段、参数、状态键和返回 `boolean` 的方法必须以 `is` / `has` / `can` 开头（如 `isRunning`、`hasUnsavedChanges`、`canWriteWorkspace`）。
- 历史对外 JSON 契约如不含前缀，仅在序列化边缘通过 `@JsonProperty` 映射，内部一律使用规范名。
- 禁止双重否定命名（如禁止 `isNotDisabled`）。

### 1.6 平白直给原则

禁止晦涩学院派长名（如 `AbstractExecutionOrchestrationPolicyResolverProxy`），优先 1–3 个直白词（如 `CodeIndex`、`CodeGraph`、`AnchoredPatch`、`EditTransaction`、`RunLedger`、`VerifyAdapter`、`ReviewGate`）。

---

## 2. 铁律二：尺寸上限（超限即视为设计失败）

| 指标 | 硬性红线 | 统计口径 |
| :--- | :---: | :--- |
| **单个函数 / 方法行数** | **≤ 20 行** | 签名首行到闭合 `}` 行的有效代码行数（不含空行与纯注释行，禁止把多条语句挤在同一行作弊） |
| **单个源码文件行数** | **≤ 300 行** | 文件物理总行数（含导入、声明、注释与空行）；CSS 文件同样受 ≤ 300 行约束 |
| **函数参数个数** | **≤ 4 个** | 超过 4 个须封装为具名参数对象 / Java `record` / TS `interface` |
| **最大嵌套深度** | **≤ 2 层** | 优先卫语句早返回，禁止深层嵌套 |
| **单行字符宽度** | **≤ 120 列** | 配合 Spotless / 自动格式化 |
| **嵌套三元表达式** | **0 处** | 全面禁止 |

严禁为了卡在 20 行内而删除必要换行、合并语句或拆出无业务含义的 `step1`/`step2`。

---

## 3. 铁律三：注释规则（只写“为什么”，公开函数必带示例）

- **禁止**解释“这行代码做了什么”（What 注释）、无理由 `/* 忽略 */`、步骤标题注释与被注释掉的死代码。
- **只允许**注释“为什么这样做”（Why 注释）：业务原因、边界约束、外部系统怪癖、并发与性能取舍。
- **所有公开函数 / 导出函数 / 公开 API** 必须包含：
  1. 一句话用途说明；
  2. **至少一个调用示例**（Javadoc `{@code ...}` 或 JSDoc `@example`）。

---

## 4. 铁律四：错误处理（零静默吞异常 + 诊断信息完整）

- **严禁**：业务链路中的空 `catch`、裸 `except:`、Promise `.catch(() => {})` / `.catch(() => null/false/[])`。
- **严禁**：吞掉 JVM `Error`（如 `OutOfMemoryError`/`StackOverflowError`）；严禁在核心安全/审查链路把异常静默当成 `PASS`；严禁捕获 `InterruptedException` 后不调用 `Thread.currentThread().interrupt()` 恢复中断标志。
- **显式白名单（仅限非核心收尾/预期格式探测）**：关闭已结束流/进程句柄或解析可选格式回退时，若确实无需上报，必须捕获**最具体异常类型**并紧跟一句说明原因的注释（如 `// 进程已退出，读端关闭属正常收尾`），禁止用宽泛 `Exception` 一把吞。
- **预期可降级失败**：必须捕获最具体异常 + 记录带上下文与原始 `cause` 的结构化日志 + 返回显式降级结果对象。
- **错误信息格式强制要求**：必须同时包含**实际出错的值**（脱敏后）与**期望的形状 / 范围 / 类型**。

---

## 5. 校验与审查机制

- **Clean Code 逐文件校验**：`node scripts/clean-code-check.mjs <file...>` 对新建/重构文件逐条校验文件头、体积、函数长度、吞异常、命名禁令与公开函数示例。
- **变更行质量门禁（对齐 CI）**：`node scripts/quality-gate.mjs --base HEAD~1` 与 `node scripts/quality-sync.mjs` 校验本次变更未引入新的 Checkstyle / `.mjs` 质量违例，并确保规则目录与生成配置保持同步。
- **Java 格式校验**：`sh mvnw -pl pilot-kit,pilot-core,pilot-server spotless:check`（自动修复用 `spotless:apply`，配置位于 `config/java/alibaba-eclipse.xml`）。
- **人工 / 对抗性审查**：复杂重构完成后从 **可读性（5 分钟看懂）/ 架构一致性 / 可测试性** 三维度核对，再合入主线。详见 [CONTRIBUTING.md](CONTRIBUTING.md) 与 [ONBOARDING.md](ONBOARDING.md)。
