# TypeScript / JavaScript / React 编码细则与禁止写法

## 专属红线
- **类型安全与边界收窄**：外部 JSON/API/DOM 输入先标 `unknown`，经 Schema 或类型守卫校验后再进入核心逻辑；`[禁止]` 滥用 `any`、无校验 `as Foo` 断言、危险非空断言 `!.`。
- **联合类型与分支完备**：状态/事件用具名判别联合类型，并在 `switch` 默认分支用 `never` 检查保证穷举；明确区分 `null`、`undefined` 与空数组 `[]`。
- **异步、清理与错误**：`[禁止]` 浮空 Promise（未 `await` 且未处理拒绝）与 `.catch(() => {})`；网络/定时任务支持 `AbortSignal` 与超时；`setInterval`、DOM 事件、WebSocket/SSE 订阅必有对称清理。
- **跨平台与日志**：Node 路径统一 `path.join`/`path.resolve`，`[禁止]` 手拼 `/` 或 `\`；`[禁止]` 业务代码残留裸 `console.log`；金额以最小整数单位（分）或十进制库处理，避免 `number` 浮点误差。
- **React 边界**：`useEffect` 必须返回清理函数处理竞态/订阅；`[禁止]` 渲染期产生副作用或把派生值冗余拷贝进 `useState` 造成双份真源。

## 正反速查
- **异步与类型边界**：
  - 坏：`const data = (await res.json()) as User; fetchLog().catch(() => {});`
  - 好：`const raw: unknown = await res.json(); const user = parseUser(raw);`；异步取消传 `controller.signal` 并在 `finally`/cleanup 释放。
- **跨平台路径**：
  - 坏：`const target = `${root}/${name}`;`
  - 好：`const target = path.resolve(root, name);` 并校验仍在 `root` 内。
