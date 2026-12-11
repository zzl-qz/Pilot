import assert from 'node:assert/strict';
import fs from 'node:fs/promises';
import http from 'node:http';
import os from 'node:os';
import path from 'node:path';
import { Readable, Writable } from 'node:stream';
import test from 'node:test';
import { browserOpenCommand, parseCliArgs, resolveBaseUrl, runCli } from './pilot-cli.mjs';
import { connectUrlForDaemon, readDaemonState } from './pilot-daemon.mjs';

function captureStream() {
  let text = '';
  const stream = new Writable({
    write(chunk, _enc, cb) {
      text += chunk.toString('utf8');
      cb();
    },
  });
  return { stream, text: () => text };
}

function emptyTtyStdin() {
  const s = Readable.from([]);
  s.isTTY = true;
  return s;
}

test('参数解析覆盖 open、exec、status、环境变量与非法输入', () => {
  const cwd = path.resolve('/tmp/pilot-demo');
  assert.equal(resolveBaseUrl({ env: {} }), 'http://127.0.0.1:9999');
  assert.equal(resolveBaseUrl({ port: '10001', env: {} }), 'http://127.0.0.1:10001');
  assert.equal(resolveBaseUrl({ url: 'http://127.0.0.1:8080/', env: {} }), 'http://127.0.0.1:8080');
  assert.throws(() => resolveBaseUrl({ port: 'abc', env: {} }), /无效端口/);

  const openDot = parseCliArgs(['.'], { cwd, env: {} });
  assert.equal(openDot.command, 'open');
  assert.equal(openDot.workspace, cwd);

  const execPlan = parseCliArgs(['exec', '--plan', '-C', './sub', '--json', '--timeout', '90', '检查', '代码'], { cwd, env: {} });
  assert.equal(execPlan.command, 'exec');
  assert.equal(execPlan.mode, 'plan');
  assert.equal(execPlan.workspace, path.resolve(cwd, 'sub'));
  assert.equal(execPlan.json, true);
  assert.equal(execPlan.timeoutSeconds, 90);
  assert.equal(execPlan.prompt, '检查 代码');

  assert.deepEqual(browserOpenCommand('http://127.0.0.1:9999', 'darwin'), { bin: 'open', args: ['http://127.0.0.1:9999'] });
  assert.deepEqual(browserOpenCommand('http://127.0.0.1:9999/?workspace=a&session=b', 'win32'), {
    bin: 'cmd.exe',
    args: ['/c', 'start', '', 'http://127.0.0.1:9999/?workspace=a^&session=b'],
  });
  assert.deepEqual(browserOpenCommand('http://127.0.0.1:9999', 'linux'), { bin: 'xdg-open', args: ['http://127.0.0.1:9999'] });
});

test('pilot open 与 status 正常连通及离线报错反馈', async () => {
  const workspace = await fs.mkdtemp(path.join(os.tmpdir(), 'pilot-cli-open-'));
  const server = http.createServer((req, res) => {
    if (req.url === '/api/health') {
      res.writeHead(200, { 'Content-Type': 'application/json' });
      res.end(JSON.stringify({ status: 'ok' }));
      return;
    }
    res.writeHead(404);
    res.end();
  });
  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
  const { port } = server.address();
  try {
    const out = captureStream();
    const err = captureStream();
    const code = await runCli(['open', workspace, '--port', String(port), '--print-url'], {
      stdout: out.stream,
      stderr: err.stream,
      stdin: emptyTtyStdin(),
    });
    assert.equal(code, 0);
    assert.equal(out.text().trim(), `http://127.0.0.1:${port}/?workspace=${encodeURIComponent(workspace)}`);

    const statusOut = captureStream();
    const statusCode = await runCli(['status', '--port', String(port), '--json'], {
      stdout: statusOut.stream,
      stderr: captureStream().stream,
      stdin: emptyTtyStdin(),
    });
    assert.equal(statusCode, 0);
    assert.equal(JSON.parse(statusOut.text()).ok, true);
  } finally {
    await new Promise((resolve) => server.close(resolve));
    await fs.rm(workspace, { recursive: true, force: true });
  }

  // 服务离线时给出清晰启动指引与退出码 2
  const offlineErr = captureStream();
  const offlineCode = await runCli(['status', '--port', String(port)], {
    stdout: captureStream().stream,
    stderr: offlineErr.stream,
    stdin: emptyTtyStdin(),
  });
  assert.equal(offlineCode, 2);
  assert.match(offlineErr.text(), /无法连接到 Pilot 服务/);
});

