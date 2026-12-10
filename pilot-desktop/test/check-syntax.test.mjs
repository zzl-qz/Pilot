// 已遵守 Clean Code 规范版本：v1.0
import assert from 'node:assert/strict';
import { mkdirSync, mkdtempSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import path from 'node:path';
import test from 'node:test';
import { checkDesktopSyntax } from '../scripts/check-syntax.mjs';

test('checkDesktopSyntax checks valid modules and skips dot/build directories', () => {
  const tempRoot = mkdtempSync(path.join(tmpdir(), 'pilot-syntax-ok-'));
  try {
    writeFileSync(path.join(tempRoot, 'good.mjs'), 'export const answer = 42;\n');
    mkdirSync(path.join(tempRoot, '.pilot'), { recursive: true });
    writeFileSync(path.join(tempRoot, '.pilot', 'broken-runtime.mjs'), 'export const = ;\n');
    mkdirSync(path.join(tempRoot, 'node_modules'), { recursive: true });
    writeFileSync(path.join(tempRoot, 'node_modules', 'broken-dep.mjs'), 'export const = ;\n');

    assert.equal(checkDesktopSyntax(tempRoot), 1);
  } finally {
    rmSync(tempRoot, { recursive: true, force: true });
  }
});

test('checkDesktopSyntax throws on syntax errors and invalid rootDir inputs', () => {
  const tempRoot = mkdtempSync(path.join(tmpdir(), 'pilot-syntax-bad-'));
  try {
    writeFileSync(path.join(tempRoot, 'bad.mjs'), 'export function broken( {\n');
    assert.throws(() => checkDesktopSyntax(tempRoot));
    assert.throws(() => checkDesktopSyntax(''), /expected non-empty directory path/);
    assert.throws(() => checkDesktopSyntax(path.join(tempRoot, 'missing')), /expected an existing directory/);
  } finally {
    rmSync(tempRoot, { recursive: true, force: true });
  }
});
