import type { ThreadRow } from '../types/thread.js';
import { resolveTurnBlocks } from './assistant-blocks.js';

/**
 * 把一次对话导出成 Markdown，方便归档、贴进 issue 或交给同事。
 * messages: [{ role: 'user' | 'assistant' | 'tools', text, summary }]
 */
export function buildTranscript({ title, workspace, exportedAt, messages }: { title?: string; workspace?: string; exportedAt?: string; messages?: { role: string; text?: string; summary?: string }[] }) {
  const lines = [`# ${String(title || '未命名对话').trim()}`, ''];
  if (workspace) {
    lines.push(`- 工作区：\`${workspace}\``);
  }
  if (exportedAt) {
    lines.push(`- 导出时间：${exportedAt}`);
  }
  if (workspace || exportedAt) {
    lines.push('');
  }
  const bodyLines: string[] = [];
  for (const message of Array.isArray(messages) ? messages : []) {
    const text = safeBody(String(message.text || '').trim(), 4000);
    if (message.role === 'tools') {
      if (message.summary) {
        bodyLines.push(`> 工具调用：${message.summary.replace(/\r?\n/g, ' ').trim()}`, '');
      }
    } else if (text) {
      bodyLines.push(message.role === 'user' ? '### 你' : '### Pilot', '', text, '');
    }
  }
  if (bodyLines.length) {
    lines.push('## 对话', '', ...bodyLines);
  }
  return redact(lines.join('\n').replace(/\n{3,}/g, '\n\n').trimEnd()) + '\n';
}

/** 按块序列导出线程 Markdown，与服务端 SessionExport 的块结构顺序保持一致。 */
export function buildThreadTranscript({ title, workspace, exportedAt, rows }: {
  title?: string;
  workspace?: string;
  exportedAt?: string;
  rows: readonly ThreadRow[];
}) {
  const messages: { role: string; text?: string; summary?: string }[] = [];
  for (const row of Array.isArray(rows) ? rows : []) {
    if (row.type === 'user') {
      messages.push({ role: 'user', text: row.text });
      continue;
    }
    if (row.type !== 'turn') continue;
    const blocks = resolveTurnBlocks(row);
    const pendingTools: string[] = [];
    const flushTools = () => {
      if (!pendingTools.length) return;
      messages.push({ role: 'tools', summary: pendingTools.join('；') });
      pendingTools.length = 0;
    };
    for (const block of blocks) {
      if (block.kind === 'tool' && block.toolCall && !block.toolCall.agentId) {
        const args = block.toolCall.args ? ` ${block.toolCall.args.replace(/\r?\n/g, ' ').trim()}` : '';
        pendingTools.push(`${block.toolCall.name}${args}`);
      } else if (block.kind === 'text' && block.text?.trim()) {
        flushTools();
        messages.push({ role: 'assistant', text: block.text });
      }
    }
    flushTools();
  }
  return buildTranscript({ title, workspace, exportedAt, messages });
}

function safeBody(text: string, limit: number) {
  const normalized = text.replace(/\r\n/g, '\n').replace(/\r/g, '\n');
  const clipped = normalized.length > limit ? `${normalized.slice(0, limit)}…` : normalized;
  const lines = clipped.split('\n');
  let fence = '';
  for (const line of lines) {
    const trimmed = line.trimStart();
    if (!fence) {
      const opening = /^(?:`{3,}|~{3,})/.exec(trimmed);
      if (opening) {
        const rest = trimmed.slice(opening[0].length);
        if (opening[0][0] === '`' && rest.includes('`')) continue;
        fence = opening[0];
      }
    } else if (new RegExp(`^${fence[0]}{${fence.length},}\\s*$`).test(trimmed)) {
      fence = '';
    }
  }
  return fence ? `${clipped}\n${fence}` : clipped;
}

function redact(text: string) {
  return text.replace(/(https?:\/\/)[^:/\s@]+:[^@/\s]+@/gi, '$1***:***@')
    .replace(/(Bearer\s+)[A-Za-z0-9._-]{8,}/gi, '$1***')
    .replace(/(sk-(?:proj-|ant-|or-)?)[A-Za-z0-9_-]{8,}/gi, '$1***')
    .replace(/(ghp_|github_pat_)[A-Za-z0-9_]{8,}/gi, '$1***')
    .replace(/(xox[baprs]-)[A-Za-z0-9-]{10,}/gi, '$1***')
    .replace(/(AIza)[A-Za-z0-9_-]{20,}/gi, '$1***')
    .replace(/(AKIA)[A-Z0-9]{12,}/gi, '$1***')
    .replace(/(["']?(?:(?:api|access|secret|private)[_-]?key|token|secret|password|passwd)["']?\s*[:=]\s*["']?)[^"'\s,}()（）]{4,}/gi, '$1***');
}

/** 触发浏览器保存。没有下载能力时返回 false，调用方改走复制。 */
export function saveTextFile(
  text: string,
  fileName: string,
  doc: Document | null | undefined,
  mimeType = 'text/markdown;charset=utf-8'
) {
  if (!doc || typeof doc.createElement !== 'function' || !doc.body) return false;
  const link = doc.createElement('a');
  if (typeof link.download !== 'string' || typeof URL.createObjectURL !== 'function') return false;
  const url = URL.createObjectURL(new Blob([text], { type: mimeType }));
  try {
    link.href = url;
    link.download = fileName;
    doc.body.append(link);
    link.click();
    return true;
  } catch {
    return false;
  } finally {
    link.remove();
    // 下载由浏览器异步接手，立即释放可能得到空下载。
    setTimeout(() => URL.revokeObjectURL(url), 60_000);
  }
}

/** 文件名里不能出现的字符替换掉，并限制长度。 */
export function transcriptFileName(title: unknown, date = new Date()) {
  const safe = String(title || '对话').replace(/[\\/:*?"<>|\p{Cc}\s]+/gu, '-').replace(/^-+|-+$/g, '').slice(0, 40) || '对话';
  const stamp = date.toISOString().slice(0, 10);
  return `pilot-${safe}-${stamp}.md`;
}
