/**
 * 前端 API 门面：底层传输与鉴权在 `./api/client.ts`，业务接口按领域拆分为
 * `workbench`、`sessions`、`workspace`、`settings` 四个子模块，这里统一聚合并保持既有导出不变。
 */
export {
  ApiError,
  apiFetch,
  apiJson,
  readApiError,
  refreshLocalControlGuardCookie,
  setApiAuthHandlers,
  type BrowserCdpCandidate,
  type BrowserCdpDiscoverPayload,
  type BrowserCdpLaunchPayload,
  type BrowserCdpProbePayload,
  type BrowserEgoProbePayload,
  type BrowserSettingsPayload,
  type BrowserTabItem,
  type BrowserTabsPayload,
} from "./api/client.js";

import { syncDefaultFetch } from "./api/client.js";
import { workbenchApi } from "./api/workbench.js";
import { sessionsApi } from "./api/sessions.js";
import { workspaceApi } from "./api/workspace.js";
import { settingsApi } from "./api/settings.js";

// 保持与拆分前一致：门面模块加载时绑定当前 window.fetch，避免跨测试污染且兼容隔离重载。
syncDefaultFetch();

export const api = {
  ...workbenchApi,
  ...sessionsApi,
  ...workspaceApi,
  ...settingsApi,
};

export type ApiClient = typeof api;
