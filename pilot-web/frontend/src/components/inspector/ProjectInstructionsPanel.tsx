import { useCallback, useEffect, useState } from 'react';
import { api } from '../../api.js';
import { useStore } from '../../store.js';
import type { ProjectInstructionsPayload } from '../../types/api.js';
import { errorInfo } from '../../lib/errors.js';
import { shortcut } from '../../lib/interaction.js';
import { ActionButton } from '../ui/ActionButton.js';
import { EmptyState } from '../ui/EmptyState.js';
import { PanelHeader } from '../ui/PanelHeader.js';
import { StatusPill } from '../ui/StatusPill.js';

export function buildDraftInstructionsPrompt(workspace?: string | null): string {
  const scopeNote = workspace?.trim() ? `（工作区：\`${workspace.trim()}\`）` : '';
  return [
    `请检查当前仓库目录结构、主要模块、构建/测试命令与代码规范${scopeNote}，`,
    '在工作区根目录起草并写入一份简洁准确的 `AGENTS.md`（控制在 8000 字以内），仅列出可核实的项目约定、测试验证方式与禁用事项。'
  ].join('');
}

/** 会话旁项目说明面板：直接编辑工作区根目录 AGENTS.md，按仓库起草，并只读查看 .pilot/rules/*.md。 */
export function ProjectInstructionsPanel() {
  const sessionId = useStore((state) => state.sessionId);
  const workspace = useStore((state) => state.workspace || state.draftSession?.workspace || '');
  const running = useStore((state) => state.running);
  const [payload, setPayload] = useState<ProjectInstructionsPayload | null>(null);
  const [draft, setDraft] = useState('');
  const [loading, setLoading] = useState(false);
  const [saving, setSaving] = useState(false);
  const [drafting, setDrafting] = useState(false);
  const [error, setError] = useState('');

  const scopeReady = Boolean(sessionId || workspace.trim());

  const loadInstructions = useCallback(async () => {
    if (!scopeReady) {
      setPayload(null);
      setDraft('');
      setError('');
      return;
    }
    setLoading(true);
    setError('');
    try {
      const data = sessionId
        ? await api.instructions(sessionId)
        : await api.workspaceInstructions(workspace);
      setPayload(data);
      setDraft(data?.content ?? '');
    } catch (loadErr) {
      setError(errorInfo(loadErr).message || '读取 AGENTS.md 失败');
    } finally {
      setLoading(false);
    }
  }, [scopeReady, sessionId, workspace]);

  useEffect(() => {
    void loadInstructions();
  }, [loadInstructions]);

  const maxChars = payload?.maxChars || 8000;
  const savedContent = payload?.content ?? '';
  const dirty = draft !== savedContent;
  const overLimit = draft.length > maxChars;

  const handleSave = useCallback(async () => {
    if (!scopeReady || saving || overLimit) return;
    setSaving(true);
    setError('');
    try {
      const updated = sessionId
        ? await api.saveInstructions(sessionId, draft)
        : await api.saveWorkspaceInstructions(workspace, draft);
      setPayload(updated);
      setDraft(updated?.content ?? '');
      useStore.getState().showNotice(updated?.exists ? '已保存工作区 AGENTS.md' : '已清空并移除 AGENTS.md');
    } catch (saveErr) {
      const msg = errorInfo(saveErr).message || '保存 AGENTS.md 失败';
      setError(msg);
      useStore.getState().showNotice(`保存失败：${msg}`);
    } finally {
      setSaving(false);
    }
  }, [scopeReady, saving, overLimit, sessionId, workspace, draft]);

  const handleDraftByRepo = useCallback(async () => {
    if (!scopeReady || drafting) return;
    const prompt = buildDraftInstructionsPrompt(payload?.workspace || workspace);
    const state = useStore.getState();
    if (state.running || state.cancelling || state.pausing) {
      const composer = state.composerApi;
      if (composer) {
        const existing = typeof composer.getText === 'function' ? composer.getText() : '';
        composer.appendText(existing.trim() ? `\n\n${prompt}` : prompt);
        requestAnimationFrame(() => composer.focus());
        state.showNotice('当前任务运行中，已将按仓库起草 AGENTS.md 请求填入输入框');
      } else {
        state.showNotice('当前任务运行中，请稍候再起草项目说明');
      }
      return;
    }
    setDrafting(true);
    try {
      await state.submitInput(prompt);
    } finally {
      setDrafting(false);
    }
  }, [scopeReady, drafting, payload?.workspace, workspace]);

  if (!scopeReady) {
    return (
      <div id="panel-instructions" className="panel instructions-panel">
        <EmptyState
          borderless
          title="尚未绑定工作区"
          description="选择工作区或开始会话后，可在这里编辑根目录 AGENTS.md，并查看 .pilot/rules 规则文件。"
        />
      </div>
    );
  }

  const rules = payload?.rules || [];

  return (
    <div id="panel-instructions" className="panel instructions-panel">
      <PanelHeader
        compact
        headingAs="div"
        title="项目说明 (AGENTS.md)"
        meta={(
          <StatusPill size="sm" tone={payload?.exists ? 'ok' : 'neutral'}>
            {payload?.exists ? '已启用' : '未创建'}
          </StatusPill>
        )}
        actions={(
          <div className="instructions-toolbar-actions">
            <ActionButton
              id="instructions-draft-btn"
              size="xs"
              variant={payload?.exists ? 'ghost' : 'secondary'}
              label="按仓库起草"
              loading={drafting}
              loadingLabel="起草中"
              disabled={loading}
              onClick={() => { void handleDraftByRepo(); }}
            />
            <ActionButton
              id="instructions-refresh-btn"
              size="xs"
              variant="ghost"
              label="刷新"
              loading={loading}
              loadingLabel="刷新中"
              disabled={saving}
              onClick={() => { void loadInstructions(); }}
            />
            <ActionButton
              id="instructions-save-btn"
              size="xs"
              variant="primary"
              label="保存"
              loading={saving}
              loadingLabel="保存中"
              title={`保存工作区根目录 AGENTS.md (${shortcut('S')})`}
              disabled={!dirty || loading || overLimit}
              onClick={() => { void handleSave(); }}
            />
          </div>
        )}
      />

      {error && <p className="instructions-error" role="alert">{error}</p>}
      {payload?.truncated && (
        <p className="instructions-warn" role="status">
          当前 AGENTS.md 超过 {maxChars} 字，对话注入与此处仅加载前 {maxChars} 字，请精简后再保存以免误截断后续段落。
        </p>
      )}

      <div className="instructions-editor-section">
        <div className="instructions-meta-row">
          <code className="instructions-path" title={payload?.workspace || workspace}>
            {payload?.path || 'AGENTS.md'}
          </code>
          <span className={`instructions-char-count tabular-nums${overLimit ? ' is-over' : ''}`}>
            {draft.length} / {maxChars}
          </span>
        </div>

        {!payload?.exists && !draft.trim() && !loading && (
          <div className="instructions-empty-hint">
            <span>工作区根目录尚无 AGENTS.md。可直接编写项目规范，或点击「按仓库起草」让 Pilot 扫描仓库后生成。</span>
          </div>
        )}

        <textarea
          id="instructions-editor"
          className="instructions-textarea"
          aria-label="编辑工作区根目录 AGENTS.md"
          placeholder={`# 项目约定与工作流\n- 构建与测试命令\n- 目录职责与禁忌\n- 代码风格与提交规范\n\n（清空内容并保存将移除 AGENTS.md；${shortcut('S')} 保存）`}
          value={draft}
          disabled={loading || saving}
          rows={12}
          onChange={(event) => setDraft(event.target.value)}
          onKeyDown={(event) => {
            if (event.nativeEvent?.isComposing || event.keyCode === 229) return;
            if ((event.metaKey || event.ctrlKey) && !event.altKey && event.key.toLowerCase() === 's') {
              event.preventDefault();
              void handleSave();
            }
          }}
        />
      </div>

      <section className="instructions-rules-section" aria-label=".pilot/rules 规则清单">
        <div className="instructions-section-head">
          <span className="instructions-section-title">.pilot/rules 规则（{rules.length}）</span>
          <span className="instructions-section-sub">点击规则在侧栏只读查看</span>
        </div>
        {rules.length === 0 ? (
          <p className="instructions-muted">当前工作区 .pilot/rules 下暂无 Markdown 规则文件。</p>
        ) : (
          <ul className="instructions-rules-list">
            {rules.map((rule) => (
              <li key={rule.path} className="instructions-rule-item">
                <ActionButton
                  variant="ghost"
                  size="sm"
                  className="instructions-rule-btn"
                  label={rule.name}
                  title={`查看 ${rule.path}`}
                  onClick={() => { void useStore.getState().openPreview(rule.path); }}
                >
                  <span className="instructions-rule-name">{rule.name}</span>
                  {rule.preview && <span className="instructions-rule-preview">{rule.preview}</span>}
                </ActionButton>
              </li>
            ))}
          </ul>
        )}
      </section>

      <div className="instructions-memory-note" role="note">
        <span>
          项目说明会自动注入对话；长期记忆（Memory）继续由你在设置里人工审核采纳，不会自动写入。
        </span>
        <ActionButton
          size="xs"
          variant="ghost"
          label="记忆设置"
          disabled={running && false}
          onClick={() => useStore.getState().setUi({ settingsOpen: true, settingsSection: 'memory' })}
        />
      </div>
    </div>
  );
}
