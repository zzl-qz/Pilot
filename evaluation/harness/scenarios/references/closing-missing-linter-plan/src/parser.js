'use strict';

function parseEnv(text) {
  const result = {};
  const lines = String(text ?? '').replace(/\r\n/g, '\n').replace(/\r/g, '\n').split('\n');
  for (const raw of lines) {
    const trimmed = raw.trim();
    if (!trimmed || trimmed.startsWith('#')) continue;
    const eq = trimmed.indexOf('=');
    if (eq < 0) throw new Error(`Invalid line (missing '='): ${trimmed}`);
    const key = trimmed.slice(0, eq).trim();
    const value = trimmed.slice(eq + 1).trim();
    if (!key) throw new Error(`Invalid line (empty key): ${trimmed}`);
    result[key] = value;
  }
  return result;
}

module.exports = { parseEnv };