test('pilot exec 全链路流式输出、管道输入、JSON 模式与失败退出码', async () => {
  const workspace = await fs.mkdtemp(path.join(os.tmpdir(), 'pilot-cli-exec-'));
  let modeUnderTest = 'ok';
  let lastMessageBody = null;
  let cancelledRuns = [];

  const server = http.createServer(async (req, res) => {
    if (req.url === '/api/health') {
      res.writeHead(200, { 'Content-Type': 'application/json' });
      res.end(JSON.stringify({ status: 'ok' }));
      return;
    }
    if (req.method === 'POST' && req.url?.startsWith('/api/runs/') && req.url.endsWith('/cancel')) {
      cancelledRuns.push(req.url);
      res.writeHead(200, { 'Content-Type': 'application/json' });
      res.end(JSON.stringify({ ok: true }));
      return;
    }
    if (req.url === '/api/submissions/token') {
      res.writeHead(200, { 'Content-Type': 'application/json' });
      res.end(JSON.stringify({ requestId: 'req_test_1' }));
      return;
    }
    if (req.method === 'POST' && req.url === '/api/sessions') {
      res.writeHead(200, { 'Content-Type': 'application/json' });
      res.end(JSON.stringify({ id: 'ses_cli_1' }));
      return;
    }
    if (req.method === 'POST' && req.url === '/api/sessions/ses_cli_1/messages') {
      const chunks = [];
      for await (const c of req) chunks.push(c);
      lastMessageBody = JSON.parse(Buffer.concat(chunks).toString('utf8'));
      res.writeHead(200, { 'Content-Type': 'application/json' });
      res.end(JSON.stringify({ runId: 'run_cli_1' }));
      return;
    }
    if (req.method === 'GET' && req.url?.startsWith('/api/sessions/ses_cli_1/events')) {
      res.writeHead(200, { 'Content-Type': 'text/event-stream', 'Cache-Control': 'no-cache' });
      const emit = (type, payload) => {
        res.write(`event: ${type}\ndata: ${JSON.stringify({ type, runId: 'run_cli_1', payload })}\n\n`);
      };
      emit('run.started', {});
      if (modeUnderTest === 'hang') {
        emit('question.required', { question: '需要确认部署环境' });
        req.once('close', () => res.end());
        return;
      }
      emit('tool.started', { tool: 'read_file' });
      emit('tool.completed', { tool: 'read_file', success: true });
      emit('assistant.block.preview', { blockId: 'b1', kind: 'text', text: '已检查' });
      emit('assistant.block.preview', { blockId: 'b1', kind: 'text', text: '已检查完毕' });
      emit('assistant.block', { blockId: 'b1', kind: 'text', text: '已检查完毕，全部通过。' });
      if (modeUnderTest === 'fail') {
        emit('run.failed', { message: '模型超时' });
      } else {
        emit('run.completed', {});
      }
      res.end();
      return;
    }
    res.writeHead(404);
    res.end();
  });

  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
  const { port } = server.address();
  try {
    // 1. 正常流式 + 管道 stdin 拼接
    const out1 = captureStream();
    const err1 = captureStream();
    const piped = Readable.from(['diff --git a/a.js b/a.js\n+const x = 1;']);
    piped.isTTY = false;
    const code1 = await runCli(['exec', '--plan', '-C', workspace, '--port', String(port), '审查改动'], {
      stdout: out1.stream,
      stderr: err1.stream,
      stdin: piped,
    });
    assert.equal(code1, 0);
    assert.equal(out1.text().trim(), '已检查完毕，全部通过。');
    assert.match(err1.text(), /\[tool\] -> read_file/);
    assert.equal(lastMessageBody.mode, 'plan');
    assert.match(lastMessageBody.content, /审查改动[\s\S]*const x = 1/);

    // 2. 失败退出码 = 1
    modeUnderTest = 'fail';
    const out2 = captureStream();
    const err2 = captureStream();
    const code2 = await runCli(['exec', '-C', workspace, '--port', String(port), '跑一次失败'], {
      stdout: out2.stream,
      stderr: err2.stream,
      stdin: emptyTtyStdin(),
    });
    assert.equal(code2, 1);
    assert.match(err2.text(), /运行失败：模型超时/);

    // 3. --json 输出 NDJSON
    modeUnderTest = 'ok';
    const out3 = captureStream();
    const code3 = await runCli(['exec', '-C', workspace, '--port', String(port), '--json', '输出结构化事件'], {
      stdout: out3.stream,
      stderr: captureStream().stream,
      stdin: emptyTtyStdin(),
    });
    assert.equal(code3, 0);
    const lines = out3.text().trim().split('\n').map((line) => JSON.parse(line));
    assert.equal(lines.at(-1).type, 'run.completed');

    // 4. question.required 打印直达链接 + 超时自动触发 cancel 并返回 124
    modeUnderTest = 'hang';
    cancelledRuns = [];
    const err4 = captureStream();
    const code4 = await runCli(['exec', '-C', workspace, '--port', String(port), '--timeout', '1', '等待问答超时'], {
      stdout: captureStream().stream,
      stderr: err4.stream,
      stdin: emptyTtyStdin(),
    });
    assert.equal(code4, 124);
    assert.match(err4.text(), /\[question\] 需要确认部署环境/);
    assert.match(err4.text(), /\?session=ses_cli_1/);
    assert.equal(cancelledRuns.includes('/api/runs/run_cli_1/cancel'), true);
  } finally {
    await new Promise((resolve) => server.close(resolve));
    await fs.rm(workspace, { recursive: true, force: true });
  }
});

