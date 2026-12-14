# Java / Spring 编码细则与禁止写法

## 专属红线
- **依赖与反样板**：单一实现直接用具体类 + 构造器注入 `private final` 字段；`[禁止]` 无多实现硬造 `I*Service`/`*ServiceImpl`、`@Autowired`/`@Resource` 字段注入、空 `@Configuration` 类。
- **并发与中断**：`[禁止]` 吞掉 `InterruptedException`（必须单独捕获并调用 `Thread.currentThread().interrupt()`）；`[禁止]` `static` 字段存放可变 `HashMap`/运行期组件；自建线程池必须命名、设守护态并配有界队列，调度池启用 `setRemoveOnCancelPolicy(true)`。
- **资源、精度与日志**：流/通道/执行器用 `try-with-resources` 或 `AutoCloseable` 闭环释放；金额用 `new BigDecimal("12.34")`（`[禁止]` `new BigDecimal(double)` 与 `float/double`）；路径用 `Path.of(...).resolve(...)`；统一用 SLF4J `{}` 占位符，`[禁止]` `System.out.println`/`printStackTrace`/通配符 `*` 导入/Fastjson 1.x 及同仓混用多套 JSON 库。
- **返回值与可读性**：集合/Map 空结果返回 `List.of()`/`Map.of()`；能用清晰 `for` + 具名中间变量一眼看懂的逻辑，`[禁止]` 写成多层嵌套 `stream`/`Optional` 炫技。

## 正反速查
- **中断与异常**：
  - 坏：`catch (Exception ignored) { return null; }`
  - 好：单独 `catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new IllegalStateException("任务中断", e); }`；可降级失败带上下文记 `log.warn("读取失败 path={}", path, e)` 并返回 `List.of()` 或 `Optional.empty()`。
- **去空壳与资源闭环**：
  - 坏：`new FileInputStream(dir + "/" + name)` 或 `IOrderService` + `OrderServiceImpl` + `@Resource`
  - 好：`try (InputStream in = Files.newInputStream(dir.resolve(name))) { ... }`；具体类 `OrderService(OrderRepo repo)` 构造器注入。
