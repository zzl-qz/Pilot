// 低版本 Node（<22.15，没有同步 registerHooks）用 module.register 加载这份异步 hooks 兜底。
export async function load(url, context, nextLoad) {
  if (url.endsWith('.css')) return { format: 'module', shortCircuit: true, source: 'export default {};' };
  return nextLoad(url, context);
}
