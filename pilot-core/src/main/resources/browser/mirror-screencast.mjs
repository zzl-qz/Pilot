// CDP 画面镜像截帧、视口自适配与 stdout 背压合并（从 browser-sidecar 拆出）。
import { DEFAULT_VIEWPORT, frameMatchesViewport } from './sidecar-helpers.mjs';

export const MIRROR_MIN_FRAME_MS = 33;

export function createMirrorController(ctx) {
  const appendRecordingFrameData = (...a) => ctx.appendRecordingFrameData(...a);
  const emitMirrorFrame = (...a) => ctx.emitMirrorFrame(...a);

  function queueScreencast(session, action) {
    const pending = (session.screencastQueue || Promise.resolve()).catch(() => {}).then(action);
    session.screencastQueue = pending;
    return pending;
  }

  function ensureScreencast(session) {
    return queueScreencast(session, () => startScreencast(session));
  }

  /** 读取 base64 JPEG 的像素尺寸；解析失败返回 null。 */

  async function startScreencast(session) {
    const page = session.page;
    const wanted = () => session.mirror && session.capture !== false && !session.dead
      && session.page === page && page && !page.isClosed();
    if (!wanted() || session.cdpPage === page) return;
    await closeScreencast(session);
    if (!wanted()) return;
    try {
      const cdp = await session.context.newCDPSession(page);
      if (!wanted()) {
        await cdp.detach();
        return;
      }
      session.cdp = cdp;
      session.cdpPage = page;
      cdp.on('Page.screencastFrame', async (frame) => {
        try {
          await cdp.send('Page.screencastFrameAck', { sessionId: frame.sessionId });
        } catch (ignored) { /* 会话已关 */ void ignored; }
        if (!wanted() || session.cdp !== cdp || session.suppressMirrorCapture) return;
        const now = Date.now();
        if (session.suppressMirrorUntil && now < session.suppressMirrorUntil) return;
        const frameTsMs = Number(frame?.metadata?.timestamp) ? Number(frame.metadata.timestamp) * 1000 : 0;
        if (frameTsMs > 1e12 && session.somClearedAt && frameTsMs < session.somClearedAt) return;
        if (now - session.lastFrameAt < MIRROR_MIN_FRAME_MS) return; // 限流：新帧稍后自然到来
        session.lastFrameAt = now;
        const vp = page.viewportSize();
        const w = (vp && vp.width) || (frame.metadata && Math.round(frame.metadata.deviceWidth)) || DEFAULT_VIEWPORT.width;
        const h = (vp && vp.height) || (frame.metadata && Math.round(frame.metadata.deviceHeight)) || DEFAULT_VIEWPORT.height;
        // 无头窗口比视口矮时，screencast 会给出被压扁/裁切的帧；比例对不上就改用整页截图，保证画面与点击坐标 1:1。
        if (!frameMatchesViewport(frame.data, w, h)) {
          scheduleMirrorRefresh(session, 0);
          return;
        }
        const pageUrl = page.url();
        appendRecordingFrameData(session, frame.data, w, h, pageUrl);
        if (process.stdout.writableNeedDrain) {
          session.pendingMirrorFrame = { data: frame.data, w, h, url: pageUrl, ts: now };
          if (!session.mirrorDrainScheduled) {
            session.mirrorDrainScheduled = true;
            process.stdout.once('drain', () => {
              session.mirrorDrainScheduled = false;
              const pending = session.pendingMirrorFrame;
              session.pendingMirrorFrame = null;
              if (pending && !session.dead && session.mirror && session.capture !== false) {
                emitMirrorFrame(session, pending.data, pending.w, pending.h, pending.url, pending.ts);
              }
            });
          }
        } else {
          session.pendingMirrorFrame = null;
          emitMirrorFrame(session, frame.data, w, h, pageUrl, now);
        }
      });
      const viewport = page.viewportSize()
        || (session.external
          ? await page.evaluate(() => ({ width: window.innerWidth, height: window.innerHeight })).catch(() => null)
          : null)
        || { width: session.mirrorWidth, height: DEFAULT_VIEWPORT.height };
      const maxWidth = Math.max(280, Math.min(2560, Math.round(viewport.width || session.mirrorWidth)));
      const maxHeight = Math.max(220, Math.min(2560, Math.round(viewport.height || DEFAULT_VIEWPORT.height)));
      await cdp.send('Page.startScreencast', {
        format: 'jpeg',
        quality: session.mirrorQuality,
        // 按视口 1:1 出帧。旧的 maxHeight = 宽×0.75 会把高页面缩小，底部像被裁掉。
        maxWidth,
        maxHeight,
        everyNthFrame: 1
      });
      // CDP screencast 仅在下次重绘才产帧；已绘好的静态页或刚切换标签时主动补一帧，消除首屏空白。
      scheduleMirrorRefresh(session, 40);
    } catch (error) {
      await closeScreencast(session);
      process.stderr.write('screencast 启动失败: ' + String(error && error.message || error) + '\n');
    }
  }

  /**
   * 主动推一帧当前画面。
   *
   * <p>screencast 只在页面有变化时才推帧；改完视口如果页面是静态的，前端就会一直停在
   * 旧尺寸的帧上（看着像「画面没变」）。这里补一帧，让尺寸立刻跟上。
   */
  async function publishSnapshot(session) {
    if (!session || !session.mirror || session.capture === false || session.dead || session.publishingSnapshot || session.suppressMirrorCapture) return;
    const page = session.page;
    if (!page || page.isClosed()) return;
    session.publishingSnapshot = true;
    try {
      const viewport = page.viewportSize()
        || (session.external
          ? await page.evaluate(() => ({ width: window.innerWidth, height: window.innerHeight })).catch(() => null)
          : null)
        || DEFAULT_VIEWPORT;
      const shot = await page.screenshot({ type: 'jpeg', quality: session.mirrorQuality });
      if (!session.mirror || session.capture === false || session.dead || session.suppressMirrorCapture || session.page !== page) return;
      session.lastFrameAt = Date.now();
      emitMirrorFrame(session, shot.toString('base64'), viewport.width, viewport.height, page.url());
    } catch (ignored) { /* 下一帧 screencast 会补上 */ void ignored; } finally {
      session.publishingSnapshot = false;
    }
  }

  function clearMirrorRefresh(session) {
    if (session?.refreshTimer) {
      clearTimeout(session.refreshTimer);
      session.refreshTimer = null;
    }
  }

  function scheduleMirrorRefresh(session, delayMs = 80) {
    if (!session || !session.mirror || session.capture === false || session.dead) return;
    if (session.refreshTimer) return;
    const waitMs = Math.max(0, Number(delayMs) || 0);
    session.refreshTimer = setTimeout(() => {
      session.refreshTimer = null;
      if (!session.mirror || session.capture === false || session.dead) return;
      // 若刚刚已收到真实 screencast 帧（60ms 内），避免重复截图抢占主线程。
      if (waitMs > 0 && Date.now() - Number(session.lastFrameAt || 0) < 60) return;
      void publishSnapshot(session);
    }, waitMs);
    session.refreshTimer.unref?.();
  }

  function stopScreencast(session) {
    clearMirrorRefresh(session);
    return queueScreencast(session, () => closeScreencast(session));
  }

  async function closeScreencast(session) {
    const cdp = session.cdp;
    session.cdp = null;
    session.cdpPage = null;
    if (!cdp) return;
    try {
      await cdp.send('Page.stopScreencast');
    } catch (ignored) { /* 已断开 */ void ignored; } finally {
      await cdp.detach().catch(() => {});
    }
  }

  return {
    queueScreencast, ensureScreencast, startScreencast, publishSnapshot,
    clearMirrorRefresh, scheduleMirrorRefresh, stopScreencast, closeScreencast
  };
}
