// 跨帧定位器解析、三段重锚定自愈与动作坐标准备（从 browser-sidecar 拆出）。
import { COORDINATE_HEAL_FN, COORDINATE_HIT_FN, REF_IDENTITY_FN, TARGET_PROBE_FN, TOP_OCCLUSION_FN } from './control-overlay.mjs';
import { wheelScrollTargetIntoView } from './input-clipboard.mjs';
import { DEFAULT_VIEWPORT, escapeAttrValue, refFingerprintDrifted, sessionBackendMode } from './sidecar-helpers.mjs';
import { pickDeterministicReanchor, reanchorScanInPage } from './trimodal-anchor.mjs';

export function createTargetLocator(ctx) {
  const send = (...a) => ctx.send(...a);
  const emitControlState = (...a) => ctx.emitControlState?.(...a);
  const shouldRenderPageOverlay = (...a) => (typeof ctx.shouldRenderPageOverlay === 'function' ? ctx.shouldRenderPageOverlay(...a) : true);
  const pageOf = (...a) => ctx.pageOf(...a);
  const showAgentAction = (...a) => ctx.showAgentAction(...a);
  const syncControlOverlay = (...a) => ctx.syncControlOverlay(...a);
  const recordActionMarker = (...a) => ctx.recordActionMarker(...a);
  const captureRecordingFrame = (...a) => ctx.captureRecordingFrame(...a);

  async function emitActionEvent(session, page, { kind, status, x, y, box, ref, viewport }) {
    const vp = viewport || page?.viewportSize() || DEFAULT_VIEWPORT;
    const pageOverlay = shouldRenderPageOverlay(session);
    if (session.agentControlled && status && session.controlStatus !== status) {
      session.controlStatus = status;
      emitControlState(session);
    }
    recordActionMarker(session, { kind, status, url: page?.url() || '', ref, x, y, box });
    if (session.recording && !session.cdp) await captureRecordingFrame(session, kind);
    send({
      event: 'agent-action',
      session: session.id,
      kind, action: kind, status, summary: status, x, y, box,
      viewportWidth: vp.width,
      viewportHeight: vp.height,
      backendMode: sessionBackendMode(session),
      pageOverlay,
      ref,
      ts: Date.now()
    });
  }

  // 智能体动作坐标供镜像事件使用；状态事件不依赖是否已开视频流。
  async function reportAction(session, kind, args, precomputed = null) {
    try {
      const page = session.page;
      const locator = precomputed?.locator || locatorFor(session, args);
      const box = precomputed?.box || await locator.boundingBox();
      if (box) {
        const shown = await showAgentAction(session, page, locator, kind, precomputed);
        const cx = shown?.x ?? Math.round(box.x + box.width / 2);
        const cy = shown?.y ?? Math.round(box.y + box.height / 2);
        const actionBox = {
          x: Math.round(box.x),
          y: Math.round(box.y),
          width: Math.round(box.width),
          height: Math.round(box.height)
        };
        await emitActionEvent(session, page, {
          kind,
          status: (shown && shown.status) || kind,
          x: cx,
          y: cy,
          box: actionBox,
          ref: String(args.ref || args.selector || '')
        });
      } else if (session.agentControlled && page && !page.isClosed()) {
        await syncControlOverlay(session, page);
      }
    } catch (ignored) { /* 页面在动，坐标拿不到就算了 */ void ignored; }
  }

  /** 坐标级视觉操作前的视口校准、控制光标高亮、事件上报与命中说明。 */
  async function prepareCoordinates(current, xRaw, yRaw, kind, labelText = '') {
    const page = pageOf(current);
    const vp = page.viewportSize() || DEFAULT_VIEWPORT;
    const x = Math.min(Math.max(0, vp.width - 1), Math.max(0, Math.round(Number(xRaw))));
    const y = Math.min(Math.max(0, vp.height - 1), Math.max(0, Math.round(Number(yRaw))));
    const hitSummary = await page.evaluate(COORDINATE_HIT_FN, { px: x, py: y }).catch(() => '');

    const box = {
      x: Math.max(0, x - 14),
      y: Math.max(0, y - 14),
      width: Math.min(28, Math.max(8, vp.width - Math.max(0, x - 14))),
      height: Math.min(28, Math.max(8, vp.height - Math.max(0, y - 14)))
    };
    const verbs = { click: '坐标点击', dblclick: '坐标双击', right_click: '坐标右键', hover: '坐标悬停', drag: '拖拽', scroll: '坐标滚动' };
    const suffixText = labelText || hitSummary;
    const status = `${verbs[kind] || kind} (${x}, ${y})${suffixText ? ` · ${suffixText}` : ''}`;
    const pulse = ['click', 'dblclick', 'right_click', 'drag'].includes(kind);
    if (current.agentControlled) await syncControlOverlay(current, page, { x, y, box, status, pulse });
    await emitActionEvent(current, page, { kind, status, x, y, box, ref: `(${x},${y})`, viewport: vp });
    return { page, x, y, box, hitSummary, status };
  }

  /**
   * 动作前确认 ref 还指向快照里的那个元素。
   *
   * <p>页面自己复制或移动节点会带着 {@code data-pilot-ref} 一起走，ref 依然解析得到，
   * 但元素已经换了；这种「还能点、但会点错地方」的情况必须在动作前拦下来，而不是照着旧坐标按下去。
   */
  async function assertRefIdentity(current, args, locator) {
    if (!args.ref || !current?.refFingerprints?.[args.ref]) return;
    const expected = current.refFingerprints[args.ref];
    const actual = await locator.first().evaluate(REF_IDENTITY_FN).catch(() => null);
    if (!actual || !refFingerprintDrifted(expected, actual)) return;
    const describe = (fp) => [fp.tag, fp.id ? '#' + fp.id : '', fp.role ? '[' + fp.role + ']' : '',
      fp.label ? '「' + fp.label + '」' : ''].filter(Boolean).join(' ');
    throw new Error(`ref ${args.ref} 现在指向另一个元素（快照里是 ${describe(expected)}，当前是 ${describe(actual)}）：`
      + '页面重新渲染过，请重新 snapshot 后再操作。');
  }


  async function pickHealedCandidate(pool, fp) {
    const total = await pool.count().catch(() => 0);
    if (total === 0) return null;
    if (total === 1) {
      const single = pool.first();
      const actual = await single.evaluate(REF_IDENTITY_FN).catch(() => null);
      if (actual && refFingerprintDrifted(fp, actual)) return null;
      return single;
    }
    const limit = Math.min(total, 8);
    const visibleMatches = [];
    for (let i = 0; i < limit; i += 1) {
      const item = pool.nth(i);
      const visible = await item.isVisible().catch(() => false);
      if (!visible) continue;
      const actual = await item.evaluate(REF_IDENTITY_FN).catch(() => null);
      if (actual && refFingerprintDrifted(fp, actual)) continue;
      if (fp.tag && actual?.tag && actual.tag !== fp.tag) continue;
      visibleMatches.push(item);
    }
    if (visibleMatches.length === 1) return visibleMatches[0];
    if (visibleMatches.length > 1) {
      const hitMatches = [];
      for (const item of visibleMatches) {
        const probe = await item.evaluate(TARGET_PROBE_FN).catch(() => null);
        if (probe?.ok) hitMatches.push({ item, probe });
      }
      if (hitMatches.length === 1) return hitMatches[0].item;
      if (hitMatches.length > 1 && Number.isFinite(fp.cx) && Number.isFinite(fp.cy)) {
        const scored = hitMatches
          .map(({ item, probe }) => ({
            item,
            dist: Math.hypot((probe.hitX ?? fp.cx) - fp.cx, (probe.hitY ?? fp.cy) - fp.cy)
          }))
          .sort((a, b) => a.dist - b.dist);
        if (scored[0].dist <= 28 && (scored[1].dist - scored[0].dist) >= 20) {
          return scored[0].item;
        }
      }
    }
    return null;
  }

  async function resolveTargetLocator(current, args) {
    const targetLabel = args.ref || args.selector || (args.role ? `${args.role}:${args.targetText || ''}` : args.targetText) || '(未指定)';
    if (!args.ref && !args.selector && (args.role || args.targetText)) {
      const scope = frameScopeFor(current, args);
      const exact = Boolean(args.exact);
      const pools = [];
      if (args.role) {
        const role = String(args.role).trim().toLowerCase();
        const opts = args.targetText ? { name: String(args.targetText), exact } : {};
        pools.push(scope.getByRole(role, opts));
      } else {
        const text = String(args.targetText);
        pools.push(
          scope.getByRole('button', { name: text, exact })
            .or(scope.getByRole('link', { name: text, exact }))
            .or(scope.getByRole('tab', { name: text, exact }))
            .or(scope.getByRole('menuitem', { name: text, exact })),
          scope.getByLabel(text, { exact }).or(scope.getByPlaceholder(text, { exact })),
          scope.getByText(text, { exact })
        );
      }
      let firstVisible = null;
      let firstAny = null;
      for (const pool of pools) {
        const total = await pool.count().catch(() => 0);
        if (total === 0) continue;
        if (!firstAny) firstAny = pool.first();
        const limit = Math.min(total, 10);
        for (let i = 0; i < limit; i++) {
          const candidate = pool.nth(i);
          const visible = await candidate.isVisible().catch(() => false);
          if (!visible) continue;
          if (!firstVisible) firstVisible = candidate;
          const probe = await candidate.evaluate(TARGET_PROBE_FN).catch(() => null);
          if (probe?.ok) {
            return { locator: candidate, targetLabel, recovered: false };
          }
        }
        if (firstVisible) {
          return { locator: firstVisible, targetLabel, recovered: false };
        }
      }
      if (firstAny) {
        return { locator: firstAny, targetLabel, recovered: false };
      }
      throw new Error(`找不到目标元素（${targetLabel}）：页面上已不存在，请重新 observe 或 snapshot。`);
    }
    let locator = locatorFor(current, args);
    if (await locator.count() > 0) {
      await assertRefIdentity(current, args, locator);
      return { locator, targetLabel, recovered: false };
    }
    // 多级自愈：React/Vue 重渲染清除了 data-pilot-ref 时，按稳定属性、语义和原坐标重定位。
    if (args.ref && current?.refFingerprints && current.refFingerprints[args.ref]) {
      const fp = current.refFingerprints[args.ref];
      const scope = frameScopeFor(current, args);
      const candidates = [];
      if (fp.id) candidates.push(scope.locator(`[id="${escapeAttrValue(fp.id)}"]`));
      if (fp.testId) candidates.push(scope.locator(`[data-testid="${escapeAttrValue(fp.testId)}"]`));
      if (fp.name) {
        const tagPrefix = fp.tag && /^[a-z][a-z0-9-]*$/i.test(fp.tag) ? fp.tag : '';
        const typeSuffix = fp.type && /^[a-z0-9_-]+$/i.test(fp.type) ? `[type="${escapeAttrValue(fp.type)}"]` : '';
        if (tagPrefix && typeSuffix) {
          candidates.push(scope.locator(`${tagPrefix}[name="${escapeAttrValue(fp.name)}"]${typeSuffix}`));
        }
        candidates.push(scope.locator(`${tagPrefix}[name="${escapeAttrValue(fp.name)}"]`));
      }
      if (fp.role && fp.label && typeof scope.getByRole === 'function') {
        candidates.push(scope.getByRole(fp.role, { name: fp.label, exact: true }));
      }
      if (fp.label && typeof scope.getByLabel === 'function') {
        candidates.push(scope.getByLabel(fp.label, { exact: true }));
      }
      if (fp.placeholder && typeof scope.getByPlaceholder === 'function') {
        candidates.push(scope.getByPlaceholder(fp.placeholder, { exact: true }));
      }
      if (fp.label && typeof scope.getByText === 'function') {
        candidates.push(scope.getByText(fp.label, { exact: true }));
      }
      for (const pool of candidates) {
        const picked = await pickHealedCandidate(pool, fp);
        if (picked) {
          await picked.evaluate((el, ref) => el.setAttribute('data-pilot-ref', ref), args.ref).catch(() => {});
          return { locator: picked, targetLabel, recovered: true, reanchor: { from: args.ref, score: 0.95, margin: 0.2 } };
        }
      }
      // 三模态确定性重锚定：融合 AX 角色 + 文本相似度 + 结构属性 + 几何 IoU，满足 Margin 门禁才重绑，歧义直接拒绝。
      {
        const chain = frameChainFor(current, args);
        const isCross = chain.length > 0 && /^x\d+$/.test(chain[0]);
        const evalTarget = isCross ? scope : pageOf(current);
        if (chain.length === 0 || isCross) {
          const scanned = typeof evalTarget.evaluate === 'function'
            ? await evalTarget.evaluate(reanchorScanInPage, {}).catch(() => null)
            : null;
          if (scanned && Array.isArray(scanned.candidates) && scanned.candidates.length > 0) {
            const decision = pickDeterministicReanchor(fp, scanned.candidates, { viewport: scanned.viewport });
            if (decision.match) {
              const stamped = await evalTarget.evaluate(reanchorScanInPage, {
                stampIndex: decision.match.index,
                ref: args.ref
              }).catch(() => false);
              if (stamped) {
                const refreshed = locatorFor(current, args);
                if (await refreshed.count().catch(() => 0) > 0) {
                  return {
                    locator: refreshed,
                    targetLabel,
                    recovered: true,
                    reanchor: { from: args.ref, score: decision.score, margin: decision.margin }
                  };
                }
              }
            } else if (decision.ambiguous) {
              const hints = (decision.top2 || []).map((c) => `${c.role || 'el'} "${c.label}" (${c.score})`).join(' vs ');
              throw new Error(`目标元素（${targetLabel}）已失效且存在多个高度相似候选（${hints}），已拒绝盲猜重锚定，请重新 observe 或传更精确的选择器。`);
            }
          }
        }
      }
      if (Number.isFinite(fp.cx) && Number.isFinite(fp.cy)) {
        const chain = frameChainFor(current, args);
        const isCross = chain.length > 0 && /^x\d+$/.test(chain[0]);
        const evalTarget = isCross ? scope : pageOf(current);
        if (typeof evalTarget.evaluate === 'function') {
          const stamped = await evalTarget.evaluate(COORDINATE_HEAL_FN, {
            px: fp.cx,
            py: fp.cy,
            ref: args.ref,
            expected: fp,
            pierceIframes: !isCross
          }).catch(() => false);
          if (stamped) {
            const refreshed = locatorFor(current, args);
            if (await refreshed.count().catch(() => 0) > 0) {
              return { locator: refreshed, targetLabel, recovered: true, reanchor: { from: args.ref, score: 0.82, margin: 0.12 } };
            }
          }
        }
      }
    }
    throw new Error(`找不到目标元素（${targetLabel}）：页面上已不存在，请重新 observe 或 snapshot。`);
  }

  /** 居中滚动、稳定布局并做穿透 Shadow DOM / 同源与跨源 iframe 的遮挡与命中点校验，避免点击偏移或误点悬浮头。 */
  async function prepareTarget(current, args, kind, options = {}) {
    const page = pageOf(current);
    const chain = frameChainFor(current, args);
    const scrollIntoCenter = (el) => {
      if (typeof el.scrollIntoView === 'function') {
        el.scrollIntoView({ block: 'center', inline: 'center', behavior: 'instant' });
      }
    };
    let frameScope = page;
    let isCrossFrame = false;
    for (let i = 0; i < chain.length; i += 1) {
      const fid = chain[i];
      if (/^x\d+$/.test(fid)) {
        if (i !== 0) throw new Error(`跨源帧 ${fid} 只能作为顶层帧标识`);
        isCrossFrame = true;
        frameScope = resolveCrossFrame(current, fid);
        const frameEl = typeof frameScope.frameElement === 'function'
          ? await frameScope.frameElement().catch(() => null)
          : null;
        if (frameEl) {
          await frameEl.evaluate(scrollIntoCenter).catch(() => {});
        }
      } else if (/^f\d+$/.test(fid)) {
        await frameScope.locator(`iframe[data-pilot-frame="${fid}"]`).first().evaluate(scrollIntoCenter).catch(() => {});
        frameScope = frameScope.frameLocator(`iframe[data-pilot-frame="${fid}"]`).first();
      } else {
        throw new Error(`frame 格式不对：${fid}（应形如 f1、f1>f2 或 x1）`);
      }
    }
    const { locator, targetLabel, recovered, reanchor } = await resolveTargetLocator(current, args);
    if (chain.length === 0) {
      await wheelScrollTargetIntoView(page, locator, current).catch(async () => {
        await locator.evaluate(scrollIntoCenter).catch(() => {});
      });
    } else {
      await locator.evaluate(scrollIntoCenter).catch(() => {});
    }
    await page.evaluate(() => new Promise((resolve) => {
      requestAnimationFrame(() => requestAnimationFrame(resolve));
    })).catch(() => {});

    const box = await locator.boundingBox().catch(() => null);
    if (options.skipVisibility) {
      return { locator, page, box, hitPosition: null, x: null, y: null, label: args?.label || '', recovered: Boolean(recovered), reanchor: reanchor || null };
    }
    if (!box || box.width <= 0 || box.height <= 0) {
      throw new Error(`目标元素当前不可见或尺寸为 0（${targetLabel}），请检查是否折叠或先滚动/展开。`);
    }

    const probe = await locator.evaluate(TARGET_PROBE_FN).catch(() => null);

    if (options.requireHitTest && probe) {
      if (probe.offscreen) {
        throw new Error(`目标元素（${targetLabel}）滚出可视区域，无法精确命中。`);
      }
      if (probe.ok === false && probe.occludedBy) {
        throw new Error(`目标元素（${targetLabel}）当前被遮挡（遮挡层：${probe.occludedBy}），请先关闭弹窗/遮罩或滚动后再试。`);
      }
    }

    const targetX = probe?.ok ? Math.round(box.x + probe.relX) : Math.round(box.x + box.width / 2);
    const targetY = probe?.ok ? Math.round(box.y + probe.relY) : Math.round(box.y + box.height / 2);
    if (chain.length > 0 && !isCrossFrame && options.requireHitTest) {
      const topOccluded = await page.evaluate(TOP_OCCLUSION_FN, { px: targetX, py: targetY, topFrameId: chain[0] }).catch(() => null);
      if (topOccluded) {
        throw new Error(`iframe 目标元素（${targetLabel}）当前被主页面元素遮挡（遮挡层：${topOccluded}），请先关闭弹窗/遮罩后再试。`);
      }
    }

    const precomputed = {
      locator, page, box,
      x: targetX,
      y: targetY,
      hitPosition: probe?.ok ? { x: probe.relX, y: probe.relY } : null,
      label: args?.label ? String(args.label).slice(0, 48) : (probe?.label || ''),
      recovered: Boolean(recovered),
      reanchor: reanchor || null
    };
    await reportAction(current, kind, args, precomputed);
    return precomputed;
  }

  function frameChainFor(current, args) {
    if (Array.isArray(args?.frame)) return args.frame.map(String).filter(Boolean);
    if (typeof args?.frame === 'string' && args.frame.trim()) {
      return args.frame.split(/[>/]/).map((s) => s.trim()).filter(Boolean);
    }
    if (args?.ref && current?.refFrames && Array.isArray(current.refFrames[args.ref])) {
      return current.refFrames[args.ref];
    }
    return [];
  }

  function resolveCrossFrame(current, fid) {
    const page = pageOf(current);
    const meta = current?.crossFrames?.[fid];
    const frames = typeof page.frames === 'function'
      ? page.frames().filter((f) => f && f !== page.mainFrame?.() && !f.isDetached?.())
      : [];
    if (meta) {
      if (meta.url) {
        const exactUrl = frames.find((f) => f.url() === meta.url);
        if (exactUrl) return exactUrl;
      }
      if (meta.name) {
        const byName = frames.find((f) => typeof f.name === 'function' && f.name() === meta.name);
        if (byName) return byName;
      }
      if (meta.url) {
        try {
          const parsed = new URL(meta.url);
          const prefix = parsed.origin + parsed.pathname;
          const byPrefix = frames.find((f) => String(f.url() || '').startsWith(prefix));
          if (byPrefix) return byPrefix;
        } catch (ignored) { /* URL 非标准时跳过前缀匹配 */ void ignored; }
      }
    }
    throw new Error(`找不到跨源子帧 ${fid}（可能已卸载或重新导航），请重新 snapshot 或 observe。`);
  }

  function frameScopeFor(current, args) {
    const page = pageOf(current);
    const chain = frameChainFor(current, args);
    let scope = page;
    for (let i = 0; i < chain.length; i += 1) {
      const fid = chain[i];
      if (/^x\d+$/.test(fid)) {
        if (i !== 0) throw new Error(`跨源帧 ${fid} 只能作为顶层帧标识`);
        scope = resolveCrossFrame(current, fid);
      } else if (/^f\d+$/.test(fid)) {
        scope = scope.frameLocator(`iframe[data-pilot-frame="${fid}"]`).first();
      } else {
        throw new Error(`frame 格式不对：${fid}（应形如 f1、f1>f2 或 x1）`);
      }
    }
    return scope;
  }

  function locatorFor(current, args) {
    const scope = frameScopeFor(current, args);
    if (args.ref) {
      if (!/^e\d+$/.test(String(args.ref))) throw new Error(`ref 格式不对：${args.ref}（应形如 e3，来自最近一次 snapshot 或 observe）`);
      if (current.refPage !== undefined && (current.refPage !== current.page || !current.refFingerprints?.[args.ref])) {
        throw new Error(`旧引用 ${args.ref} 在当前标签已失效，请重新 snapshot 或 observe 后再操作。`);
      }
      return scope.locator(`[data-pilot-ref="${args.ref}"]`).first();
    }
    if (args.selector) return scope.locator(String(args.selector)).first();
    if (args.role) {
      const role = String(args.role).trim().toLowerCase();
      const opts = args.targetText ? { name: String(args.targetText), exact: Boolean(args.exact) } : {};
      return scope.getByRole(role, opts).first();
    }
    if (args.targetText) {
      const text = String(args.targetText);
      const exact = Boolean(args.exact);
      return scope.getByRole('button', { name: text, exact })
        .or(scope.getByRole('link', { name: text, exact }))
        .or(scope.getByLabel(text, { exact }))
        .or(scope.getByPlaceholder(text, { exact }))
        .or(scope.getByText(text, { exact }))
        .first();
    }
    throw new Error('需要 ref（来自 snapshot）、selector、targetText 或 role。');
  }

  return {
    emitActionEvent, reportAction, prepareCoordinates, assertRefIdentity, pickHealedCandidate,
    resolveTargetLocator, prepareTarget, frameChainFor, resolveCrossFrame, frameScopeFor, locatorFor
  };
}
