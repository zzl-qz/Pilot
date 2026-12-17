import assert from 'node:assert/strict';
import { readdirSync, readFileSync } from 'node:fs';
import { register } from 'node:module';
import { dirname, relative, resolve } from 'node:path';
import test from 'node:test';
import { fileURLToPath } from 'node:url';

const root = resolve(dirname(fileURLToPath(import.meta.url)), '..');
const srcDir = resolve(root, 'src');

register(
  'data:text/javascript,export async function load(url,context,nextLoad){if(url.endsWith(".css"))return{shortCircuit:true,format:"module",source:""};return nextLoad(url,context);}'
);

const { buildMcpAppSrcDoc } = await import('../src/components/mcp/McpAppFrame.tsx');
const { buildSandboxDocument, createSandboxWidgetId } = await import('../src/lib/content/sandbox-widget.ts');

function walkSourceFiles(dir, out = []) {
  for (const entry of readdirSync(dir, { withFileTypes: true })) {
    const full = resolve(dir, entry.name);
    if (entry.isDirectory()) {
      if (entry.name === 'generated' || entry.name === 'node_modules') continue;
      walkSourceFiles(full, out);
    } else if (/\.(ts|tsx|js|mjs)$/.test(entry.name) && !entry.name.includes('.test.')) {
      out.push(full);
    }
  }
  return out;
}

/**
 * 扫描单个 JS 正则源文本，检测重复分组内直接包含无界量词且无强制分隔符的指数回溯形态
 * （如 `(?:[^>"']+|...)*`、`(a+)+`、`([a-z]*)*`）。
 */
function findNestedUnboundedQuantifiers(pattern) {
  const issues = [];
  const stack = [];
  let i = 0;
  while (i < pattern.length) {
    const ch = pattern[i];
    if (ch === '\\') {
      if (stack.length) {
        const branch = stack[stack.length - 1].branches[stack[stack.length - 1].branches.length - 1];
        branch.atoms += 1;
      }
      i += 2;
    } else if (ch === '[') {
      if (stack.length) {
        const branch = stack[stack.length - 1].branches[stack[stack.length - 1].branches.length - 1];
        branch.atoms += 1;
      }
      i += 1;
      if (i < pattern.length && pattern[i] === '^') i += 1;
      if (i < pattern.length && pattern[i] === ']') i += 1;
      while (i < pattern.length) {
        if (pattern[i] === '\\') i += 2;
        else if (pattern[i] === ']') {
          i += 1;
          break;
        } else i += 1;
      }
    } else if (ch === '(') {
      let bodyStart = i + 1;
      if (pattern.startsWith('(?:', i) || pattern.startsWith('(?=', i) || pattern.startsWith('(?!', i)) {
        bodyStart = i + 3;
      } else if (pattern.startsWith('(?<=', i) || pattern.startsWith('(?<!', i)) {
        bodyStart = i + 4;
      } else if (pattern.startsWith('(?<', i)) {
        const gt = pattern.indexOf('>', i + 3);
        bodyStart = gt >= 0 ? gt + 1 : i + 3;
      }
      stack.push({ start: bodyStart, branches: [{ atoms: 0, hasUnbounded: false }] });
      i = bodyStart;
    } else if (ch === '|') {
      if (stack.length) {
        stack[stack.length - 1].branches.push({ atoms: 0, hasUnbounded: false });
      }
      i += 1;
    } else if (ch === ')') {
      const frame = stack.pop();
      let qStart = i + 1;
      let unbounded = false;
      let qRaw = '';
      if (qStart < pattern.length && (pattern[qStart] === '*' || pattern[qStart] === '+')) {
        unbounded = true;
        qRaw = pattern[qStart];
        qStart += 1;
        if (qStart < pattern.length && pattern[qStart] === '?') {
          qRaw += '?';
          qStart += 1;
        }
      } else if (qStart < pattern.length && pattern[qStart] === '{') {
        const m = /^\{(\d+),(\d*)\}\??/.exec(pattern.slice(qStart));
        if (m && (!m[2] || Number(m[2]) > 50)) {
          unbounded = true;
          qRaw = m[0];
          qStart += m[0].length;
        }
      }
      if (frame && unbounded) {
        const dangerous = frame.branches.some((branch) => branch.hasUnbounded && branch.atoms <= 1);
        if (dangerous) {
          issues.push(`(${pattern.slice(frame.start, i)})${qRaw}`);
        }
      }
      if (stack.length) {
        const parentBranch = stack[stack.length - 1].branches[stack[stack.length - 1].branches.length - 1];
        parentBranch.atoms += 1;
        if (unbounded) parentBranch.hasUnbounded = true;
      }
      i = qStart;
    } else if (ch === '*' || ch === '+') {
      if (stack.length) {
        const branch = stack[stack.length - 1].branches[stack[stack.length - 1].branches.length - 1];
        branch.hasUnbounded = true;
      }
      i += 1;
      if (i < pattern.length && pattern[i] === '?') i += 1;
    } else if (ch === '?') {
      i += 1;
    } else {
      if (stack.length) {
        const branch = stack[stack.length - 1].branches[stack[stack.length - 1].branches.length - 1];
        branch.atoms += 1;
      }
      i += 1;
    }
  }
  return issues;
}

