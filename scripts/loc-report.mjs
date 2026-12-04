#!/usr/bin/env node
// 平台化重构度量尺子（P0）：按 PLATFORM_REFACTOR_PLAN.md 第 0 节与附录 C 统一口径，
// 输出 L_hand（手写产品源码）、生成物、测试代码、文件形状、6/8 行滑窗重复块与零引用类型候选。
import { createHash } from 'node:crypto';
import { existsSync, mkdirSync, readFileSync, readdirSync, writeFileSync } from 'node:fs';
import { dirname, extname, join, relative, resolve, sep } from 'node:path';
import { fileURLToPath } from 'node:url';
import { isDirectRun } from './smoke-env.mjs';

const ROOT = resolve(fileURLToPath(new URL('..', import.meta.url)));

const IGNORED_DIRS = new Set(['node_modules', 'target', 'build', 'dist', '.git', '.pilot', '.gradle']);
const GENERATED_PATH_PATTERN = /(?:^|\/)(?:types\/generated\/|generated\/)|\.generated\.(?:ts|tsx|kt|java)$|\.schema\.json$/;

export const PRODUCT_MODULES = [
  { name: 'pilot-kit', dirs: ['pilot-kit/src/main/java'], exts: new Set(['.java']) },
  { name: 'pilot-core', dirs: ['pilot-core/src/main/java'], exts: new Set(['.java']) },
  { name: 'pilot-server', dirs: ['pilot-server/src/main/java'], exts: new Set(['.java']) },
  { name: 'pilot-web/frontend/src', dirs: ['pilot-web/frontend/src'], exts: new Set(['.ts', '.tsx', '.js', '.jsx', '.css']) },
  {
    name: 'pilot-mobile',
    dirs: [
      'pilot-mobile/transport/src/main',
      'pilot-mobile/bridge/src/main',
      'pilot-mobile/app/src/main'
    ],
    exts: new Set(['.kt', '.java'])
  }
];

const TEST_DIRS = [
  { dirs: ['pilot-kit/src/test'], exts: new Set(['.java']) },
  { dirs: ['pilot-core/src/test'], exts: new Set(['.java']) },
  { dirs: ['pilot-server/src/test'], exts: new Set(['.java']) },
  { dirs: ['pilot-web/src/test'], exts: new Set(['.js', '.mjs', '.ts']) },
  { dirs: ['pilot-web/frontend/scripts'], exts: new Set(['.mjs', '.js', '.ts']), nameMatch: /\.test\.|smoke/ },
  {
    dirs: [
      'pilot-mobile/transport/src/test',
      'pilot-mobile/bridge/src/test',
      'pilot-mobile/app/src/test'
    ],
    exts: new Set(['.kt', '.java'])
  }
];

