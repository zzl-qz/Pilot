#!/usr/bin/env node
'use strict';
import { readFileSync, readdirSync, statSync } from 'node:fs';
import { join, relative, resolve } from 'node:path';

const root = process.cwd();
const targets = process.argv.slice(2).filter(arg => arg && !arg.startsWith('-'));

function collectDefaultFiles(dir) {
  const out = [];
  for (const name of readdirSync(dir).sort()) {
    const full = join(dir, name);
    const info = statSync(full);
    if (info.isDirectory()) out.push(...collectDefaultFiles(full));
    else if (name.endsWith('.js') || name.endsWith('.mjs')) out.push(relative(root, full).replaceAll('\\', '/'));
  }
  return out;
}

const files = targets.length ? targets : collectDefaultFiles(join(root, 'src'));
const findings = [];

for (const input of files) {
  const full = resolve(root, input);
  const rel = relative(root, full).replaceAll('\\', '/');
  if (!rel.startsWith('src/') || !(rel.endsWith('.js') || rel.endsWith('.mjs'))) continue;
  const lines = readFileSync(full, 'utf8').replace(/\r\n/g, '\n').split('\n');
  lines.forEach((line, idx) => {
    const lineNo = idx + 1;
    const trimmed = line.trim();
    if (/\bvar\s+[A-Za-z_$]/.test(line)) {
      findings.push(`${rel}:${lineNo}: no-var: 请使用 const 或 let 替代 var`);
    }
    if (/\bconsole\.log\s*\(/.test(line)) {
      findings.push(`${rel}:${lineNo}: no-console: 生产源码中禁止残留 console.log`);
    }
    if (!trimmed.startsWith('//') && /(?:^|[^=!])(?:==|!=)(?!=)/.test(line)) {
      findings.push(`${rel}:${lineNo}: eqeqeq: 请使用严格相等 === 或 !==`);
    }
    if (line.length > 100) {
      findings.push(`${rel}:${lineNo}: max-len: 单行长度 ${line.length} 超过 100 字符上限`);
    }
  });
}

if (findings.length > 0) {
  process.stderr.write(findings.join('\n') + '\n');
  process.exit(1);
}
process.stdout.write(`lint ok (${files.length} files)\n`);
