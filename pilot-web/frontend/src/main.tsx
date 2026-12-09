import { createRoot } from 'react-dom/client';
import App from './components/App.jsx';
import { useStore } from './store.js';
import { setMarkdownNotifier, setMarkdownContext } from './lib/content/markdown-render.js';
// Single CSS entry preserving strict cascade (tokens.css -> base.css -> primitives.css -> styles.css)
// without duplicating @font-face / rules across Playwright smoke fixtures that import /src/styles.css directly.
import './styles.css';

setMarkdownNotifier((text) => {
  useStore.getState().showNotice(text);
});

setMarkdownContext({
  getWorkspace: () => useStore.getState().workspace,
  openFile: (path, line) => useStore.getState().openPreview(path, line),
  openSandboxModal: (payload) => useStore.getState().setUi({ sandboxModal: payload }),
  openSandboxPanel: ({ source, title, fileName, centerSvg }) => {
    const virtualPath = String(fileName || `${title || 'canvas'}.${centerSvg ? 'svg' : 'html'}`).trim();
    useStore.setState((draft) => {
      draft._previewRequest = (draft._previewRequest || 0) + 1;
      draft._previewLoading = false;
      draft._previewLine = null;
      draft.ui.previewPath = virtualPath;
      draft.ui.previewEdit = false;
      draft.ui.inspectorTab = 'preview';
      draft.ui.inspectorOpen = true;
      draft.ui.reviewExpanded = false;
      draft._previewData = {
        path: virtualPath,
        size: source.length,
        binary: false,
        truncated: false,
        content: source,
        kind: 'text',
        mimeType: centerSvg ? 'image/svg+xml' : 'text/html',
        structured: null,
        sha256: ''
      };
    });
  }
});

const root = document.getElementById('root');
if (!root) throw new Error('找不到应用挂载节点');
createRoot(root).render(<App />);
