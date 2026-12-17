import { useEffect, useRef, useState } from 'react';
import { useStore } from '../../../store.js';
import type { FullDesktopBrowserBridge } from '../../../types/desktop.js';
import {
  hasLiveMirrorSession,
  isInternalMarkerUrl,
  shouldUseDesktopLiveMirror,
  type DesktopBrowserViewPreference
} from '../../../lib/browser-mirror.js';
import { DesktopBrowserPanel } from './DesktopBrowserPanel.js';
import { WebBrowserPanel } from './WebBrowserPanel.js';

/** 桌面端双模浏览器容器：本机原生标签保持 60fps WebContentsView，空白页时自动切到子代理实时镜像，正在浏览网页时绝不打断用户。 */
export function DesktopAwareBrowserPanel({
  desktopBridge,
  toolsMenuOpen
}: {
  desktopBridge: FullDesktopBrowserBridge;
  toolsMenuOpen: boolean;
}) {
  const sessionId = useStore((state) => state.sessionId);
  const mirror = useStore((state) => state.ui.mirror);
  const browserStatus = useStore((state) => state.ui.browserStatus);
  const [viewPref, setViewPref] = useState<DesktopBrowserViewPreference>('auto');
  const [activeDesktopControlled, setActiveDesktopControlled] = useState(false);
  const [activeDesktopHasPage, setActiveDesktopHasPage] = useState(false);
  const prevControlledRef = useRef(false);

  useEffect(() => {
    setViewPref('auto');
  }, [sessionId]);

  useEffect(() => {
    if (sessionId) {
      useStore.getState().ensureMirror();
    }
  }, [sessionId]);

  useEffect(() => desktopBridge.onState((nextState) => {
    const activeTab = (nextState?.tabs || []).find((tab) => tab.id === nextState?.activeId);
    const activeUrl = String(nextState?.url || activeTab?.url || '').trim();
    setActiveDesktopControlled(Boolean(activeTab?.agentControlled));
    setActiveDesktopHasPage(Boolean(activeUrl && activeUrl !== 'about:blank' && !isInternalMarkerUrl(activeUrl)));
  }), [desktopBridge]);

  const liveMirrorAvailable = hasLiveMirrorSession({
    mirror,
    browserStatus,
    activeDesktopControlled,
    sessionId
  });
  const childLaneCount = (mirror.lanes || []).filter((lane) => Boolean(lane.agentId)).length;

  useEffect(() => {
    const nowControlled = Boolean(mirror.agentControlled);
    if (nowControlled && !prevControlledRef.current && liveMirrorAvailable && !activeDesktopHasPage) {
      setViewPref('auto');
    }
    prevControlledRef.current = nowControlled;
  }, [mirror.agentControlled, liveMirrorAvailable, activeDesktopHasPage]);

  const useLiveMirror = shouldUseDesktopLiveMirror({
    mirror,
    browserStatus,
    activeDesktopControlled,
    activeDesktopHasPage,
    sessionId,
    preference: viewPref
  });

  useEffect(() => {
    if (useLiveMirror) {
      desktopBridge.setBounds({ visible: false, x: 0, y: 0, width: 0, height: 0 });
    }
  }, [desktopBridge, useLiveMirror]);

  if (useLiveMirror) {
    return (
      <WebBrowserPanel
        desktopSwitch={{
          onSwitchToDesktop: () => setViewPref('desktop')
        }}
      />
    );
  }

  return (
    <DesktopBrowserPanel
      desktopBridge={desktopBridge}
      toolsMenuOpen={toolsMenuOpen}
      liveMirrorAvailable={liveMirrorAvailable || childLaneCount > 0}
      childLaneCount={childLaneCount}
      onSwitchToMirror={() => setViewPref('mirror')}
    />
  );
}
