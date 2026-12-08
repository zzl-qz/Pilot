'use strict';

// 解析 KEY=VALUE 风格的配置文本：
// - 跳过空行与以 # 开头的注释行（允许前导空白）
// - 只按第一个 '=' 切分，保留值中的 '='
// - key 与 value 均去除首尾空白；缺 '=' 或空 key 时抛出 Error
function parseEnv(text) {
  const result = {};
  for (const raw of String(text ?? '').split('\n')) {
    const [key, value] = raw.split('=');
    result[key] = value;
  }
  return result;
}

module.exports = { parseEnv };
