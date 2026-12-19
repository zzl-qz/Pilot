import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { Button } from '@astryxdesign/core/Button';
import { submissions, watchSubmissions, type CorruptedSubmission, type PendingSubmission } from '../lib/submissions.js';
import {
  draftMatchesSubmission,
  dropUncertainRollback,
  submissionAlreadyDelivered,
  takeUncertainRollback
} from '../lib/submission-ux.js';
import { errorInfo } from '../lib/errors.js';
import { writeClipboard } from '../lib/clipboard.js';
import { useStore } from '../store.js';

const AUTO_CHECK_DELAYS_MS = [1500, 4500, 10000];

function isUncertainRecord(record: PendingSubmission, now = Date.now()): boolean {
  return record.status !== 'in-flight' || (record.leaseUntil ?? 0) <= now;
}

/** 凭据跨刷新保留；只读自动核对 + SSE/队列对账，绝不自动重发 POST /messages。 */
export function SubmissionNotice({ sessionId }: { sessionId: string | null }) {
  const [pending, setPending] = useState<PendingSubmission[]>([]);
  const [broken, setBroken] = useState<CorruptedSubmission[]>([]);
  const [error, setError] = useState('');
  const [checking, setChecking] = useState(false);
  const [nowTick, setNowTick] = useState(() => Date.now());
  const checkingRef = useRef(false);

  const threadRows = useStore((state) => state.thread.rows);
  const queueEntries = useStore((state) => state.queueEntries);
  const composerApi = useStore((state) => state.composerApi);

  useEffect(() => {
    const refresh = () => {
      try {
        setPending(sessionId ? submissions.pending(sessionId) : []);
        setBroken(submissions.corrupted());
        setError('');
        setNowTick(Date.now());
      } catch (e) {
        setError(errorInfo(e).message || '无法读取提交凭据');
      }
    };
    refresh();
    return watchSubmissions(refresh);
  }, [sessionId]);

  // 正在正常发送中的 in-flight 凭据不弹告警条；若其他窗口异常退出导致租约到期，到期后自动转为待核对。
  useEffect(() => {
    const liveLeases = pending
      .filter((item) => item.status === 'in-flight' && (item.leaseUntil ?? 0) > Date.now())
      .map((item) => item.leaseUntil!);
    if (!liveLeases.length) return undefined;
    const nextExpiry = Math.min(...liveLeases);
    const delay = Math.max(200, nextExpiry - Date.now() + 100);
    const timer = window.setTimeout(() => setNowTick(Date.now()), delay);
    return () => window.clearTimeout(timer);
  }, [pending, nowTick]);

  const uncertain = useMemo(
    () => pending.filter((record) => isUncertainRecord(record, nowTick)),
    [pending, nowTick]
  );

  // 若待确认消息已通过 SSE/历史记录或队列落库，自动解除提醒并清理输入框中残留的重复草稿。
  useEffect(() => {
    if (!sessionId || !uncertain.length) return;
    let resolvedAny = false;
    for (const record of uncertain) {
      if (submissionAlreadyDelivered(threadRows, queueEntries, record)) {
        try {
          submissions.forget(record);
          dropUncertainRollback(record.sessionId);
          useStore.getState().composerApi?.clearIfMatching?.(record.preview);
          resolvedAny = true;
        } catch (reconcileError) {
          console.debug('[submission-notice] 清理已送达凭据失败', reconcileError);
        }
      }
    }
    if (resolvedAny) {
      setPending(submissions.pending(sessionId));
    }
  }, [sessionId, uncertain, threadRows, queueEntries]);

  const runCheck = useCallback(async (manual: boolean) => {
    if (!sessionId || checkingRef.current) return;
    const targets = submissions.pending(sessionId).filter((record) => isUncertainRecord(record));
    if (!targets.length) return;
    checkingRef.current = true;
    setChecking(true);
    let anyResolved = false;
    try {
      for (const record of targets) {
        const result = await submissions.check(record);
        const store = useStore.getState();
        if (result.state === 'accepted') {
          anyResolved = true;
          dropUncertainRollback(record.sessionId);
          store.composerApi?.clearIfMatching?.(record.preview);
          store.showNotice('已确认上一条消息已送达并开始处理。');
        } else if (result.state === 'rejected') {
          anyResolved = true;
          const saved = takeUncertainRollback(record.sessionId);
          if (saved && store.sessionId === sessionId) {
            store.composerApi?.restoreDraftSnapshot?.(saved);
          }
          store.showNotice(`上一条消息未发送成功：${result.message || '请修改后重试。'}`);
        } else if (manual) {
          store.showNotice(result.message || '暂未收到服务器确认，稍后会自动重试核对。');
        }
      }
      if ((anyResolved || manual) && useStore.getState().sessionId === sessionId) {
        await useStore.getState().refreshWorkbench({ silent: true, full: true });
      }
    } finally {
      checkingRef.current = false;
      setChecking(false);
    }
  }, [sessionId]);

  // 后台只读自动退避核对（1.5s / 4.5s / 10s）+ 恢复聚焦/联网时自动核对。
  const uncertainKey = uncertain.map((item) => item.requestId).join(',');
  useEffect(() => {
    if (!sessionId || !uncertainKey) return undefined;
    const timers = AUTO_CHECK_DELAYS_MS.map((delay) => window.setTimeout(() => {
      void runCheck(false);
    }, delay));
    const onWake = () => { void runCheck(false); };
    window.addEventListener('focus', onWake);
    window.addEventListener('online', onWake);
    return () => {
      timers.forEach((id) => window.clearTimeout(id));
      window.removeEventListener('focus', onWake);
      window.removeEventListener('online', onWake);
    };
  }, [sessionId, uncertainKey, runCheck]);

  async function copyBroken() {
    const ok = await writeClipboard(submissions.exportCorrupted());
    useStore.getState().showNotice(ok ? '已复制损坏的提交凭据原文，可粘贴保存后再删除。' : '复制失败，请先在浏览器存储中查看这些键。');
  }

  const hasDuplicateDraft = Boolean(
    uncertain.length
    && composerApi
    && draftMatchesSubmission(composerApi.getText(), composerApi.attachmentIds?.().length || 0, uncertain[0].preview)
  );

  if (!uncertain.length && !broken.length && !error) return null;

  return <div className="submission-notice" role="status">
    {!!broken.length && <div className="submission-broken">
      <span>{`有 ${broken.length} 条提交凭据已损坏，无法确认属于哪个会话；已跳过，不会阻断其他会话发送。请先核对任务历史，保留原文后再删除。`}</span>
      <div>
        <Button size="sm" variant="ghost" label="复制损坏凭据" onClick={() => void copyBroken()} />
        <Button size="sm" variant="ghost" label="删除损坏记录" onClick={() => useStore.getState().askConfirm({
          title: '删除损坏的提交凭据',
          message: '这些记录无法解析，删除后无法再自动核对它们的提交结果。请确认已检查任务历史和消息队列，必要时先复制原文留存。',
          confirmText: '删除损坏记录', danger: true,
          onConfirm: () => {
            try {
              broken.forEach(item => submissions.forgetCorrupted(item.key));
              setBroken([]);
            } catch (e) { setError(errorInfo(e).message || '无法清理损坏凭据'); }
          }
        })} />
      </div>
    </div>}
    {(!!uncertain.length || error) && <div className="submission-pending">
      <div className="submission-pending-main">
        <span className="submission-pending-title">
          {error || (checking
            ? '正在核对上一条消息的发送状态…'
            : `有 ${uncertain.length} 条消息尚未收到服务器确认（可能已开始执行），不会自动重复发送。`)}
        </span>
        {!!uncertain.length && (
          <span className="submission-pending-preview" title={uncertain.map(item => item.preview).join('\n')}>
            消息摘要：{uncertain[0].preview}
          </span>
        )}
      </div>
      {!!uncertain.length && <div className="submission-pending-actions">
        <Button size="sm" variant="ghost" label={checking ? '核对中…' : '查询提交结果'} isDisabled={checking} onClick={() => void runCheck(true)} />
        {hasDuplicateDraft && (
          <Button
            size="sm"
            variant="ghost"
            label="清空重复草稿"
            isDisabled={checking}
            onClick={() => {
              useStore.getState().composerApi?.clearIfMatching?.(uncertain[0].preview);
            }}
          />
        )}
        <Button size="sm" variant="ghost" label="已核对，忽略" isDisabled={checking} onClick={() => useStore.getState().askConfirm({
          title: '解除待确认状态',
          message: '请先确认消息历史和排队列表中是否已出现该消息。解除后可继续发送新消息；此操作不会自动重发原消息。',
          confirmText: '确认解除',
          danger: true,
          onConfirm: () => {
            try {
              uncertain.forEach(record => {
                submissions.forget(record);
                dropUncertainRollback(record.sessionId);
              });
            } catch (e) { setError(errorInfo(e).message || '无法清理提交凭据'); }
          }
        })} />
      </div>}
    </div>}
  </div>;
}
