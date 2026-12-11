import { useCallback, useEffect, useState } from 'react';
import { TextInput } from '@astryxdesign/core/TextInput';
import { apiJson } from '../api.js';
import { formatBytes } from '../lib/attachments/attachments.js';
import { errorInfo } from '../lib/errors.js';
import { Icon } from './Icon.jsx';
import { Modal } from './Modal.jsx';
import { ActionButton } from './ui/ActionButton.js';
import { StatusPill } from './ui/StatusPill.js';
import './ScratchSessionModal.css';

interface ScratchFileEntry {
  relativePath: string;
  sizeBytes: number;
  updatedAt: string;
}

interface ScratchExportResponse {
  sessionId: string;
  targetDir: string;
  copiedFiles: number;
  convertedToProject: boolean;
  projectId?: string | null;
  projectName?: string | null;
  scratchDeleted: boolean;
}

function targetDirPlaceholder(): string {
  const nav = globalThis.navigator as (Navigator & { userAgentData?: { platform?: string } }) | undefined;
  const raw = `${nav?.userAgentData?.platform || ''} ${nav?.platform || ''} ${nav?.userAgent || ''}`;
  return /windows|\bwin(?:32|64)\b/i.test(raw)
    ? '例如 D:\\workspace\\my-notes'
    : '例如 /Users/you/workspace/my-notes';
}

function formatUpdatedAt(value: string): string {
  if (!value) return '';
  const date = new Date(value);
  if (Number.isNaN(date.getTime())) return '';
  return date.toLocaleString('zh-CN', { month: '2-digit', day: '2-digit', hour: '2-digit', minute: '2-digit' });
}

