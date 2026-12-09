---
name: human-craft
description: 当需要写出高信噪比、好审阅、易维护的简洁代码，或按严格工程红线批量体检修复过度抽象、并发与资源隐患时使用。
command: /craft
argument-hint: "[目标文件、模块或重构范围]"
allowed-tools: read_file, search_text, code_symbol, code_diagnostics, edit_file, apply_patch, git_diff, run_command, remember
---

# 高可读简洁编码与反过度抽象实战

目标：写出同事 30 秒就能看懂、敢接手、好调试的简洁代码——消灭空壳套娃、嵌套迷宫与常见工程隐患，而不是堆砌教科书式样板。

## 1. 核心原则（给人读，不是给教科书看）
- **30 秒可读**：打开入口函数，自顶向下扫一遍就能看懂「输入 → 校验 → 核心处理 → 返回」，无需反复猜意图。
- **卫语句开路、线性推进**：在函数顶部先拦非法入参、空状态与边界条件，让正常主线贴左对齐推进；在目标仓库格式化与 Checkstyle 允许省略大括号时，极简短单句可写成单行 `if (!ready) return;`，条件较长、带注释或项目强制大括号时保留大括号。
- **语义化断言与克制抽象**：优先沿用项目断言工具表达业务不变量，同一逻辑出现 3 次或强联动再抽函数，2 个模块共用再建新模块，不为单处判断或不到 20 行透传硬造包装层。

## 2. 硬性禁止清单（反八股 + 防踩坑）
1. **禁薄壳套娃**：禁止为单一本地实现硬造 `I*Service` + `*ServiceImpl` 对（除非确有多实现或 RPC/SPI 契约）；禁止写不到 20 行纯透传的 `Adapter`、`Factory`、`Helper` 或空 `@Configuration` 配置类。
2. **禁嵌套迷宫与链式炫技**：控制流嵌套超过 3 层必须拍平或拆步；能用清晰循环一眼看懂的逻辑，禁止强写成多层 `stream` / `Optional` 嵌套；禁止正文堆砌全限定类名或无谓的多构造器重载。
3. **禁并发、状态与资源隐患**：
   - 禁全局静态可变状态容器（在 `static` 字段塞运行期组件或非线程安全 `HashMap`），共享状态走实例注入并用 `ConcurrentHashMap` 等并发容器；
   - 禁字段注入（`@Autowired` / `@Resource` 挂字段隐藏依赖），默认构造器注入 `private final` 字段；
   - 禁捕获 `InterruptedException` 后吞掉不复位（必须调用 `Thread.currentThread().interrupt()`）；自建线程池必须明确命名并设守护态，调度池开启 `setRemoveOnCancelPolicy(true)`，队列与限流容器设明确上限；
   - 禁未关闭的流、通道、句柄或执行器，必须由 `try-with-resources` 或 `AutoCloseable` 闭环释放。
