// --import 使用绝对模块 URL，由 Node 加载；Windows 不依赖 shell 或全局 tsx。
import 'tsx';
import * as nodeModule from 'node:module';

// 单测会 import 组件模块里带的 .css，必须在测试文件加载前就把 css 当空模块处理；
// Node 22.14 及更早只有异步 register()，22.15 起才有同步 registerHooks()。
if (typeof nodeModule.registerHooks === 'function') {
  nodeModule.registerHooks({
    load(url, context, nextLoad) {
      if (url.endsWith('.css')) return { format: 'module', shortCircuit: true, source: 'export default {};' };
      return nextLoad(url, context);
    }
  });
} else {
  nodeModule.register?.(new URL('./css-module-hooks.mjs', import.meta.url));
}
