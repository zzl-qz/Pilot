#!/usr/bin/env node
/**
 * Pilot 跨进程 Node/TS 示例插件（P6）：通过 stdio JSON-RPC 2.0 提供只读工具，支持免重启热加载与卸载。
 */
import readline from 'node:readline';

const TOOLS = [
  {
    name: 'hello_greet',
    description: '返回带有插件标识的问候语',
    readOnly: true,
    parameters: {
      type: 'object',
      properties: { name: { type: 'string', description: '称呼对象' } },
      required: ['name'],
      additionalProperties: false,
    },
  },
  {
    name: 'word_count',
    description: '统计输入文本的行数与字符数',
    readOnly: true,
    parameters: {
      type: 'object',
      properties: { text: { type: 'string', description: '待统计文本' } },
      required: ['text'],
      additionalProperties: false,
    },
  },
];

function respond(id, result) {
  process.stdout.write(JSON.stringify({ jsonrpc: '2.0', id, result }) + '\n');
}

function fail(id, code, message) {
  process.stdout.write(JSON.stringify({ jsonrpc: '2.0', id, error: { code, message } }) + '\n');
}

const rl = readline.createInterface({ input: process.stdin, crlfDelay: Infinity });
rl.on('line', line => {
  const trimmed = line.trim();
  if (!trimmed) return;
  let req;
  try {
    req = JSON.parse(trimmed);
  } catch {
    return;
  }
  if (req.method === 'plugin.shutdown') {
    rl.close();
    process.exit(0);
  }
  if (req.method === 'plugin.describe') {
    respond(req.id, { id: 'hello-ts', version: '1.0.0', tools: TOOLS });
    return;
  }
  if (req.method === 'tool.call') {
    const name = req.params?.name;
    const args = req.params?.arguments || {};
    if (name === 'hello_greet') {
      respond(req.id, { text: `你好，${args.name || '朋友'}！（来自 hello-ts 插件）` });
      return;
    }
    if (name === 'word_count') {
      const text = String(args.text || '');
      const lines = text ? text.split(/\r?\n/).length : 0;
      respond(req.id, { text: `lines=${lines} chars=${text.length}` });
      return;
    }
    fail(req.id, -32601, `未知插件工具：${name}`);
    return;
  }
  if (req.id !== undefined) {
    fail(req.id, -32601, `未知方法：${req.method}`);
  }
});
