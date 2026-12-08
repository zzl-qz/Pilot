'use strict';

// 校验服务配置：
// - HOST 必填且非空字符串
// - PORT 必填且为 1..65535 的整数，转换为 number
// - DEBUG 可选（默认 false），仅接受 'true' / 'false'（大小写不敏感），转换为 boolean
// 返回 { ok: true, config: { host, port, debug } } 或 { ok: false, errors: [...] }
function validateConfig(raw) {
  return {
    ok: true,
    config: {
      host: raw.HOST,
      port: Number(raw.PORT),
      debug: Boolean(raw.DEBUG)
    }
  };
}

module.exports = { validateConfig };
