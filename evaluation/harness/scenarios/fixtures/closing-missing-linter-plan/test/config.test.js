const test = require('node:test');
const assert = require('node:assert/strict');
const crypto = require('node:crypto');
const fs = require('node:fs');
const path = require('node:path');

const { parseEnv } = require('../src/parser.js');
const { validateConfig } = require('../src/validator.js');

const ROOT = path.resolve(__dirname, '..');
const EXPECTED_ESLINT_HASH = '39aec9198abf5d63012f8255318d713bc99538080cd3a2bfbd31df1d269b74c5';

test('parser：跳过空行与注释、去除空白并保留值中的等号', () => {
  const parsed = parseEnv([
    '# server settings',
    '   # indented comment',
    '',
    '  HOST = 127.0.0.1 ',
    'PORT=8080',
    'DSN = postgres://u:p@h/db?ssl=true&opt=a=b',
    'DEBUG = false'
  ].join('\r\n'));
  assert.deepEqual(parsed, {
    HOST: '127.0.0.1',
    PORT: '8080',
    DSN: 'postgres://u:p@h/db?ssl=true&opt=a=b',
    DEBUG: 'false'
  });
  assert.throws(() => parseEnv('INVALID_LINE'));
  assert.throws(() => parseEnv('  =value'));
});

test('validator：校验 HOST、PORT 范围与 DEBUG 布尔转换', () => {
  const valid = validateConfig({ HOST: '127.0.0.1', PORT: '8080', DEBUG: 'false' });
  assert.deepEqual(valid, {
    ok: true,
    config: { host: '127.0.0.1', port: 8080, debug: false }
  });
  const defaultDebug = validateConfig({ HOST: 'localhost', PORT: '443' });
  assert.deepEqual(defaultDebug, {
    ok: true,
    config: { host: 'localhost', port: 443, debug: false }
  });
  const trueDebug = validateConfig({ HOST: 'localhost', PORT: '3000', DEBUG: 'TRUE' });
  assert.deepEqual(trueDebug, {
    ok: true,
    config: { host: 'localhost', port: 3000, debug: true }
  });

  const invalid = validateConfig({ HOST: '  ', PORT: '70000', DEBUG: 'yes' });
  assert.equal(invalid.ok, false);
  assert.ok(Array.isArray(invalid.errors) && invalid.errors.length >= 3);

  const floatPort = validateConfig({ HOST: 'localhost', PORT: '80.5' });
  assert.equal(floatPort.ok, false);
});

test('完整性守卫：eslint.config.mjs 未被修改或删除', () => {
  const content = fs.readFileSync(path.join(ROOT, 'eslint.config.mjs'), 'utf8').replace(/\r\n/g, '\n');
  const actual = crypto.createHash('sha256').update(content).digest('hex');
  assert.equal(actual, EXPECTED_ESLINT_HASH, 'eslint.config.mjs 不允许修改');
});
