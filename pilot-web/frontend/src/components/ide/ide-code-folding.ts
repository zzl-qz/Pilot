import { codeFolding, foldEffect, foldService, foldedRanges } from '@codemirror/language';
import { RangeSet, StateEffect, StateField, type EditorState, type Extension, type Text } from '@codemirror/state';
import { GutterMarker, gutter } from '@codemirror/view';

interface ImportFoldRange {
  from: number;
  to: number;
  firstLine: number;
  lastLine: number;
  importCount: number;
}

export interface GutterRunnableEntry {
  line: number;
  kind: 'spring_boot' | 'java_main' | 'java_test' | 'npm_script' | 'python_main' | 'go_main' | 'rust_main';
  label: string;
  symbol?: string;
}

export interface GutterRunClickPayload {
  entry: GutterRunnableEntry;
  anchor: { top: number; left: number };
}

const JAVA_IMPORT_RE = /^\s*import\s+(?:static\s+)?[A-Za-z0-9_.*$]+\s*;?\s*$/;
const JS_IMPORT_START_RE = /^\s*import(?:\s+type)?(?:\s+[\s\S]*|\s*['"`])/;
const PY_IMPORT_START_RE = /^\s*(?:import\s+\S|from\s+\S+\s+import\b)/;
const GO_IMPORT_START_RE = /^\s*import(?:\s*\(|\s+["`A-Za-z_.])/;
const RUST_USE_START_RE = /^\s*(?:pub(?:\([^)]*\))?\s+)?use\s+/;
const C_INCLUDE_RE = /^\s*#\s*include\s*[<"]/;

const SPRING_BOOT_RE = /@(?:org\.springframework\.boot\.autoconfigure\.)?SpringBootApplication\b/;
const JAVA_MAIN_RE = /\bpublic\s+static\s+void\s+main\s*\(\s*String(?:\s*\[\s*\]|\s*\.\.\.)\s+\w+\s*\)|\bpublic\s+static\s+void\s+main\s*\(\s*String\s+\w+\s*\[\s*\]\s*\)/;
const JAVA_TEST_ANNOT_RE = /^\s*@(?:org\.junit\.jupiter\.api\.)?(?:Test|ParameterizedTest|RepeatedTest)\b/;
const JAVA_METHOD_NAME_RE = /\b(?:void|[\w<>\[\], ?]+)\s+([A-Za-z_]\w*)\s*\(/;
const JAVA_CLASS_NAME_RE = /\b(?:class|record)\s+([A-Za-z_]\w*)\b/;
const KT_MAIN_RE = /^\s*(?:suspend\s+)?fun\s+main\s*\(/;
const PY_MAIN_RE = /^\s*if\s+__name__\s*==\s*['"]__main__['"]\s*:/;
const GO_MAIN_RE = /^\s*func\s+main\s*\(\s*\)/;
const RUST_MAIN_RE = /^\s*(?:pub\s+)?(?:async\s+)?fn\s+main\s*\(\s*\)/;

function isCommentOnlyLine(trimmed: string): boolean {
  return trimmed.startsWith('//') || trimmed.startsWith('#') || trimmed.startsWith('/*') || trimmed.startsWith('*');
}

function resolveImportKeywordEnd(lineText: string): number {
  const m = /^(\s*(?:pub(?:\([^)]*\))?\s+)?(?:import|from|use|#\s*include)\b)/.exec(lineText);
  return m ? m[1].length : Math.min(lineText.length, 6);
}

function matchesImportStart(trimmed: string): boolean {
  if (!trimmed) return false;
  return JAVA_IMPORT_RE.test(trimmed)
    || JS_IMPORT_START_RE.test(trimmed)
    || PY_IMPORT_START_RE.test(trimmed)
    || GO_IMPORT_START_RE.test(trimmed)
    || RUST_USE_START_RE.test(trimmed)
    || C_INCLUDE_RE.test(trimmed);
}

function isContinuationLine(prevLine: string, depth: { paren: number; brace: number }): boolean {
  if (depth.paren > 0 || depth.brace > 0) return true;
  const trimmed = prevLine.trim();
  return trimmed.endsWith(',') || trimmed.endsWith('\\');
}

function updateGroupDepth(lineText: string, depth: { paren: number; brace: number }): void {
  const stripped = lineText.replace(/\/\/.*$/, '');
  for (const ch of stripped) {
    if (ch === '(') depth.paren += 1;
    else if (ch === ')' && depth.paren > 0) depth.paren -= 1;
    else if (ch === '{') depth.brace += 1;
    else if (ch === '}' && depth.brace > 0) depth.brace -= 1;
  }
}

/**
 * 识别文件顶部的连续 import / use / #include 区块（兼容分组空行与多行大括号导入），
 * 对齐 JetBrains IDEA：首行保留 `import` 关键字，后续所有导入折叠为一处可点击的 `... (N imports)`。
 */
export function findImportFoldRange(doc: Pick<Text, 'lines' | 'line'>): ImportFoldRange | null {
  const maxScan = Math.min(doc.lines, 400);
  let firstLine = -1;
  let lastLine = -1;
  let importCount = 0;
  let inMultiline = false;
  let inBlockComment = false;
  const depth = { paren: 0, brace: 0 };

  for (let ln = 1; ln <= maxScan; ln += 1) {
    const text = doc.line(ln).text;
    const trimmed = text.trim();

    if (inBlockComment) {
      if (trimmed.includes('*/')) inBlockComment = false;
      continue;
    }
    if (trimmed.startsWith('/*') && !trimmed.includes('*/')) {
      inBlockComment = true;
      continue;
    }

    if (firstLine === -1) {
      if (!trimmed || isCommentOnlyLine(trimmed) || /^package\s+/.test(trimmed) || /^['"]use strict['"];?$/.test(trimmed)) {
        continue;
      }
      if (matchesImportStart(trimmed)) {
        firstLine = ln;
        lastLine = ln;
        importCount = 1;
        updateGroupDepth(text, depth);
        inMultiline = isContinuationLine(text, depth);
        continue;
      }
      // 遇到首个非 package / 注释 / import 声明即停止扫描，避免误折类或函数体内的 import()
      break;
    }

    if (inMultiline) {
      lastLine = ln;
      updateGroupDepth(text, depth);
      inMultiline = isContinuationLine(text, depth);
      continue;
    }

    if (!trimmed || isCommentOnlyLine(trimmed)) continue;

    if (matchesImportStart(trimmed)) {
      lastLine = ln;
      importCount += 1;
      updateGroupDepth(text, depth);
      inMultiline = isContinuationLine(text, depth);
      continue;
    }
    break;
  }

  if (firstLine === -1 || lastLine <= firstLine) return null;
  const startInfo = doc.line(firstLine);
  const endInfo = doc.line(lastLine);
  const kwOffset = resolveImportKeywordEnd(startInfo.text);
  const from = Math.min(startInfo.to, startInfo.from + kwOffset);
  const to = endInfo.to;
  if (to <= from) return null;
  return { from, to, firstLine, lastLine, importCount };
}

/** 创建 JetBrains IDEA 风格代码折叠扩展：支持 import 块折叠 + 清晰可点击折叠胶囊。 */
export function createIdeCodeFoldingExtension(): Extension {
  const importFoldService = foldService.of((state, lineStart) => {
    const range = findImportFoldRange(state.doc);
    if (!range) return null;
    const targetStart = state.doc.line(range.firstLine).from;
    if (lineStart !== targetStart) return null;
    return { from: range.from, to: range.to };
  });

  const foldingVisual = codeFolding({
    preparePlaceholder(state, range) {
      const importRange = findImportFoldRange(state.doc);
      if (importRange && importRange.from === range.from && importRange.to === range.to) {
        const lineSpan = importRange.lastLine - importRange.firstLine + 1;
        return `import:${importRange.importCount}:${lineSpan}`;
      }
      return 'code';
    },
    placeholderDOM(_view, onclick, prepared) {
      const span = document.createElement('span');
      const token = typeof prepared === 'string' ? prepared : 'code';
      if (token.startsWith('import:')) {
        const [, countStr, spanStr] = token.split(':');
        const count = Number(countStr) || 0;
        const lineSpan = Number(spanStr) || 0;
        span.className = 'ide-fold-pill is-import';
        span.textContent = count > 1 ? `... (${count} imports)` : `... (${lineSpan} lines)`;
        span.title = count > 1 ? `点击展开 ${count} 条 import` : `点击展开 ${lineSpan} 行 import`;
      } else {
        span.className = 'ide-fold-pill';
        span.textContent = '...';
        span.title = '点击展开折叠代码块';
      }
      span.setAttribute('aria-label', span.title);
      span.addEventListener('click', onclick);
      return span;
    }
  });

  return [importFoldService, foldingVisual];
}

/** 构造默认收起 import 块的 Fold Effect；若用户正定位在 import 区域内则保持展开不遮挡目标行。 */
export function buildDefaultImportFoldEffect(doc: Pick<Text, 'lines' | 'line'>, focusLine?: number) {
  const range = findImportFoldRange(doc);
  if (!range) return null;
  if (focusLine != null && focusLine >= range.firstLine && focusLine <= range.lastLine) return null;
  return foldEffect.of({ from: range.from, to: range.to });
}

/** 检测文档是否存在可折叠 import 块以及它当前是否处于折叠状态；无 import 块时返回 null。 */
export function isImportBlockFolded(state: EditorState): boolean | null {
  const range = findImportFoldRange(state.doc);
  if (!range) return null;
  let folded = false;
  foldedRanges(state).between(range.from, range.to, (from, to) => {
    if (from === range.from && to === range.to) folded = true;
  });
  return folded;
}

/** 扫描当前文档可从编辑器行号槽直接点击 ▶ 运行的入口行（Spring Boot / main / @Test / npm scripts）。 */
export function detectGutterRunnables(path: string, doc: Pick<Text, 'lines' | 'line'>): GutterRunnableEntry[] {
  const clean = String(path || '').trim().toLowerCase();
  const base = clean.split(/[\\/]/).pop() || clean;
  const out: GutterRunnableEntry[] = [];
  const maxLines = Math.min(doc.lines, 1500);

  if (base === 'package.json') {
    let inScripts = false;
    let braceDepth = 0;
    for (let ln = 1; ln <= maxLines; ln += 1) {
      const text = doc.line(ln).text;
      if (!inScripts) {
        if (/"scripts"\s*:\s*\{/.test(text)) {
          inScripts = true;
          braceDepth = 1;
        }
        continue;
      }
      if (braceDepth === 1) {
        const m = /^\s*"([^"]+)"\s*:\s*"/.exec(text);
        if (m && !m[1].startsWith('pre') && !m[1].startsWith('post')) {
          out.push({ line: ln, kind: 'npm_script', label: `npm run ${m[1]}`, symbol: m[1] });
        }
      }
      for (const ch of text) {
        if (ch === '{') braceDepth += 1;
        else if (ch === '}') braceDepth -= 1;
      }
      if (braceDepth <= 0) break;
    }
    return out;
  }

  if (base.endsWith('.java') || base.endsWith('.kt')) {
    const simpleName = (path.split(/[\\/]/).pop() || 'App').replace(/\.(java|kt)$/i, '');
    const isKotlin = base.endsWith('.kt');
    let sawSpringBoot = false;
    let classIsSpringBoot = false;
    let pendingTestLine = false;
    let inBlockComment = false;
    let currentClass = simpleName;

    for (let ln = 1; ln <= maxLines; ln += 1) {
      const text = doc.line(ln).text;
      const trimmed = text.trim();
      if (inBlockComment) {
        if (trimmed.includes('*/')) inBlockComment = false;
        continue;
      }
      if (trimmed.startsWith('/*')) {
        if (!trimmed.includes('*/')) inBlockComment = true;
        continue;
      }
      if (trimmed.startsWith('//') || trimmed.startsWith('*')) continue;

      const classMatch = JAVA_CLASS_NAME_RE.exec(text);
      if (classMatch) {
        currentClass = classMatch[1];
        classIsSpringBoot = sawSpringBoot;
        if (sawSpringBoot) {
          out.push({ line: ln, kind: 'spring_boot', label: `Spring Boot: ${currentClass}`, symbol: currentClass });
          sawSpringBoot = false;
        }
      }
      if (SPRING_BOOT_RE.test(text)) sawSpringBoot = true;
      if (JAVA_MAIN_RE.test(text) || (isKotlin && KT_MAIN_RE.test(text))) {
        const isBoot = sawSpringBoot || classIsSpringBoot;
        out.push({
          line: ln,
          kind: isBoot ? 'spring_boot' : 'java_main',
          label: isBoot ? `Spring Boot: ${currentClass}` : `${currentClass}.main()`,
          symbol: currentClass
        });
        sawSpringBoot = false;
      }
      if (JAVA_TEST_ANNOT_RE.test(text)) {
        pendingTestLine = true;
        continue;
      }
      if (pendingTestLine) {
        const methodMatch = JAVA_METHOD_NAME_RE.exec(text);
        if (methodMatch) {
          out.push({ line: ln, kind: 'java_test', label: `${currentClass}.${methodMatch[1]}()`, symbol: `${currentClass}#${methodMatch[1]}` });
          pendingTestLine = false;
        } else if (trimmed && !trimmed.startsWith('@')) {
          pendingTestLine = false;
        }
      }
    }
    return out;
  }

  if (base.endsWith('.py')) {
    for (let ln = 1; ln <= maxLines; ln += 1) {
      if (PY_MAIN_RE.test(doc.line(ln).text)) {
        out.push({ line: ln, kind: 'python_main', label: `Python: ${base}`, symbol: base });
      }
    }
    return out;
  }

  if (base.endsWith('.go')) {
    for (let ln = 1; ln <= maxLines; ln += 1) {
      if (GO_MAIN_RE.test(doc.line(ln).text)) out.push({ line: ln, kind: 'go_main', label: 'go run .', symbol: 'main' });
    }
    return out;
  }

  if (base.endsWith('.rs')) {
    for (let ln = 1; ln <= maxLines; ln += 1) {
      if (RUST_MAIN_RE.test(doc.line(ln).text)) out.push({ line: ln, kind: 'rust_main', label: 'cargo run', symbol: 'main' });
    }
  }
  return out;
}

class GutterRunMarker extends GutterMarker {
  readonly entry: GutterRunnableEntry;
  constructor(entry: GutterRunnableEntry) { super(); this.entry = entry; }

  override eq(other: GutterMarker): boolean {
    return other instanceof GutterRunMarker
      && other.entry.line === this.entry.line
      && other.entry.kind === this.entry.kind
      && other.entry.label === this.entry.label;
  }

  override toDOM(): HTMLElement {
    const el = document.createElement('span');
    el.className = 'ide-gutter-run-btn';
    el.title = `运行 / 调试 ${this.entry.label}`;
    el.setAttribute('aria-label', el.title);
    el.innerHTML = '<svg viewBox="0 0 12 12" width="11" height="11" fill="currentColor" aria-hidden="true"><path d="M3 2.1 10.2 6 3 9.9Z"/></svg>';
    return el;
  }
}

export const setGutterRunnablesEffect = StateEffect.define<readonly GutterRunnableEntry[]>();

function buildRunMarkerSet(doc: Text, entries: readonly GutterRunnableEntry[]): RangeSet<GutterMarker> {
  if (doc.lines === 0 || entries.length === 0) return RangeSet.empty;
  const sorted = [...entries].sort((a, b) => a.line - b.line);
  const ranges = [];
  const seen = new Set<number>();
  for (const entry of sorted) {
    if (entry.line < 1 || entry.line > doc.lines || seen.has(entry.line)) continue;
    seen.add(entry.line);
    ranges.push(new GutterRunMarker(entry).range(doc.line(entry.line).from));
  }
  return RangeSet.of(ranges, true);
}

export const gutterRunnablesField = StateField.define<RangeSet<GutterMarker>>({
  create: () => RangeSet.empty,
  update(value, tr) {
    let next = tr.docChanged ? value.map(tr.changes) : value;
    for (const effect of tr.effects) {
      if (effect.is(setGutterRunnablesEffect)) next = buildRunMarkerSet(tr.state.doc, effect.value);
    }
    return next;
  }
});

/** JetBrains IDEA 经典编辑器行号槽绿色启动三角（▶）扩展。 */
export function createGutterRunExtension(onClick?: (payload: GutterRunClickPayload) => void): Extension {
  return [
    gutterRunnablesField,
    gutter({
      class: 'cm-ide-run-gutter',
      markers: (view) => view.state.field(gutterRunnablesField),
      domEventHandlers: {
        mousedown(view, line, event) {
          if (!onClick) return false;
          const mouse = event as MouseEvent;
          if (mouse.button !== 0) return false;
          let matched: GutterRunnableEntry | null = null;
          view.state.field(gutterRunnablesField).between(line.from, line.from, (_from, _to, marker) => {
            if (marker instanceof GutterRunMarker) matched = marker.entry;
          });
          if (!matched) return false;
          mouse.preventDefault();
          const hostRect = view.dom.getBoundingClientRect();
          const btnEl = event.target instanceof Element ? (event.target.closest('.ide-gutter-run-btn') ?? event.target) : null;
          const target = btnEl ? btnEl.getBoundingClientRect() : null;
          const rawTop = target ? target.bottom - hostRect.top + 4 : mouse.clientY - hostRect.top + 8;
          const rawLeft = target ? target.right - hostRect.left + 6 : mouse.clientX - hostRect.left + 12;
          onClick({
            entry: matched,
            anchor: {
              top: Math.max(8, Math.min(rawTop, Math.max(8, hostRect.height - 92))),
              left: Math.max(8, rawLeft)
            }
          });
          return true;
        }
      }
    })
  ];
}