export function ScratchSessionModal({
  sessionId,
  sessionTitle,
  onClose,
  onCompleted
}: {
  sessionId: string;
  sessionTitle: string;
  onClose: () => void;
  onCompleted: (result: { action: 'export' | 'project' | 'delete'; targetDir?: string; projectId?: string }) => void;
}) {
  const [files, setFiles] = useState<ScratchFileEntry[]>([]);
  const [loading, setLoading] = useState(true);
  const [loadError, setLoadError] = useState('');
  const [targetDir, setTargetDir] = useState('');
  const [projectName, setProjectName] = useState('');
  const [deleteScratchAfter, setDeleteScratchAfter] = useState(true);
  const [confirmDelete, setConfirmDelete] = useState(false);
  const [busy, setBusy] = useState<'export' | 'project' | 'delete' | ''>('');
  const [feedback, setFeedback] = useState<{ text: string; isError?: boolean } | null>(null);

  const loadFiles = useCallback(async (signal?: AbortSignal) => {
    setLoading(true);
    setLoadError('');
    try {
      const data = await apiJson<ScratchFileEntry[]>(
        `/api/sessions/${encodeURIComponent(sessionId)}/scratch/files`,
        { signal }
      );
      if (signal?.aborted) return;
      setFiles(Array.isArray(data) ? data : []);
    } catch (failure) {
      if (signal?.aborted) return;
      setLoadError(errorInfo(failure).message || '读取随手会话文件清单失败。');
    } finally {
      if (!signal?.aborted) setLoading(false);
    }
  }, [sessionId]);

  useEffect(() => {
    const controller = new AbortController();
    void loadFiles(controller.signal);
    return () => controller.abort();
  }, [loadFiles]);

  const trimmedTarget = targetDir.trim();
  const isBusy = Boolean(busy);
  const totalBytes = files.reduce((sum, item) => sum + (Number(item.sizeBytes) || 0), 0);

  async function runExport(convertToProject: boolean) {
    if (isBusy) return;
    if (!trimmedTarget) {
      setFeedback({ text: '请先填写目标目录的绝对路径。', isError: true });
      return;
    }
    const mode = convertToProject ? 'project' : 'export';
    setBusy(mode);
    setFeedback(null);
    setConfirmDelete(false);
    try {
      const response = await apiJson<ScratchExportResponse>(
        `/api/sessions/${encodeURIComponent(sessionId)}/scratch/export`,
        {
          method: 'POST',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({
            targetDir: trimmedTarget,
            convertToProject,
            projectName: projectName.trim() || undefined,
            deleteScratchAfter
          })
        }
      );
      onCompleted({
        action: mode,
        targetDir: response?.targetDir || trimmedTarget,
        ...(convertToProject && response?.projectId ? { projectId: response.projectId } : null)
      });
      onClose();
    } catch (failure) {
      setFeedback({
        text: errorInfo(failure).message || (convertToProject ? '转为正式项目失败。' : '导出文件失败。'),
        isError: true
      });
    } finally {
      setBusy('');
    }
  }

  async function runDelete() {
    if (isBusy) return;
    setBusy('delete');
    setFeedback(null);
    try {
      await apiJson<void>(`/api/sessions/${encodeURIComponent(sessionId)}/scratch`, { method: 'DELETE' });
      onCompleted({ action: 'delete' });
      onClose();
    } catch (failure) {
      setFeedback({ text: errorInfo(failure).message || '清空并删除随手会话失败。', isError: true });
    } finally {
      setBusy('');
    }
  }

  return (
    <Modal
      id="scratch-session-modal"
      title="整理随手会话"
      onClose={onClose}
      dismissible={!isBusy}
      purpose="form"
      width={580}
    >
      <div className="scratch-modal-body">
        <div className="scratch-modal-summary">
          <div className="scratch-modal-title-row">
            <strong className="scratch-modal-session-title">{sessionTitle || '随手会话'}</strong>
            <StatusPill tone="info" size="sm">项目外临时空间</StatusPill>
          </div>
          <p className="scratch-modal-subtitle">
            可将随手会话里生成的产物导出到本机目录、直接转为正式项目，或清空临时目录并删除该会话。
          </p>
        </div>

        <section className="scratch-files-section" aria-labelledby="scratch-files-heading">
          <div className="scratch-section-head">
            <div className="scratch-section-title">
              <h2 id="scratch-files-heading">已产生的文件</h2>
              {!loading && !loadError && (
                <span className="scratch-files-count">
                  {files.length > 0 ? `${files.length} 个文件 · ${formatBytes(totalBytes, '0 B')}` : '0 个文件'}
                </span>
              )}
            </div>
            <ActionButton
              id="scratch-files-refresh"
              size="xs"
              variant="ghost"
              label={loading ? '刷新中…' : '刷新'}
              icon={<Icon name="refresh" />}
              disabled={loading || isBusy}
              onClick={() => void loadFiles()}
            />
          </div>

          {loading && <p className="scratch-status" role="status">正在扫描临时目录…</p>}
          {!loading && loadError && (
            <div className="scratch-error-row" role="alert">
              <span>{loadError}</span>
              <ActionButton size="xs" variant="secondary" label="重试" disabled={isBusy} onClick={() => void loadFiles()} />
            </div>
          )}
          {!loading && !loadError && files.length === 0 && (
            <div className="scratch-empty-card" role="status">
              <strong>尚未产生文件</strong>
              <p>临时目录内还没有新文件；你仍可直接将此会话转为正式项目，或清空并删除随手会话。</p>
            </div>
          )}
          {!loading && !loadError && files.length > 0 && (
            <ul className="scratch-file-list" aria-label="随手会话产生的文件清单">
              {files.map((item) => (
                <li key={item.relativePath} className="scratch-file-item">
                  <code className="scratch-file-path" title={item.relativePath}>{item.relativePath}</code>
                  <span className="scratch-file-meta">
                    <span>{formatBytes(item.sizeBytes, '0 B')}</span>
                    {formatUpdatedAt(item.updatedAt) && <span>{formatUpdatedAt(item.updatedAt)}</span>}
                  </span>
                </li>
              ))}
            </ul>
          )}
        </section>

        <form
          className="scratch-form"
          onSubmit={(event) => {
            event.preventDefault();
            void runExport(false);
          }}
          onKeyDown={(event) => {
            if (event.key === 'Enter' && (event.nativeEvent.isComposing || event.keyCode === 229)) {
              event.preventDefault();
            }
          }}
        >
          <TextInput
            id="scratch-target-dir"
            label="目标目录（绝对路径）"
            size="lg"
            width="100%"
            placeholder={targetDirPlaceholder()}
            value={targetDir}
            isDisabled={isBusy}
            hasSpellCheck={false}
            autoComplete="off"
            onChange={(value) => {
              setTargetDir(value);
              if (feedback) setFeedback(null);
            }}
          />
          <TextInput
            id="scratch-project-name"
            label="项目名称（转为正式项目时可选）"
            size="lg"
            width="100%"
            placeholder={`留空默认使用目标目录名或「${sessionTitle || '随手会话'}」`}
            value={projectName}
            isDisabled={isBusy}
            autoComplete="off"
            onChange={setProjectName}
          />
          <label className="scratch-checkbox">
            <input
              type="checkbox"
              checked={deleteScratchAfter}
              disabled={isBusy}
              onChange={(event) => setDeleteScratchAfter(event.target.checked)}
            />
            <span>导出或转为正式项目后清理临时随手目录</span>
          </label>

          <div className="scratch-primary-actions">
            <ActionButton
              id="scratch-export-btn"
              type="submit"
              variant="secondary"
              label={busy === 'export' ? '正在导出…' : '导出文件到目录'}
              disabled={isBusy || !trimmedTarget}
              aria-busy={busy === 'export'}
            />
            <ActionButton
              id="scratch-convert-btn"
              type="button"
              variant="primary"
              label={busy === 'project' ? '正在转换…' : '转为正式项目'}
              disabled={isBusy || !trimmedTarget}
              aria-busy={busy === 'project'}
              onClick={() => void runExport(true)}
            />
          </div>
        </form>

        <section className="scratch-danger-section" aria-label="删除随手会话">
          {!confirmDelete ? (
            <div className="scratch-danger-row">
              <div className="scratch-danger-copy">
                <strong>不再需要此次临时尝试？</strong>
                <span>将永久删除会话记录及其临时目录中的所有文件。</span>
              </div>
              <ActionButton
                id="scratch-delete-btn"
                variant="danger"
                size="sm"
                label="清空并删除随手会话"
                disabled={isBusy}
                onClick={() => setConfirmDelete(true)}
              />
            </div>
          ) : (
            <div className="scratch-confirm-box" role="alert">
              <p>
                确定永久删除随手会话「{sessionTitle || '随手会话'}」
                {files.length > 0 ? `及其中的 ${files.length} 个临时文件` : ''}吗？此操作无法撤销。
              </p>
              <div className="scratch-confirm-actions">
                <ActionButton
                  id="scratch-delete-cancel"
                  size="sm"
                  variant="ghost"
                  label="取消"
                  disabled={isBusy}
                  onClick={() => setConfirmDelete(false)}
                />
                <ActionButton
                  id="scratch-delete-confirm"
                  size="sm"
                  variant="danger"
                  label={busy === 'delete' ? '正在删除…' : '确认清空并删除'}
                  disabled={isBusy}
                  aria-busy={busy === 'delete'}
                  onClick={() => void runDelete()}
                />
              </div>
            </div>
          )}
        </section>

        {feedback && (
          <p className={`scratch-feedback${feedback.isError ? ' is-error' : ''}`} role={feedback.isError ? 'alert' : 'status'}>
            {feedback.text}
          </p>
        )}
      </div>
    </Modal>
  );
}
