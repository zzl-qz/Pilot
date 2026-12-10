// 已遵守 Clean Code 规范版本：v1.0
function logDefaultDiagnostic(kind, detail) {
  process.stderr.write(`[pilot-desktop][${kind}] ${detail}\n`);
}

function readDesktopClipboard(clipboard) {
  const image = typeof clipboard.readImage === 'function' ? clipboard.readImage() : null;
  return {
    text: String(clipboard.readText?.() || ''),
    html: String(clipboard.readHTML?.() || ''),
    rtf: String(clipboard.readRTF?.() || ''),
    imagePng: image && !image.isEmpty() ? image.toPNG().toString('base64') : ''
  };
}

function attachClipboardImage(payload, rawBase64, nativeImage, onDiagnostic) {
  if (typeof rawBase64 !== 'string' || rawBase64.length === 0) return;
  try {
    payload.image = nativeImage.createFromBuffer(Buffer.from(rawBase64, 'base64'));
  } catch (imageError) {
    onDiagnostic('clipboard-image-invalid', imageError instanceof Error ? imageError.message : String(imageError));
  }
}

function buildClipboardPayload(body, nativeImage, onDiagnostic) {
  const payload = {};
  if (typeof body?.text === 'string' && body.text.length > 0) payload.text = body.text;
  if (typeof body?.html === 'string' && body.html.length > 0) payload.html = body.html;
  if (typeof body?.rtf === 'string' && body.rtf.length > 0) payload.rtf = body.rtf;
  attachClipboardImage(payload, body?.imagePng, nativeImage, onDiagnostic);
  return payload;
}

function writeDesktopClipboard(clipboard, payload) {
  if (Object.keys(payload).length === 0) clipboard.clear();
  else clipboard.write(payload);
  return { ok: true };
}

/**
 * 创建 Electron 主进程剪贴板读写与恢复桥接器（去除浏览器端无效的 ClipboardItem 死分支）。
 *
 * @example
 * const bridge = createDesktopClipboardBridge({ clipboard, nativeImage });
 * const snapshot = await bridge.clipboardRead();
 */
export function createDesktopClipboardBridge({ clipboard, nativeImage, onDiagnostic = logDefaultDiagnostic }) {
  if (!clipboard || typeof clipboard.write !== 'function') {
    throw new TypeError(`Invalid clipboard "${String(clipboard)}": expected Electron clipboard object`);
  }
  return {
    async clipboardRead() {
      return readDesktopClipboard(clipboard);
    },
    async clipboardWrite(body) {
      const payload = buildClipboardPayload({ text: body?.text, html: body?.html }, nativeImage, onDiagnostic);
      return writeDesktopClipboard(clipboard, payload);
    },
    async clipboardRestore(body) {
      const payload = buildClipboardPayload(body, nativeImage, onDiagnostic);
      return writeDesktopClipboard(clipboard, payload);
    }
  };
}
