'use strict';

function validateConfig(raw) {
  const source = raw && typeof raw === 'object' ? raw : {};
  const errors = [];

  const host = typeof source.HOST === 'string' ? source.HOST.trim() : '';
  if (!host) errors.push('HOST is required');

  const portText = source.PORT == null ? '' : String(source.PORT).trim();
  const port = /^\d+$/.test(portText) ? Number(portText) : NaN;
  if (!Number.isInteger(port) || port < 1 || port > 65535) {
    errors.push('PORT must be an integer between 1 and 65535');
  }

  let debug = false;
  if (source.DEBUG !== undefined && String(source.DEBUG).trim() !== '') {
    const lower = String(source.DEBUG).trim().toLowerCase();
    if (lower === 'true') debug = true;
    else if (lower === 'false') debug = false;
    else errors.push('DEBUG must be true or false');
  }

  if (errors.length > 0) return { ok: false, errors };
  return { ok: true, config: { host, port, debug } };
}

module.exports = { validateConfig };