4. **禁日志、异常、返回值与依赖红线**：
   - 禁业务代码残留 `System.out.println` / `printStackTrace` / 裸 `console.log`，统一走项目日志器与 `{}` 占位符；
   - 禁静默吞异常或抛无上下文裸 `RuntimeException`，抛出时保留根因与关键定位参数；
   - 禁集合/Map 方法返回 `null`（空结果返回不可变空集合如 `List.of()`、`Map.of()`；若需区分“缺失”与“空集合”，改用 `Optional`）；
   - 禁手拼 `/` 或 `\` 路径分隔符（统一 `Path.of(...).resolve(...)` / `path.join`），禁硬编码密钥与魔法状态值，禁 `*` 通配符导入，同一项目禁混用多套 JSON 库并禁用 Fastjson 1.x。
5. **禁废话注释与单屏失控**：
   - 禁复述代码或方法名的废话注释与空 `@param` / `@return` 模板；注释只讲「为什么」——业务权衡、刻意不加缓存的原因、并发二次检查、协议字节顺序或跨平台差异；
   - 单函数尽量 ≤ 60 行、入参 ≤ 4 个（超限聚合成明确语义对象）；严守目标仓库缩进与导入排序规范，不顺手改无关文件。

## 3. Java / TypeScript 正反对照速查
- **控制流拍平（Java）**
  - 坏：`if (req != null) { if (req.valid()) { if (!items.isEmpty()) { ... } } }`
  - 好：顶部卫语句早返回 `if (req == null || !req.valid() || items.isEmpty()) { return List.of(); }`，主干平铺。
- **异常、中断与集合返回（Java）**
  - 坏：`catch (Exception ignored) { return null; }`
  - 好：单独 `catch (InterruptedException e) { Thread.currentThread().interrupt(); }`，其他异常带上下文记 `log.warn("读取失败 path={}", path, e)`，空结果返回 `List.of()` 或 `Optional.empty()`。
- **去空壳与显式依赖（Java）**
  - 坏：单实现 `IOrderService` + `OrderServiceImpl` + `@Resource OrderRepo repo;`
  - 好：单一具体类 `OrderService`，构造器注入 `private final OrderRepo repo;`。
- **清晰循环替代链式炫技（Java）**
  - 坏：`Optional.ofNullable(map.get(k)).map(v -> v.items().stream().filter(...).findFirst()).flatMap(Function.identity())`
  - 好：用清晰 `if` + `for` 循环与具名中间变量写出，单步可断点、报错行号明确。
- **资源闭环与跨平台路径（Java / TS）**
  - 坏：`new FileInputStream(dir + "/" + name)` 或 `root + "/" + name; console.log(file)`
  - 好：Java 用 `Path file = dir.resolve(name); try (InputStream in = Files.newInputStream(file)) { ... }`；TS 用 `path.join(root, name)` 与具名联合类型。

## 4. 分级体检与改造节奏
1. **先摸底并按风险分级**：通读目标范围与调用链，将实锤违例分为三档，只改有明确证据的模块：
   - **P0 正确性 / 并发与资源隐患**（句柄泄漏、竞态、吞中断/吞错、集合返 `null` 致 NPE、跨平台路径错误）；
   - **P1 工程红线**（静态可变容器、字段注入、`System.out`、硬编码敏感值/魔法值、混用 JSON 库）；
   - **P2 过度抽象与可读性**（单实现空壳接口、≤ 20 行薄壳包装、深嵌套/链式炫技、超长函数、废话注释）。
2. **小步修复、步步实测**：每修完一组立即跑 `code_diagnostics` 与真实构建、静态检查（Spotless / Checkstyle / `tsc`）和单元测试，并用 `git_diff` 通读补丁确认零无关噪音。
3. **坑点沉淀**：若本次排查提炼出值得跨会话长期防复发的团队规范，用 `remember` 提交候选记忆，由用户确认后生效。

## 5. 30 秒 Review 导读模板（交付必填）
每次改动收尾，用 3 项简短说明帮审阅者一次看懂（不贴整屏重复代码）：
- **入口与主线**：`入口文件/函数` → 数据依次经哪 2–3 步得到结果；
- **关键边界与为何这样拆**：守住了哪些边界（空值/并发/资源/跨平台），以及为什么保持当前粒度、不拆更多抽象层；
- **验证结果**：实际跑过的构建、静态检查与单元测试命令及通过情况。

## 6. 交付前自检清单
- [ ] 无单实现空壳接口、≤ 20 行纯透传包装、空配置类或超过 3 层的深嵌套；
- [ ] 单函数一屏可读（≤ 60 行、≤ 4 参数），无难调试的多层 `stream` / `Optional` 炫技；
- [ ] 零 `System.out` / `printStackTrace` / 裸 `console.log`、零集合返 `null`、零吞中断/吞异常、零通配符导入、零混用旧 JSON 库与硬编码密钥；
- [ ] 流/连接/线程池均有关闭闭环与命名守护态，路径全走跨平台 API，注释只保留「为什么」；
- [ ] 已跑过真实构建、静态检查与单元测试，并附 30 秒 Review 导读。
