import { useState } from 'react';
import { useStore } from '../../store.js';
import { humanizeError } from '../../lib/errors.js';
import { HANDOFF_KIND_LABELS } from '../../lib/browser-mirror.js';
import { ActionButton } from '../ui/ActionButton.js';
import { StatusPill } from '../ui/StatusPill.js';

export function BrowserControlDock() {
  const mirror = useStore((state) => state.ui.mirror);
  const browserPanelActive = useStore((state) => state.ui.inspectorOpen && state.ui.inspectorTab === 'browser');
  const stopBrowserControl = useStore((state) => state.stopBrowserControl);
  const setUi = useStore((state) => state.setUi);
  const [stopping, setStopping] = useState(false);

  if (browserPanelActive || !mirror.agentControlled || (mirror.handoffs && mirror.handoffs.length > 0)) return null;

  return (
    <section id="browser-control-dock" className="browser-control-dock" role="status" aria-label="浏览器正在被智能体控制">
      <div className="browser-control-dock-info">
        <span className="browser-control-dot" aria-hidden="true" />
        <strong>Pilot 正在控制浏览器</strong>
        {mirror.controlStatus && <span className="browser-control-dock-step">{mirror.controlStatus}</span>}
      </div>
      <div className="browser-control-dock-actions">
        <ActionButton
          size="xs"
          variant="ghost"
          label="查看浏览器"
          onClick={() => setUi({ inspectorOpen: true, inspectorTab: 'browser' })}
        />
        <ActionButton
          size="xs"
          variant="danger"
          className="browser-stop-btn"
          label="停止控制"
          loading={stopping}
          loadingLabel="正在停止"
          onClick={async () => {
            setStopping(true);
            try {
              await stopBrowserControl(mirror.activeLane || undefined);
            } catch (failure) {
              useStore.getState().showNotice(humanizeError(failure, { fallback: '停止浏览器控制失败，请重试' }).message);
            } finally {
              setStopping(false);
            }
          }}
        />
      </div>
    </section>
  );
}

export function BrowserHandoffDock() {
  const handoffs = useStore((state) => state.ui.mirror.handoffs);
  const browserPanelActive = useStore((state) => state.ui.inspectorOpen && state.ui.inspectorTab === 'browser');
  const resumeHandoff = useStore((state) => state.resumeBrowserHandoff);
  const cancelHandoff = useStore((state) => state.cancelBrowserHandoff);
  const setUi = useStore((state) => state.setUi);
  const [notes, setNotes] = useState<Record<string, string>>({});
  const [busyId, setBusyId] = useState('');

  if (browserPanelActive || !handoffs || !handoffs.length) return null;

  return (
    <section id="browser-handoff-dock" className="browser-handoff-dock" role="region" aria-label="浏览器接管请求">
      {handoffs.map((item) => {
        const busy = busyId === item.handoffId;
        const baseLabel = HANDOFF_KIND_LABELS[item.kind];
        const label = baseLabel ? `需要${baseLabel}` : '请求接管浏览器';

        const handleCancel = async () => {
          if (busy) return;
          setBusyId(item.handoffId);
          try {
            await cancelHandoff(item.browserSessionId, '用户在输入框快捷取消接管');
          } catch (failure) {
            useStore.getState().showNotice(humanizeError(failure, { fallback: '取消浏览器接管失败，请重试' }).message);
          } finally {
            setBusyId('');
          }
        };

        const handleResume = async () => {
          if (busy) return;
          setBusyId(item.handoffId);
          try {
            const ok = await resumeHandoff(item.browserSessionId, notes[item.handoffId] || '');
            if (ok !== false) {
              setNotes((prev) => {
                const next = { ...prev };
                delete next[item.handoffId];
                return next;
              });
            }
          } catch (failure) {
            useStore.getState().showNotice(humanizeError(failure, { fallback: '交回浏览器控制权失败，请重试' }).message);
          } finally {
            setBusyId('');
          }
        };

        return (
          <article key={item.handoffId} className="browser-handoff-card">
            <div className="browser-handoff-head">
              <StatusPill tone="warn" size="sm" className="browser-handoff-kind">{label}</StatusPill>
              {item.url && <span className="browser-handoff-url mono" title={item.url}>{item.url}</span>}
            </div>
            <p className="browser-handoff-reason">{item.reason}</p>
            <form
              className="browser-handoff-actions"
              onSubmit={(event) => {
                event.preventDefault();
                void handleResume();
              }}
            >
              <input
                type="text"
                className="browser-handoff-note"
                aria-label="接管完成备注"
                placeholder="可选备注（例如：已登录完成，请继续验证首页）"
                value={notes[item.handoffId] || ''}
                disabled={busy}
                onChange={(event) => {
                  const val = event.target.value;
                  setNotes((prev) => ({ ...prev, [item.handoffId]: val }));
                }}
                onKeyDown={(event) => {
                  if (event.key === 'Enter' && (event.nativeEvent.isComposing || event.keyCode === 229)) {
                    event.preventDefault();
                  }
                }}
              />
              <ActionButton
                type="button"
                size="sm"
                variant="ghost"
                label="打开浏览器"
                onClick={() => setUi({ inspectorOpen: true, inspectorTab: 'browser' })}
              />
              <ActionButton
                type="button"
                size="sm"
                variant="ghost"
                label="取消"
                disabled={busy}
                onClick={() => { void handleCancel(); }}
              />
              <ActionButton
                type="submit"
                size="sm"
                variant="primary"
                label="我已完成，交回智能体"
                loading={busy}
                loadingLabel="交回中"
              />
            </form>
          </article>
        );
      })}
    </section>
  );
}
