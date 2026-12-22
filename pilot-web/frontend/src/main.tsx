// 已遵守 Clean Code 规范版本：v1.0
// 1) 先声明全局 @layer 顺序并注入 tokens，保证 dev/prod 下 @astryxdesign 始终位于 tokens 之下。
import './styles/layers.css';
import { createRoot } from 'react-dom/client';
import App from './components/App.jsx';
import { ErrorBoundary, type ErrorBoundaryFallbackContext } from './components/ErrorBoundary.jsx';
import { RootErrorFallback } from './components/RootErrorFallback.js';
// 2) 全局布局与覆盖样式在 App（组件 CSS）之后加载，保持 late override 规则顺序不倒置。
import './styles.css';
import { useStore } from './store.js';
import { getEffectiveWorkspace, navigateToFile } from './lib/navigation.js';
import { setMarkdownNotifier, setMarkdownContext } from './lib/content/markdown-render.js';

function configureMarkdownBridge(): void {
  setMarkdownNotifier((text) => {
    useStore.getState().showNotice(text);
  });
  setMarkdownContext({
    getWorkspace: () => getEffectiveWorkspace(useStore.getState()),
    openFile: (filePath, lineNumber) => navigateToFile(filePath, { line: lineNumber ?? undefined }),
    openSandboxModal: (payload) => useStore.getState().setUi({ sandboxModal: payload }),
    openSandboxPanel: (payload) => useStore.getState().openVirtualPreview(payload)
  });
}

function renderAppRootFallback(context: ErrorBoundaryFallbackContext) {
  return <RootErrorFallback {...context} />;
}

function mountApplication(): void {
  configureMarkdownBridge();
  const rootElement = document.getElementById('root');
  if (!rootElement) {
    throw new Error('Missing mount container "#root": expected <div id="root"> in index.html');
  }
  createRoot(rootElement).render(
    <ErrorBoundary name="应用根视图" fallbackRender={renderAppRootFallback}>
      <App />
    </ErrorBoundary>
  );
}

mountApplication();
