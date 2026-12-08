import './inspector.css';
import { DesktopBrowserPanel } from './browser/DesktopBrowserPanel.js';
import { WebBrowserPanel } from './browser/WebBrowserPanel.js';

export function BrowserPanel({ toolsMenuOpen }: { toolsMenuOpen: boolean }) {
  const bridge = window.pilotDesktop;
  return bridge ? <DesktopBrowserPanel desktopBridge={bridge} toolsMenuOpen={toolsMenuOpen} /> : <WebBrowserPanel />;
}
