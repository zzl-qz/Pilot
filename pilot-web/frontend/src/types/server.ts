/**
 * 服务端协议类型统一导出入口（P2 单源生成）。
 *
 * 真实类型定义由 `scripts/gen-schema.mjs` 从 `pilot-kit` / `pilot-core` / `pilot-server`
 * 的 Java record / enum / EventType 源码自动生成，不再手写维护 1985 行重复接口。
 */
export * from './generated/server.generated';
export * from './generated/events.generated';
