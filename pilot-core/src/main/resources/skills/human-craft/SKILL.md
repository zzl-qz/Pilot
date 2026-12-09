---
name: human-craft
description: 当需要写出高信噪比、好审阅、易维护的简洁代码，消除 AI 刻板八股文、过度抽象与常见工程隐患时使用。
command: /craft
argument-hint: "[目标文件、模块或重构范围]"
allowed-tools: read_file, search_text, code_symbol, code_diagnostics, edit_file, apply_patch, git_diff, run_command
---

# 高可读简洁编码与反过度抽象实战

目标：写出同事 30 秒就能看懂、敢接手、好调试的简洁代码——消灭空壳套娃、嵌套迷宫与常见工程隐患，而不是堆砌教科书式样板。

## 1. 核心原则（给人读，不是给教科书看）
- **30 秒可读**：打开入口函数，自顶向下扫一遍就能看懂「输入 → 校验 → 核心处理 → 返回」，无需反复猜意图。
- **线性数据流**：优先用卫语句在顶部拦掉非法输入与边界条件，让主流程贴左对齐、单向推进，避免层层 `if/else` 缩进。
- **最小跳转数**：能在一个内聚类或函数里讲清的逻辑，绝不硬拆成四五个只跳一次的透传文件；同一逻辑出现 3 次或强联动再抽函数，2 个模块共用再建新模块。

## 2. 五类硬性禁止清单（反八股 + 防踩坑）
1. **禁薄壳套娃**：禁止为单一实现硬造 `I*Service` + `*ServiceImpl` 对；禁止写不到 20 行纯透传的 `Adapter`、`Factory`、`Helper` 或空 `@Configuration` 配置类。
2. **禁嵌套迷宫与链式炫技**：控制流嵌套超过 3 层必须拍平或拆步；能用清晰循环一眼看懂的逻辑，禁止强写成多层 `stream` / `Optional` 嵌套；禁止在正文里堆砌全限定类名或无谓的多构造器重载。
3. **禁工程隐患写法**：
   - 禁业务代码残留 `System.out.println` / `printStackTrace` / 裸 `console.log`，统一使用项目日志器与占位符；
   - 禁全局静态可变状态容器（在 `static` 字段塞运行期状态或共享非线程安全 `HashMap`），共享状态改实例注入并用并发安全集合；
   - 禁字段注入（`@Autowired` / `@Resource` 挂字段隐藏依赖），改用构造器注入 `final` 字段；
   - 禁静默吞异常或抛无上下文裸 `RuntimeException`，抛出时必须保留根因与关键定位参数；
   - 禁集合/Map 返回 `null`（空结果一律返回不可变空集合）；
   - 禁未关闭流、通道与连接（必须用 `try-with-resources` / `AutoCloseable` / `finally` 收口）；
   - 禁手拼 `/` 或 `\` 路径分隔符（统一用 `Path.of(...).resolve(...)` / `path.join`），禁硬编码密钥、魔法状态字符串与 `*` 通配符导入。
4. **禁废话注释**：禁止逐行翻译代码或生成空 `@param` / `@return` 模板；注释只讲「为什么」——业务权衡、并发不变量、协议字节顺序或非显而易见的边界条件。
5. **禁单屏失控**：单函数尽量 ≤ 60 行、入参 ≤ 4 个（超限时聚合成明确语义对象）；严格只改任务所需范围，不顺手重排无关代码。

## 3. Java / TypeScript 正反对照速查
- **控制流拍平（Java）**
  - 坏：`if (req != null) { if (req.valid()) { if (!items.isEmpty()) { ... } } }`
  - 好：顶部卫语句早返回 `if (req == null || !req.valid() || items.isEmpty()) { return List.of(); }`，主干平铺。
- **异常与集合返回（Java）**
  - 坏：`catch (IOException e) { e.printStackTrace(); return null; }`
  - 好：`catch (IOException e) { log.warn("读取配置失败 path={}", path, e); return List.of(); }` 或附上下文抛出明确异常。
- **去空壳与依赖显式化（Java）**
  - 坏：单实现 `IOrderService` + `OrderServiceImpl` + `@Autowired OrderRepo repo;`
  - 好：单一具体类 `OrderService`，通过构造器注入 `private final OrderRepo repo;`。
- **清晰循环替代链式炫技（Java）**
  - 坏：`Optional.ofNullable(map.get(k)).map(v -> v.items().stream().filter(...).findFirst()).flatMap(Function.identity())`
  - 好：用清晰 `if` + `for` 循环与具名中间变量写出，单步可断点、报错行号明确。
- **资源闭环与跨平台路径（Java）**
  - 坏：`InputStream in = new FileInputStream(dir + "/" + name); return parse(in);`（泄漏句柄且硬编码分隔符）
  - 好：`Path file = dir.resolve(name); try (InputStream in = Files.newInputStream(file)) { return parse(in); }`
- **跨平台路径与具名状态（TypeScript）**
  - 坏：`const file = root + "/" + name; console.log(file); if (status === "2") ...`
  - 好：`const file = path.join(root, name);` + 具名联合类型/状态常量，无裸 `console.log`。

## 4. 精简与改造节奏
1. 先用 `read_file`、`code_symbol`、`search_text` 看清调用链与同模块约定，确认现有测试基线。
2. 先砍掉空壳抽象、深层嵌套与隐患红线，再逐项核对资源关闭、空集合返回、异常上下文与跨平台路径。
3. 改完立即运行 `code_diagnostics` 与 `run_command`（编译、静态检查与单测），并用 `git_diff` 通读补丁确认零无关噪音。

## 5. 30 秒 Review 导读模板（交付必填）
每次改动收尾，用 3 项简短说明帮审阅者一次看懂（不贴整屏重复代码）：
- **入口与主线**：`入口文件/函数` → 数据依次经哪 2–3 步得到结果；
- **关键边界与为何这样拆**：守住了哪些边界（空值/并发/资源/跨平台），以及为什么保持当前粒度、不拆更多抽象层；
- **验证结果**：实际跑过的构建、静态检查与单元测试命令及通过情况。
  - 示例：`OrderImporter.importCsv` 先校验文件存在，再用 `try-with-resources` 逐行解析并去重落库；因只有单一 CSV 格式，直接内聚在同类中不拆 `ParserFactory`；`mvn test -Dtest=OrderImporterTest` 全绿。

## 6. 交付前自检清单
- [ ] 无单实现空壳接口、≤ 20 行纯透传包装、空配置类或超过 3 层的深嵌套；
- [ ] 单函数一屏可读（≤ 60 行、≤ 4 参数），无难调试的多层 `stream` / `Optional` 炫技；
- [ ] 零 `System.out` / `printStackTrace` / 裸 `console.log`、零集合返回 `null`、零吞异常、零通配符导入与硬编码密钥；
- [ ] 流/连接/文件句柄均有关闭闭环，路径全走跨平台 API，注释只保留「为什么」；
- [ ] 已跑过真实构建、静态检查与单元测试，并附 30 秒 Review 导读。