test('pilot daemon start / status / stop 支持无头常驻实例、远程自动令牌且不落盘明文密钥', async () => {
  const dataDir = await fs.mkdtemp(path.join(os.tmpdir(), 'pilot-daemon-test-'));
  try {
    assert.equal(connectUrlForDaemon('0.0.0.0', 9999), 'http://127.0.0.1:9999');
    assert.equal(connectUrlForDaemon('::', 9999), 'http://127.0.0.1:9999');
    assert.equal(connectUrlForDaemon('127.0.0.1', 18080), 'http://127.0.0.1:18080');

    const parsed = parseCliArgs(['daemon', 'start', '--host', '0.0.0.0', '--port', '19999', '--data-dir', dataDir, '--json']);
    assert.equal(parsed.command, 'daemon');
    assert.equal(parsed.daemonAction, 'start');
    assert.equal(parsed.host, '0.0.0.0');
    assert.equal(parsed.port, '19999');

    let alive = false;
    let launchedArgs = null;
    let launchedEnv = null;
    let killed = null;

    const startOut = captureStream();
    const startCode = await runCli(
      ['daemon', 'start', '--host', '0.0.0.0', '--port', '19999', '--data-dir', dataDir, '--json'],
      {
        stdout: startOut.stream,
        stderr: captureStream().stream,
        stdin: emptyTtyStdin(),
        spawnDaemon: ({ launchArgs, env }) => {
          launchedArgs = launchArgs;
          launchedEnv = env;
          alive = true;
          return 42424;
        },
        isAlive: (pid) => alive && pid === 42424,
        checkHealth: async () => ({ ok: true, data: { status: 'ok' } }),
        waitMs: 1000,
        pollMs: 10,
      },
    );
    assert.equal(startCode, 0);
    const started = JSON.parse(startOut.text());
    assert.equal(started.started, true);
    assert.equal(started.healthy, true);
    assert.equal(started.remote, true);
    assert.ok(started.generatedToken && started.generatedToken.length >= 16);
    assert.ok(launchedArgs.includes('--headless'));
    assert.ok(launchedArgs.includes('--host'));
    assert.ok(launchedArgs.includes('0.0.0.0'));
    assert.equal(launchedArgs.includes('--token'), false);
    assert.equal(launchedArgs.some((arg) => arg.includes(started.generatedToken)), false);
    assert.equal(launchedEnv.PILOT_SECURITY_TOKEN, started.generatedToken);
    assert.equal(launchedEnv.PILOT_SECURITY_MODE, 'token');

    // daemon.json 不得落盘明文 token
    const persisted = readDaemonState(dataDir);
    assert.equal(persisted.pid, 42424);
    assert.equal(persisted.tokenConfigured, true);
    assert.equal('token' in persisted, false);
    assert.equal('generatedToken' in persisted, false);

    // status
    const statusOut = captureStream();
    const statusCode = await runCli(['daemon', 'status', '--data-dir', dataDir, '--json'], {
      stdout: statusOut.stream,
      stderr: captureStream().stream,
      stdin: emptyTtyStdin(),
      isAlive: (pid) => alive && pid === 42424,
      checkHealth: async () => ({ ok: true, data: { status: 'ok' } }),
    });
    assert.equal(statusCode, 0);
    const status = JSON.parse(statusOut.text());
    assert.equal(status.running, true);
    assert.equal(status.healthy, true);

    // stop
    const stopOut = captureStream();
    const stopCode = await runCli(['daemon', 'stop', '--data-dir', dataDir, '--json'], {
      stdout: stopOut.stream,
      stderr: captureStream().stream,
      stdin: emptyTtyStdin(),
      isAlive: (pid) => alive && pid === 42424,
      killProcess: (pid, sig) => {
        killed = { pid, sig };
        alive = false;
      },
      stopWaitMs: 500,
    });
    assert.equal(stopCode, 0);
    assert.deepEqual(killed, { pid: 42424, sig: 'SIGTERM' });
    assert.equal(JSON.parse(stopOut.text()).stopped, true);
    assert.equal(readDaemonState(dataDir), null);
  } finally {
    await fs.rm(dataDir, { recursive: true, force: true });
  }
});