function extractInlineRegexSources(source) {
  const results = [];
  const constants = new Map();
  const constDef = /\bconst\s+([A-Z][A-Z0-9_]*)\s*=\s*(['"])((?:\\.|(?!\2)[^\\\n])+)\2/g;
  for (const m of source.matchAll(constDef)) {
    constants.set(m[1], m[3].replace(/\\\\/g, '\\'));
  }
  const lines = source.split('\n');
  const regexLiteral = /(?:^|[=(:,[!?&|;\s])\/((?:\\.|\[(?:\\.|[^\]\\\n])*\]|[^/\\\n])+)\/[dgimsuvy]*/g;
  const newRegExpLiteral = /new\s+RegExp\(\s*['"]((?:\\.|[^'"\\\n])+)['"]/g;
  const newRegExpTemplate = /new\s+RegExp\(\s*`((?:\\.|[^`\\\n])+)`/g;
  for (let idx = 0; idx < lines.length; idx += 1) {
    const line = lines[idx];
    const trimmed = line.trim();
    if (trimmed.startsWith('//') || trimmed.startsWith('*') || trimmed.startsWith('/*')) continue;
    for (const m of line.matchAll(regexLiteral)) {
      const body = m[1];
      if (!body || body.startsWith('*')) continue;
      results.push({ line: idx + 1, pattern: body });
    }
    for (const m of line.matchAll(newRegExpLiteral)) {
      results.push({ line: idx + 1, pattern: m[1].replace(/\\\\/g, '\\') });
    }
    for (const m of line.matchAll(newRegExpTemplate)) {
      const expanded = m[1]
        .replace(/\$\{([A-Z][A-Z0-9_]*)\}/g, (_, name) => constants.get(name) ?? '')
        .replace(/\\\\/g, '\\');
      results.push({ line: idx + 1, pattern: expanded });
    }
  }
  return results;
}

test('前端 HTML 消毒正则对 50KB 未闭合标签与注释保持严格线性 O(n) 性能，且不误删普通 meta', () => {
  const widgetId = createSandboxWidgetId();
  const payloads = [
    '<meta ' + 'a'.repeat(50_000),
    '<base ' + 'b'.repeat(50_000),
    '<!doctype html ' + 'c'.repeat(50_000),
    '<html ' + 'd'.repeat(50_000),
    '<head ' + 'e'.repeat(50_000),
    '<meta data-x="' + 'f'.repeat(50_000),
    ' '.repeat(25_000) + '<!-- ' + 'g'.repeat(25_000)
  ];

  const started = performance.now();
  for (const payload of payloads) {
    const mcp = buildMcpAppSrcDoc(payload, 'text/html');
    assert.ok(mcp.includes('Content-Security-Policy'));
    const sbx = buildSandboxDocument(payload, { widgetId, theme: 'dark' });
    assert.ok(sbx.includes('Content-Security-Policy'));
  }
  const elapsedMs = performance.now() - started;
  assert.ok(elapsedMs < 1500, `50KB 对抗输入消毒耗时过长：${elapsedMs.toFixed(1)}ms`);

  // 含 "http-equiv" 文本但属性名并非 http-equiv 的普通 meta 不应被误删
  const benign = '<!doctype html><html><head><meta name="description" content="about http-equiv header"></head><body>ok</body></html>';
  const mcpBenign = buildMcpAppSrcDoc(benign, 'text/html');
  const sbxBenign = buildSandboxDocument(benign, { widgetId, theme: 'light' });
  assert.ok(mcpBenign.includes('name="description"'), 'McpAppFrame 不应误删普通 meta description');
  assert.ok(sbxBenign.includes('name="description"'), 'sandbox-widget 不应误删普通 meta description');
});

test('静态扫描：前端源码禁止单分支无界量词嵌套在重复分组内的指数 ReDoS 正则', () => {
  // 自测：确认检测器能准确拦截 `(?:[^>"']+|"[^"]*"|'[^']*')*` 等经典 ReDoS
  assert.ok(findNestedUnboundedQuantifiers('<meta\\b(?:[^>"\']+|"[^"]*"|\'[^\']*\')*>').length > 0);
  assert.ok(findNestedUnboundedQuantifiers('(a+)+').length > 0);
  assert.equal(findNestedUnboundedQuantifiers('<meta\\b[^>"\']*(?:(?:"[^"]*"|\'[^\']*\')[^>"\']*)*>').length, 0);

  const violations = [];
  for (const file of walkSourceFiles(srcDir)) {
    const src = readFileSync(file, 'utf8');
    for (const { line, pattern } of extractInlineRegexSources(src)) {
      const issues = findNestedUnboundedQuantifiers(pattern);
      if (issues.length > 0) {
        violations.push(`${relative(root, file)}:${line} -> ${issues.join(' | ')}`);
      }
    }
  }
  assert.deepEqual(violations, [], `检测到前端指数回溯风险正则：\n${violations.join('\n')}`);
});
