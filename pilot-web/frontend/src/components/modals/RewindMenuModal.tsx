import { useEffect, useState } from 'react';
import type { UserRow } from '../../types/thread.js';
import { useStore } from '../../store.js';
import { Modal } from '../Modal.jsx';
import { ActionButton } from '../ui/ActionButton.js';

export interface RewindMenuEntry {
  sequence: number;
  text: string;
  steered?: boolean;
}

/** 提取可回退的用户消息列表（保留时间正序中的序号并倒序呈现最近条目）。 */
export function extractRewindEntries(rows: readonly { type: string; sequence?: number | null; text?: string; steered?: boolean }[]): RewindMenuEntry[] {
  const list: RewindMenuEntry[] = [];
  for (const row of rows) {
    if (row.type !== 'user' || row.sequence == null) continue;
    const text = (row as UserRow).text?.trim() || '（仅附件或空文本）';
    list.push({ sequence: row.sequence, text, steered: Boolean((row as UserRow).steered) });
  }
  return list.reverse();
}

/**
 * 双击空输入框 Esc 呼出的消息回退菜单：
 * 列出历史用户输入，并支持「代码和对话 / 只退代码 / 只退对话 / 从这里摘要 / 从这里分支」。
 */
export function RewindMenuModal() {
  const rows = useStore((state) => state.thread.rows);
  const running = useStore((state) => state.running);
  const historyRevision = useStore((state) => state.historyRevision);
  const entries = extractRewindEntries(rows);
  const [selectedSequence, setSelectedSequence] = useState<number | null>(() => entries[0]?.sequence ?? null);
  const [busyAction, setBusyAction] = useState('');

  useEffect(() => {
    if (entries.length === 0) {
      setSelectedSequence(null);
      return;
    }
    if (selectedSequence == null || !entries.some((entry) => entry.sequence === selectedSequence)) {
      setSelectedSequence(entries[0].sequence);
    }
  }, [entries, selectedSequence]);

  const close = () => {
    if (busyAction) return;
    useStore.getState().setUi({ rewindMenuOpen: false });
  };

  const activeEntry = entries.find((entry) => entry.sequence === selectedSequence) || entries[0] || null;

  const moveSelection = (delta: number) => {
    if (!entries.length) return;
    const currentIdx = Math.max(0, entries.findIndex((item) => item.sequence === activeEntry?.sequence));
    const nextIdx = (currentIdx + delta + entries.length) % entries.length;
    setSelectedSequence(entries[nextIdx].sequence);
  };

  const openCheckpointFor = (sequence: number) => {
    useStore.getState().setUi({ rewindMenuOpen: false });
    void useStore.getState().openCheckpoint(sequence);
  };

  const summarizeFrom = async (sequence: number) => {
    setBusyAction('summarize');
    try {
      await useStore.getState().summarizeFromCheckpoint(sequence, historyRevision ?? undefined);
    } finally {
      setBusyAction('');
    }
  };

  return (
    <Modal
      id="rewind-menu-modal"
      title="回退或摘要历史消息"
      width={620}
      dismissible={!busyAction}
      onClose={close}
      footer={
        <>
          <ActionButton variant="secondary" label="关闭" disabled={Boolean(busyAction)} onClick={close} />
          {activeEntry && (
            <>
              <ActionButton
                id="rewind-menu-summarize"
                variant="secondary"
                label={busyAction === 'summarize' ? '正在生成摘要…' : '从这里摘要'}
                disabled={Boolean(busyAction) || running}
                onClick={() => void summarizeFrom(activeEntry.sequence)}
              />
              <ActionButton
                id="rewind-menu-open-checkpoint"
                variant="primary"
                label="选择回退范围（代码 / 对话 / 分支）"
                disabled={Boolean(busyAction)}
                onClick={() => openCheckpointFor(activeEntry.sequence)}
              />
            </>
          )}
        </>
      }
    >
      <div
        className="rewind-menu-body"
        onKeyDown={(event) => {
          if (event.key === 'ArrowDown') {
            event.preventDefault();
            moveSelection(1);
          } else if (event.key === 'ArrowUp') {
            event.preventDefault();
            moveSelection(-1);
          } else if (event.key === 'Enter' && activeEntry && !busyAction) {
            event.preventDefault();
            openCheckpointFor(activeEntry.sequence);
          }
        }}
      >
        {entries.length === 0 ? (
          <p className="panel-empty">当前会话还没有可回退的用户消息。</p>
        ) : (
          <>
            <p className="checkpoint-hint">选择你发过的一句话：可继续决定「代码和对话一起撤 / 只撤代码 / 只撤对话 / 另开分支」，或直接「从这里摘要」。</p>
            <div className="rewind-menu-list" role="listbox" aria-label="已发送的用户消息">
              {entries.map((entry) => {
                const selected = entry.sequence === activeEntry?.sequence;
                return (
                  <ActionButton
                    key={entry.sequence}
                    variant={selected ? 'primary' : 'ghost'}
                    size="sm"
                    width="100%"
                    className={`rewind-menu-item${selected ? ' is-selected' : ''}`}
                    role="option"
                    aria-selected={selected}
                    label={entry.text}
                    onClick={() => setSelectedSequence(entry.sequence)}
                  >
                    <span className="rewind-menu-seq tabular-nums">#{entry.sequence}</span>
                    {entry.steered && <span className="rewind-menu-badge">纠正</span>}
                    <span className="rewind-menu-text">{entry.text}</span>
                  </ActionButton>
                );
              })}
            </div>
          </>
        )}
      </div>
    </Modal>
  );
}
