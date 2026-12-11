import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { register } from 'node:module';
import { dirname, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import React from 'react';
import { renderToStaticMarkup } from 'react-dom/server';

const root = resolve(dirname(fileURLToPath(import.meta.url)), '..');
const tsxPath = resolve(root, 'src/components/settings/SshHostsSettings.tsx');
const cssPath = resolve(root, 'src/components/settings/SshHostsSettings.css');

register(
  'data:text/javascript,export async function load(url,context,nextLoad){if(url.endsWith(".css"))return{shortCircuit:true,format:"module",source:""};return nextLoad(url,context);}'
);

const {
  SshHostsSettings,
  createEmptySshDraft,
  formatSshTarget,
  resolveProbeBadge,
  validateSshHostDraft
} = await import('../src/components/settings/SshHostsSettings.js');

test('SshHostsSettings CSS 与 TSX 严格遵守设计系统、纯语义 Token 与行数门禁', () => {
  const css = readFileSync(cssPath, 'utf8').replace(/\/\*[\s\S]*?\*\//g, '');
  assert.equal(/#[0-9a-f]{3,8}\b/i.test(css), false, 'CSS 禁止硬编码十六进制颜色');
  assert.equal(/(?:rgba?|hsla?)\s*\(/i.test(css), false, 'CSS 禁止硬编码 rgb/hsl 颜色');
  assert.equal(/!important/i.test(css), false, 'CSS 禁止使用 !important');
  assert.equal(/backdrop-filter/i.test(css), false, 'CSS 禁止使用 backdrop-filter');

  const tsx = readFileSync(tsxPath, 'utf8');
  const lineCount = tsx.split('\n').length;
  assert.ok(lineCount <= 480, `SshHostsSettings.tsx 行数 ${lineCount} 超过 480 上限`);
  assert.equal(/<button\b/.test(tsx), false, 'TSX 禁止裸 <button>，必须复用 ui primitives');
  assert.match(tsx, /from ['"]\.\.\/ui\/(?:index|ActionButton)\.js['"]/, 'TSX 必须从 ../ui/* 引入原语组件');
});

test('草稿校验阻断 SSH 选项注入、非法端口与路径控制字符', () => {
  const base = createEmptySshDraft();
  assert.match(validateSshHostDraft(base), /主机地址/);
  assert.match(validateSshHostDraft({ ...base, host: '-oProxyCommand=id', username: 'dev' }), /非法/);
  assert.match(validateSshHostDraft({ ...base, host: 'dev.example.com', username: '-oProxyCommand=id' }), /非法/);
  assert.match(validateSshHostDraft({ ...base, host: 'dev.example.com', username: 'dev', port: '70000' }), /端口/);
  assert.match(validateSshHostDraft({ ...base, host: 'dev.example.com', username: 'dev', connectTimeoutSec: '999' }), /超时/);
  assert.match(validateSshHostDraft({ ...base, host: 'dev.example.com', username: 'dev', identityFile: '-evil' }), /私钥路径/);
  assert.equal(validateSshHostDraft({ ...base, host: '10.0.0.8', username: 'ubuntu', port: '2222' }), '');

  assert.equal(formatSshTarget({ username: 'ubuntu', host: '10.0.0.8', port: 22 }), 'ubuntu@10.0.0.8');
  assert.equal(formatSshTarget({ username: 'ubuntu', host: '10.0.0.8', port: 2222 }), 'ubuntu@10.0.0.8:2222');

  assert.equal(resolveProbeBadge(undefined, true).tone, 'info');
  assert.equal(resolveProbeBadge(undefined, false).label, '未测试');
  assert.equal(
    resolveProbeBadge({
      hostId: 'h1',
      reachable: true,
      latencyMs: 37,
      remoteOs: 'Linux',
      remotePwd: '/home/u',
      workspaceStatus: 'EXISTS',
      message: 'ok',
      hint: ''
    }, false).label,
    '在线 · 37 ms'
  );
});

test('SSR 正确渲染空态、主机列表（在线/离线探测反馈）、快捷远程命令区与新增表单', () => {
  const emptyHtml = renderToStaticMarkup(React.createElement(SshHostsSettings, { autoLoad: false }));
  assert.match(emptyHtml, /SSH 远程 Linux 开发机/);
  assert.match(emptyHtml, /尚未配置远程 Linux 开发机/);
  assert.match(emptyHtml, /新增主机/);

  const populatedHtml = renderToStaticMarkup(
    React.createElement(SshHostsSettings, {
      autoLoad: false,
      initialHosts: [
        {
          id: 'ssh-gpu',
          name: 'GPU 训练机',
          host: '10.8.0.15',
          port: 2222,
          username: 'mlops',
          identityFile: '~/.ssh/id_ed25519',
          remoteWorkspace: '~/projects/train',
          strictHostKeyChecking: 'accept-new',
          connectTimeoutSec: 10,
          notes: 'A100 80G'
        },
        {
          id: 'ssh-down',
          name: '测试节点',
          host: '10.8.0.99',
          port: 22,
          username: 'ubuntu',
          identityFile: '',
          remoteWorkspace: '/srv/app',
          strictHostKeyChecking: 'yes',
          connectTimeoutSec: 10,
          notes: ''
        }
      ],
      initialProbes: {
        'ssh-gpu': {
          hostId: 'ssh-gpu',
          reachable: true,
          latencyMs: 28,
          remoteOs: 'Linux gpu-01 6.8.0 x86_64 GNU/Linux',
          remotePwd: '/home/mlops',
          workspaceStatus: 'EXISTS',
          message: '连接成功（28 ms）',
          hint: ''
        },
        'ssh-down': {
          hostId: 'ssh-down',
          reachable: false,
          latencyMs: 120,
          remoteOs: '',
          remotePwd: '',
          workspaceStatus: 'UNKNOWN',
          message: 'Permission denied (publickey)',
          hint: '请检查公钥是否已写入 authorized_keys'
        }
      },
      initialActiveRunnerHostId: 'ssh-gpu',
      initialDraft: createEmptySshDraft()
    })
  );

  assert.match(populatedHtml, /GPU 训练机/);
  assert.match(populatedHtml, /mlops@10\.8\.0\.15:2222/);
  assert.match(populatedHtml, /在线 · 28 ms/);
  assert.match(populatedHtml, /Linux gpu-01 6\.8\.0/);
  assert.match(populatedHtml, /不可达/);
  assert.match(populatedHtml, /authorized_keys/);
  assert.match(populatedHtml, /快捷远程命令/);
  assert.match(populatedHtml, /新增 SSH 远程主机/);
  assert.match(populatedHtml, /测试连接/);
});
