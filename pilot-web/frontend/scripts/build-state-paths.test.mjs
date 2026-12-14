import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import test from 'node:test';

import { resolveBuildStatePaths } from './build.mjs';

test('resolveBuildStatePaths uses .pilot when writable on host', () => {
  const repo = fs.mkdtempSync(path.join(os.tmpdir(), 'pilot-build-host-'));
  try {
    const frontendRoot = path.join(repo, 'pilot-web', 'frontend');
    fs.mkdirSync(frontendRoot, { recursive: true });

    const resolved = resolveBuildStatePaths(frontendRoot);
    assert.equal(resolved.sandboxFallback, false);
    assert.equal(resolved.lock, path.join(repo, '.pilot', 'frontend-build.lock'));
    assert.equal(resolved.stamp, path.join(repo, '.pilot', 'frontend-build.sha256'));
    assert.equal(resolved.buildTemp, path.join(repo, '.pilot', 'tmp', 'frontend-build'));
    assert.equal(fs.existsSync(resolved.buildTemp), true);
  } finally {
    fs.rmSync(repo, { recursive: true, force: true });
  }
});

test('resolveBuildStatePaths falls back to pilot-web/target when .pilot is read-only in sandbox', () => {
  for (const code of ['EPERM', 'EACCES', 'EROFS']) {
    const repo = fs.mkdtempSync(path.join(os.tmpdir(), `pilot-build-${code}-`));
    try {
      const frontendRoot = path.join(repo, 'pilot-web', 'frontend');
      fs.mkdirSync(frontendRoot, { recursive: true });
      const pilotRoot = path.join(repo, '.pilot');
      const fakeFs = {
        ...fs,
        mkdirSync(target, options) {
          if (path.resolve(target).startsWith(pilotRoot)) {
            const err = new Error(`mock ${code}`);
            err.code = code;
            throw err;
          }
          return fs.mkdirSync(target, options);
        },
        openSync(target, flags) {
          if (path.resolve(target).startsWith(pilotRoot)) {
            const err = new Error(`mock ${code}`);
            err.code = code;
            throw err;
          }
          return fs.openSync(target, flags);
        }
      };

      const resolved = resolveBuildStatePaths(frontendRoot, { fsModule: fakeFs });
      assert.equal(resolved.sandboxFallback, true, `应针对 ${code} 自动回退`);
      assert.equal(resolved.lock, path.join(repo, 'pilot-web', 'target', 'frontend-build-state', 'frontend-build.lock'));
      assert.equal(resolved.stamp, path.join(repo, 'pilot-web', 'target', 'frontend-build-state', 'frontend-build.sha256'));
      assert.equal(resolved.buildTemp, path.join(repo, 'pilot-web', 'target', 'frontend-build-state', 'tmp'));
      assert.equal(fs.existsSync(resolved.buildTemp), true);
    } finally {
      fs.rmSync(repo, { recursive: true, force: true });
    }
  }
});

test('resolveBuildStatePaths propagates unexpected non-permission errors', () => {
  const repo = fs.mkdtempSync(path.join(os.tmpdir(), 'pilot-build-enospc-'));
  try {
    const frontendRoot = path.join(repo, 'pilot-web', 'frontend');
    fs.mkdirSync(frontendRoot, { recursive: true });
    const fakeFs = {
      ...fs,
      mkdirSync() {
        const err = new Error('no space left on device');
        err.code = 'ENOSPC';
        throw err;
      }
    };
    assert.throws(() => resolveBuildStatePaths(frontendRoot, { fsModule: fakeFs }), { code: 'ENOSPC' });
  } finally {
    fs.rmSync(repo, { recursive: true, force: true });
  }
});