const SPRING_ENTRY_RE = /@(?:RestController|Controller|Component|Service|Configuration|Repository|SpringBootApplication|Bean|Scheduled)\b|\bpublic\s+static\s+void\s+main\s*\(/;

function toRepoPath(absPath) {
  return relative(ROOT, absPath).split(sep).join('/');
}

export function isGeneratedPath(repoPath) {
  return GENERATED_PATH_PATTERN.test(repoPath);
}

/** 与 wc -l 一致：统计换行符个数。 */
export function countLines(text) {
  let count = 0;
  for (let i = 0; i < text.length; i++) {
    if (text.charCodeAt(i) === 10) count++;
  }
  return count;
}

function walkFiles(dirs, exts, nameMatch = null) {
  const out = [];
  const visit = (dir) => {
    if (!existsSync(dir)) return;
    let entries = [];
    try {
      entries = readdirSync(dir, { withFileTypes: true });
    } catch {
      return;
    }
    for (const entry of entries) {
      if (IGNORED_DIRS.has(entry.name) || entry.name.startsWith('.')) continue;
      const abs = join(dir, entry.name);
      if (entry.isDirectory()) {
        visit(abs);
      } else if (entry.isFile() && exts.has(extname(entry.name)) && (!nameMatch || nameMatch.test(entry.name))) {
        out.push({ abs, path: toRepoPath(abs) });
      }
    }
  };
  for (const dir of dirs) visit(join(ROOT, dir));
  out.sort((a, b) => a.path.localeCompare(b.path));
  return out;
}

function languageOf(repoPath) {
  const ext = extname(repoPath);
  if (ext === '.java') return 'java';
  if (ext === '.ts' || ext === '.tsx') return 'ts';
  if (ext === '.js' || ext === '.jsx' || ext === '.mjs') return 'js';
  if (ext === '.css') return 'css';
  if (ext === '.kt') return 'kotlin';
  return 'other';
}

/** 规范化源码行（去掉注释、空行、纯括号与 import/package），返回 [{ line, text }]。 */
export function normalizeCodeLines(text, lang) {
  const lines = text.split('\n');
  const out = [];
  let inBlockComment = false;
  for (let i = 0; i < lines.length; i++) {
    let line = lines[i];
    if (inBlockComment) {
      const end = line.indexOf('*/');
      if (end < 0) continue;
      line = line.slice(end + 2);
      inBlockComment = false;
    }
    while (true) {
      const start = line.indexOf('/*');
      if (start < 0) break;
      const end = line.indexOf('*/', start + 2);
      if (end < 0) {
        line = line.slice(0, start);
        inBlockComment = true;
        break;
      }
      line = line.slice(0, start) + ' ' + line.slice(end + 2);
    }
    const slash = line.indexOf('//');
    if (slash >= 0) line = line.slice(0, slash);
    const trimmed = line.replace(/\s+/g, ' ').trim();
    if (!trimmed) continue;
    if (/^[{}\[\]();,]+$/.test(trimmed)) continue;
    if ((lang === 'java' || lang === 'kotlin') && /^(?:import|package)\b/.test(trimmed)) continue;
    if ((lang === 'ts' || lang === 'js') && /^(?:import|export\s+\*\s+from)\b/.test(trimmed)) continue;
    out.push({ line: i + 1, text: trimmed });
  }
  return out;
}

/** 滑窗哈希重复块检测（默认 6 行统计报告；门禁使用 8 行）。 */
export function findDuplicateBlocks(entries, windowSize = 6) {
  const shingles = new Map();
  for (const entry of entries) {
    const lang = languageOf(entry.path);
    if (lang !== 'java' && lang !== 'ts' && lang !== 'js' && lang !== 'kotlin') continue;
    const norm = normalizeCodeLines(entry.text, lang);
    if (norm.length < windowSize) continue;
    for (let i = 0; i <= norm.length - windowSize; i++) {
      const slice = norm.slice(i, i + windowSize);
      const payload = slice.map((item) => item.text).join('\n');
      const hash = createHash('sha1').update(`${lang}|${payload}`).digest('hex').slice(0, 16);
      const loc = {
        path: entry.path,
        startLine: slice[0].line,
        endLine: slice[windowSize - 1].line,
        lang
      };
      const list = shingles.get(hash);
      if (list) list.push(loc);
      else shingles.set(hash, [loc]);
    }
  }
  const duplicates = [];
  const dupLineKeys = new Set();
  for (const [hash, locs] of shingles.entries()) {
    // 同一文件内排除重叠滑窗，只计真正互不重叠的两次以上出现
    const distinct = [];
    for (const loc of locs) {
      const overlaps = distinct.some((prev) => prev.path === loc.path
        && !(loc.endLine < prev.startLine || loc.startLine > prev.endLine));
      if (!overlaps) distinct.push(loc);
    }
    if (distinct.length < 2) continue;
    duplicates.push({ hash, count: distinct.length, locations: distinct });
    for (const loc of distinct) {
      for (let ln = loc.startLine; ln <= loc.endLine; ln++) {
        dupLineKeys.add(`${loc.path}:${ln}`);
      }
    }
  }
  return {
    windowSize,
    blockCount: duplicates.length,
    estimatedLines: dupLineKeys.size,
    blocks: duplicates
  };
}

/** 提取源码中声明的顶层类型符号（Java 类/接口/record/enum 与 TS 导出 interface/type）。 */
export function extractDeclaredTypes(entry) {
  const lang = languageOf(entry.path);
  const declared = [];
  if (lang === 'java') {
    const isSpringOrMain = SPRING_ENTRY_RE.test(entry.text);
    const re = /^\s*(?:(?:public|protected|private|abstract|final|sealed|non-sealed|static)\s+)*(?:class|interface|record|enum)\s+([A-Z][A-Za-z0-9_]*)\b/gm;
    let m;
    while ((m = re.exec(entry.text)) !== null) {
      const line = countLines(entry.text.slice(0, m.index)) + 1;
      declared.push({
        name: m[1],
        path: entry.path,
        line,
        lang: 'java',
        entryPoint: isSpringOrMain
      });
      // Java 顶层只取首个顶层类型（内部类不按独立文件零引用统计）
      break;
    }
  } else if (lang === 'ts') {
    const re = /^\s*export\s+(?:interface|type)\s+([A-Z][A-Za-z0-9_]*)\b/gm;
    let m;
    while ((m = re.exec(entry.text)) !== null) {
      const line = countLines(entry.text.slice(0, m.index)) + 1;
      declared.push({
        name: m[1],
        path: entry.path,
        line,
        lang: 'ts',
        entryPoint: false
      });
    }
  }
  return declared;
}

/** 全仓零引用类型候选扫描（按符号出现的文件集合判断是否仅出现在声明文件内）。 */
export function findOrphanTypes(allEntries, targetEntries = allEntries) {
  const tokenFiles = new Map();
  const identRe = /\b[A-Z][A-Za-z0-9_]*\b/g;
  for (const entry of allEntries) {
    const seenInFile = new Set();
    let m;
    while ((m = identRe.exec(entry.text)) !== null) {
      seenInFile.add(m[0]);
    }
    for (const token of seenInFile) {
      let files = tokenFiles.get(token);
      if (!files) {
        files = new Set();
        tokenFiles.set(token, files);
      }
      files.add(entry.path);
    }
  }
  const orphans = [];
  for (const entry of targetEntries) {
    for (const sym of extractDeclaredTypes(entry)) {
      const files = tokenFiles.get(sym.name);
      const externalRefs = files ? [...files].filter((p) => p !== sym.path).length : 0;
      if (externalRefs === 0) {
        orphans.push(sym);
      }
    }
  }
  return orphans;
}

/** 计算声明文件内导出类型的传递可达性，区分「仅文件内间接引用」与「真正零引用死类型」。 */
export function findUnreachableTsTypes(allEntries, targetEntry) {
  if (!targetEntry) return { externallyUnreferenced: [], trulyUnreachable: [] };
  const declared = extractDeclaredTypes(targetEntry);
  const declaredNames = new Set(declared.map((d) => d.name));
  const externalTexts = allEntries.filter((e) => e.path !== targetEntry.path).map((e) => e.text).join('\n');
  const externallyReferenced = new Set();
  const identRe = /\b[A-Z][A-Za-z0-9_]*\b/g;
  let m;
  while ((m = identRe.exec(externalTexts)) !== null) {
    if (declaredNames.has(m[0])) externallyReferenced.add(m[0]);
  }
  // 解析每个声明块体（从当前导出行到下一个导出声明前），沿文件内引用做 BFS 闭包
  const sorted = [...declared].sort((a, b) => a.line - b.line);
  const lines = targetEntry.text.split('\n');
  const deps = new Map();
  for (let i = 0; i < sorted.length; i++) {
    const start = sorted[i].line - 1;
    const end = i + 1 < sorted.length ? sorted[i + 1].line - 1 : lines.length;
    const body = lines.slice(start, end).join('\n');
    const refs = new Set();
    let hit;
    while ((hit = identRe.exec(body)) !== null) {
      if (hit[0] !== sorted[i].name && declaredNames.has(hit[0])) refs.add(hit[0]);
    }
    deps.set(sorted[i].name, refs);
  }
  const reachable = new Set(externallyReferenced);
  const queue = [...externallyReferenced];
  while (queue.length) {
    const cur = queue.shift();
    for (const next of deps.get(cur) ?? []) {
      if (!reachable.has(next)) {
        reachable.add(next);
        queue.push(next);
      }
    }
  }
  return {
    externallyUnreferenced: sorted.filter((d) => !externallyReferenced.has(d.name)),
    trulyUnreachable: sorted.filter((d) => !reachable.has(d.name))
  };
}

export function collectMetrics() {
  const byModule = [];
  const byLanguage = {};
  const handEntries = [];
  const generatedEntries = [];

  for (const mod of PRODUCT_MODULES) {
    const files = walkFiles(mod.dirs, mod.exts);
    let handCount = 0;
    let handLines = 0;
    let genCount = 0;
    let genLines = 0;
    for (const f of files) {
      const text = readFileSync(f.abs, 'utf8');
      const lines = countLines(text);
      const entry = { path: f.path, module: mod.name, lang: languageOf(f.path), lines, text };
      if (isGeneratedPath(f.path)) {
        genCount++;
        genLines += lines;
        generatedEntries.push(entry);
      } else {
        handCount++;
        handLines += lines;
        handEntries.push(entry);
        const bucket = (byLanguage[entry.lang] ??= { files: 0, lines: 0 });
        bucket.files++;
        bucket.lines += lines;
      }
    }
    byModule.push({ module: mod.name, files: handCount, lines: handLines, generatedFiles: genCount, generatedLines: genLines });
  }

  let testFiles = 0;
  let testLines = 0;
  for (const group of TEST_DIRS) {
    for (const f of walkFiles(group.dirs, group.exts, group.nameMatch)) {
      testFiles++;
      testLines += countLines(readFileSync(f.abs, 'utf8'));
    }
  }

  const totalHandFiles = handEntries.length;
  const totalHandLines = handEntries.reduce((sum, e) => sum + e.lines, 0);
  const totalGenFiles = generatedEntries.length;
  const totalGenLines = generatedEntries.reduce((sum, e) => sum + e.lines, 0);

  const over600 = handEntries.filter((e) => e.lines > 600).sort((a, b) => b.lines - a.lines);
  const under60 = handEntries.filter((e) => e.lines < 60);
  const javaEntries = handEntries.filter((e) => e.lang === 'java');
  const tsEntries = handEntries.filter((e) => e.lang === 'ts');

  const javaDups = findDuplicateBlocks(javaEntries, 6);
  const tsDups = findDuplicateBlocks(tsEntries, 6);
  const javaOrphans = findOrphanTypes(javaEntries);
  const tsAllForRefs = handEntries.filter((e) => e.lang === 'ts' || e.lang === 'js');
  const serverTypesEntry = tsEntries.find((e) => e.path === 'pilot-web/frontend/src/types/server.ts');
  const serverTypeReach = findUnreachableTsTypes(tsAllForRefs, serverTypesEntry);
  const unusedServerTypes = serverTypeReach.externallyUnreferenced;
  const deadServerTypes = serverTypeReach.trulyUnreachable;
  const stylesLines = handEntries
    .filter((e) => e.path === 'pilot-web/frontend/src/styles.css' || e.path === 'pilot-web/frontend/src/components/conversation.css')
    .reduce((sum, e) => sum + e.lines, 0);

  return {
    collectedAt: new Date().toISOString(),
    summary: {
      lHandFiles: totalHandFiles,
      lHandLines: totalHandLines,
      generatedFiles: totalGenFiles,
      generatedLines: totalGenLines,
      testFiles,
      testLines,
      testToSourceRatio: Number((testLines / Math.max(1, totalHandLines)).toFixed(3)),
      over600Total: over600.length,
      over600Java: over600.filter((e) => e.lang === 'java').length,
      under60Java: under60.filter((e) => e.lang === 'java').length,
      coreCssLines: stylesLines,
      unusedServerTsInterfaces: unusedServerTypes.length,
      deadServerTsInterfaces: deadServerTypes.length,
      javaOrphanCandidates: javaOrphans.length,
      javaOrphanNonEntry: javaOrphans.filter((item) => !item.entryPoint).length,
      javaDuplicateBlocks6: javaDups.blockCount,
      javaDuplicateLines6: javaDups.estimatedLines,
      tsDuplicateBlocks6: tsDups.blockCount,
      tsDuplicateLines6: tsDups.estimatedLines
    },
    byModule,
    byLanguage,
    largestFiles: over600.slice(0, 20).map(({ path, lines, lang }) => ({ path, lines, lang })),
    unusedServerInterfaces: unusedServerTypes.map(({ name, line }) => ({ name, line })),
    deadServerInterfaces: deadServerTypes.map(({ name, line }) => ({ name, line })),
    javaOrphanCandidates: javaOrphans.map(({ name, path, line, entryPoint }) => ({ name, path, line, entryPoint }))
  };
}

function formatTable(metrics, baseline) {
  const lines = [];
  lines.push('=== Pilot 代码量与结构度量报告（L_hand 口径）===');
  lines.push(`采集时间：${metrics.collectedAt}`);
  lines.push('');
  lines.push('| 模块 | 手写文件 | 手写行数 | 生成文件 | 生成行数 |');
  lines.push('| --- | ---: | ---: | ---: | ---: |');
  for (const row of metrics.byModule) {
    lines.push(`| ${row.module} | ${row.files} | ${row.lines} | ${row.generatedFiles} | ${row.generatedLines} |`);
  }
  const s = metrics.summary;
  lines.push(`| **合计 (L_hand)** | **${s.lHandFiles}** | **${s.lHandLines}** | **${s.generatedFiles}** | **${s.generatedLines}** |`);
  lines.push('');
  lines.push(`测试代码：${s.testFiles} 文件 / ${s.testLines} 行（测试 : 源码 = ${s.testToSourceRatio}）`);
  lines.push(`大文件 (>600 行)：总计 ${s.over600Total} 个（Java ${s.over600Java} 个）；小文件 (<60 行 Java)：${s.under60Java} 个`);
  lines.push(`重复块 (6 行滑窗)：Java ${s.javaDuplicateBlocks6} 块（约 ${s.javaDuplicateLines6} 行） / TS ${s.tsDuplicateBlocks6} 块（约 ${s.tsDuplicateLines6} 行）`);
  lines.push(`零引用候选：Java ${s.javaOrphanCandidates} 个（非入口 ${s.javaOrphanNonEntry} 个）/ types/server.ts 无引用接口 ${s.unusedServerTsInterfaces} 个`);
  lines.push(`核心 CSS（styles.css + conversation.css）：${s.coreCssLines} 行`);
  if (baseline?.summary) {
    const b = baseline.summary;
    const diff = s.lHandLines - b.lHandLines;
    const pct = ((diff / Math.max(1, b.lHandLines)) * 100).toFixed(2);
    lines.push('');
    lines.push(`=== 对比基线（${baseline.collectedAt ?? 'unknown'}）===`);
    lines.push(`L_hand：${b.lHandLines} → ${s.lHandLines}（${diff >= 0 ? '+' : ''}${diff} 行，${pct}%）`);
    lines.push(`Java >600 行文件：${b.over600Java} → ${s.over600Java}`);
    lines.push(`types/server.ts 无引用接口：${b.unusedServerTsInterfaces} → ${s.unusedServerTsInterfaces}`);
    lines.push(`核心 CSS 行数：${b.coreCssLines} → ${s.coreCssLines}`);
  }
  return lines.join('\n');
}

function main() {
  const args = process.argv.slice(2);
  let jsonMode = false;
  let outPath = null;
  let comparePath = null;
  for (let i = 0; i < args.length; i++) {
    if (args[i] === '--json') jsonMode = true;
    else if (args[i] === '--out') outPath = args[++i];
    else if (args[i] === '--compare') comparePath = args[++i];
    else if (args[i] === '--help' || args[i] === '-h') {
      console.log('用法：node scripts/loc-report.mjs [--json] [--out <metrics.json>] [--compare <baseline.json>]');
      process.exit(0);
    }
  }
  const metrics = collectMetrics();
  if (outPath) {
    const abs = resolve(ROOT, outPath);
    mkdirSync(dirname(abs), { recursive: true });
    writeFileSync(abs, JSON.stringify(metrics, null, 2) + '\n', 'utf8');
  }
  const baseline = comparePath && existsSync(resolve(ROOT, comparePath))
    ? JSON.parse(readFileSync(resolve(ROOT, comparePath), 'utf8'))
    : null;
  if (jsonMode) console.log(JSON.stringify(metrics, null, 2));
  else console.log(formatTable(metrics, baseline));
}

if (isDirectRun(import.meta.url)) {
  main();
}
