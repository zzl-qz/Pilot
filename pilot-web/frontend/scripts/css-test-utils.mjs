import { readFileSync } from 'node:fs';
import { dirname, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const LOCAL_IMPORT = /^@import\s+['"](\.[^'"]+)['"]\s*;\s*$/gm;

/**
 * 递归展开样式入口文件中的相对 `@import` 分片，供静态样式契约单测读取拆分后的完整级联内容。
 * 带 `layer(...)` 的基础令牌导入不在此内联，避免把 tokens/base 混入局部组件断言。
 */
export function readCssBundle(target, seen = new Set()) {
  const fullPath = target instanceof URL ? fileURLToPath(target) : resolve(String(target));
  if (seen.has(fullPath)) return '';
  seen.add(fullPath);
  const raw = readFileSync(fullPath, 'utf8');
  return raw.replace(LOCAL_IMPORT, (_match, rel) => {
    const child = resolve(dirname(fullPath), rel);
    return readCssBundle(child, seen);
  });
}
