# Python / Go 编码细则与禁止写法

## Python 红线
- **默认参数与异常**：`[禁止]` 可变默认参数（`def f(items=[])` 改用 `items: list[str] | None = None`）；`[禁止]` 裸 `except:` 或 `except Exception: pass`，保留根因用 `raise DomainError(...) from err`。
- **资源、路径与安全**：文件/锁/会话统一 `with` / `async with`；路径用 `pathlib.Path`，金额用 `Decimal("0.01")`；`subprocess.run` 传参数列表，`[禁止]` `shell=True` 拼接外部输入；`[禁止]` 在 `async` 事件循环中直接跑阻塞 I/O 或 `time.sleep`。
- **类型与输出**：模块边界与公开函数补齐类型注解（`dataclass`/`TypedDict`）；业务日志用 `logging` 占位符，`[禁止]` 残留 `print()`。

## Go 红线
- **错误与上下文**：`[禁止]` 无理由忽略错误（`_ = fn()`）；用 `fmt.Errorf("load user %s: %w", id, err)` 包装上下文以便 `errors.Is`/`errors.As` 判断；跨 I/O 函数首参透传 `ctx context.Context` 并尊重取消/超时。
- **协程与资源闭环**：`[禁止]` 启动没有退出信号或生命周期归属的 goroutine（防泄漏）；`http.Client` 必设 `Timeout` 并立即 `defer resp.Body.Close()`；`[禁止]` 在循环体内直接 `defer` 释放大量句柄（应抽成单次 helper 函数）；共享 `map` 必配 `sync.RWMutex` 或并发结构。

## 正反速查
- Python 坏：`def add(x, buf=[]): ...` / `except: pass` → 好：`buf = [] if buf is None else buf` / 捕获具体异常并 `logger.warning(..., exc_info=True)`。
- Go 坏：`go worker()` 无退出通道、`for _, p := range paths { f, _ := os.Open(p); defer f.Close() }` → 好：传 `ctx` 监听 `<-ctx.Done()`，单文件处理抽函数使 `defer` 逐轮释放。
