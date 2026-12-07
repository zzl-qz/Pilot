import { writeFileAtomic } from './desktop-shell.mjs';

export async function saveSessionMarkdown(name, text, showSaveDialog) {
  if (typeof name !== 'string' || !/^pilot-[^\\/:*?"<>|\p{Cc}]+\.md$/u.test(name) || name.length > 128
      || typeof text !== 'string') throw new Error('无效的会话导出文件');

  const { canceled, filePath } = await showSaveDialog({
    title: '导出会话', defaultPath: name, filters: [{ name: 'Markdown', extensions: ['md'] }]
  });
  if (canceled || !filePath) return { ok: true, canceled: true };
  // 同目录写完再替换，磁盘满时保留用户选择覆盖的原文件，且兼容 Windows 瞬时占锁重试。
  await writeFileAtomic(filePath, text, { mode: 0o600, createDir: false });
  return { ok: true, path: filePath };
}
