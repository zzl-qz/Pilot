import './inspector.css';
import { hasEmbeddedDesktopBrowser } from '../../types/desktop.js';
import { DesktopAwareBrowserPanel } from './browser/DesktopAwareBrowserPanel.js';
import { WebBrowserPanel } from './browser/WebBrowserPanel.js';

export function BrowserPanel({ toolsMenuOpen }: { toolsMenuOpen: boolean }) {
  const bridge = window.pilotDesktop;
  return hasEmbeddedDesktopBrowser(bridge)
    ? <DesktopAwareBrowserPanel desktopBridge={bridge} toolsMenuOpen={toolsMenuOpen} />
    : <WebBrowserPanel />;
}
