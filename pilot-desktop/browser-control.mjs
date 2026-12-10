import { createServer } from 'node:http';

const MAX_BODY_BYTES = 1024 * 1024;

function readBody(request) {
  return new Promise((resolve, reject) => {
    const chunks = [];
    let bytes = 0;
    let tooLarge = false;
    request.on('data', (chunk) => {
      if (tooLarge) return;
      bytes += chunk.length;
      if (bytes > MAX_BODY_BYTES) {
        tooLarge = true;
        chunks.length = 0;
        return;
      }
      chunks.push(chunk);
    });
    request.on('end', () => {
      if (tooLarge) {
        reject(Object.assign(new Error('请求体超过 1 MiB'), { statusCode: 413 }));
        return;
      }
      if (chunks.length === 0) {
        resolve({});
        return;
      }
      try {
        const parsed = JSON.parse(Buffer.concat(chunks).toString('utf8'));
        if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) {
          reject(Object.assign(new Error('请求体必须是 JSON 对象'), { statusCode: 400 }));
          return;
        }
        resolve(parsed);
      } catch (error) {
        reject(Object.assign(error, { statusCode: 400 }));
      }
    });
    request.on('error', reject);
  });
}

/** 本机浏览器控制口。标签状态和副作用由桌面主进程提供。 */
export function startBrowserControl(token, actions, options = {}) {
  const routes = new Map([
    ['GET /tabs', actions.state],
    ['POST /tabs', actions.open],
    ['POST /tabs/select', actions.select],
    ['POST /tabs/close', actions.close],
    ['POST /emulate', actions.emulate],
    ['POST /control', actions.control],
    ...(actions.clipboardRead ? [['GET /clipboard/read', actions.clipboardRead]] : []),
    ...(actions.clipboardWrite ? [['POST /clipboard/write', actions.clipboardWrite]] : []),
    ...(actions.clipboardRestore ? [['POST /clipboard/restore', actions.clipboardRestore]] : []),
    ...(actions.profiles ? [['GET /profiles', actions.profiles]] : []),
    ...(actions.selectProfile ? [['POST /profiles/select', actions.selectProfile]] : [])
  ]);
  const server = createServer(async (request, response) => {
    let url;
    try {
      url = new URL(request.url || '/', 'http://127.0.0.1');
    } catch {
      response.writeHead(400);
      response.end('bad request');
      return;
    }
    if (request.method === 'GET' && url.pathname.startsWith('/marker/')) {
      let id = '';
      let valid = true;
      try {
        id = decodeURIComponent(url.pathname.slice('/marker/'.length));
      } catch {
        valid = false;
      }
      if (!valid || !/^[a-zA-Z0-9_-]{1,64}$/.test(id)) {
        response.writeHead(400, {
          'content-security-policy': "default-src 'none'",
          'x-content-type-options': 'nosniff'
        });
        response.end('invalid marker id');
        return;
      }
      response.writeHead(200, {
        'content-type': 'text/html; charset=utf-8',
        'content-security-policy': "default-src 'none'",
        'x-content-type-options': 'nosniff'
      });
      response.end(`<!doctype html><title>新标签</title><body style="margin:0;background:#111"><p id="ready" data-tab="${id}" hidden>pilot-tab-${id}</p></body>`);
      return;
    }
    if (request.headers['x-pilot-token'] !== token) {
      response.writeHead(401);
      response.end('unauthorized');
      return;
    }
    try {
      const action = routes.get(request.method + ' ' + url.pathname);
      if (typeof action !== 'function') {
        response.writeHead(404);
        response.end('not found');
        return;
      }
      const body = request.method === 'POST' ? await readBody(request) : undefined;
      const result = await action(body);
      if (result === null) {
        response.writeHead(404);
        response.end('浏览器标签不存在');
        return;
      }
      response.writeHead(200, { 'content-type': 'application/json' });
      response.end(JSON.stringify(result));
    } catch (error) {
      if (!response.headersSent) {
        response.writeHead(error.statusCode || 500);
        response.end(String(error.message || error));
      }
    }
  });
  return new Promise((resolve, reject) => {
    server.once('error', reject);
    server.listen(0, '127.0.0.1', () => {
      server.removeListener('error', reject);
      if (typeof options.onServer === 'function') options.onServer(server);
      resolve(server.address().port);
    });
  });
}
