import './inspector.css';
import { DesktopAwareBrowserPanel } from './browser/DesktopAwareBrowserPanel.js';
import { WebBrowserPanel } from './browser/WebBrowserPanel.js';

export function BrowserPanel({ toolsMenuOpen }: { toolsMenuOpen: boolean }) {
  const bridge = window.pilotDesktop;
  return bridge
    ? <DesktopAwareBrowserPanel desktopBridge={bridge} toolsMenuOpen={toolsMenuOpen} />
    : <WebBrowserPanel />;
}
