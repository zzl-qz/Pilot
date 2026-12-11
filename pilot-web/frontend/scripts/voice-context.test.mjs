import test from 'node:test';
import assert from 'node:assert/strict';
import {
  buildVoiceDictationContext,
  createVoiceInput,
  hasVoiceDictationContext,
  normalizeVoiceTranscriptWithTerms,
  readActiveCursorText
} from '../src/lib/voice-input.js';

function createFakeRecognitionClass() {
  const instances = [];
  class FakeSpeechRecognition {
    continuous = false;
    interimResults = false;
    lang = '';
    onstart = null;
    onresult = null;
    onerror = null;
    onend = null;
    constructor() { instances.push(this); }
    start() { this.onstart?.(); }
    stop() { this.onend?.(); }
    abort() {}
  }
  return { FakeSpeechRecognition, instances };
}

test('buildVoiceDictationContext 提取近期 3 条对话、跨平台工作区名、变更文件符号与光标草稿', () => {
  const ctx = buildVoiceDictationContext({
    workspace: 'C:\\Users\\dev\\pilot-app\\',
    changedFiles: [
      { path: 'pilot-server/src/main/java/com/pilot/server/voice/VoiceController.java' },
      { path: 'pilot-web\\frontend\\src\\components\\WebBrowserPanel.tsx' }
    ],
    fileIndexItems: ['src/lib/PlaywrightBackend.ts', 'src/plain.txt'],
    threadRows: [
      { type: 'user', text: '很早以前的对话不该进入最近 3 条' },
      { type: 'user', text: '第一条：帮我看看 AgentLoop 的重试逻辑' },
      { type: 'result', title: '完成' },
      { type: 'turn', reply: { text: '第二条：已定位到 PlaywrightBackend 超时处理' } },
      { type: 'user', text: '第三条：顺便检查 VoiceController.java 参数校验' }
    ],
    cursorText: '正在修改 WebBrowserPanel 里的 voice-input.ts 回调'
  });

  assert.equal(ctx.workspaceName, 'pilot-app');
  assert.equal(hasVoiceDictationContext(ctx), true);
  assert.ok(ctx.recentContext.length <= 200);
  assert.doesNotMatch(ctx.recentContext, /很早以前的对话/);
  assert.match(ctx.recentContext, /第一条/);
  assert.match(ctx.recentContext, /第二条/);
  assert.match(ctx.recentContext, /第三条/);
  assert.ok(ctx.terms.includes('VoiceController.java'));
  assert.ok(ctx.terms.includes('VoiceController'));
  assert.ok(ctx.terms.includes('WebBrowserPanel.tsx'));
  assert.ok(ctx.terms.includes('WebBrowserPanel'));
  assert.ok(ctx.terms.includes('AgentLoop'));
  assert.ok(ctx.terms.includes('PlaywrightBackend'));
  assert.ok(ctx.terms.includes('voice-input.ts'));
  assert.ok(ctx.terms.includes('pilot-app'));
  assert.equal(ctx.cursorText, '正在修改 WebBrowserPanel 里的 voice-input.ts 回调');
});

test('readActiveCursorText 提取光标附近片段、跳过密码框并支持草稿兜底', () => {
  const textareaDoc = {
    activeElement: { value: '前缀 '.repeat(40) + '检查 AgentLoop 边界' + ' 后缀'.repeat(30), selectionStart: 128 }
  };
  const snippet = readActiveCursorText(textareaDoc, 'fallback');
  assert.match(snippet, /检查 AgentLoop 边界/);
  assert.ok(snippet.length <= 160);

  const passwordDoc = {
    activeElement: { type: 'password', value: 'super-secret-password', selectionStart: 5 }
  };
  assert.equal(readActiveCursorText(passwordDoc, 'fallback'), '');

  const editableDoc = {
    activeElement: { isContentEditable: true, textContent: '  在 WebBrowserPanel 里新增按钮  ' }
  };
  assert.equal(readActiveCursorText(editableDoc, 'fallback'), '在 WebBrowserPanel 里新增按钮');

  assert.equal(readActiveCursorText(null, '  仅使用草稿兜底  '), '仅使用草稿兜底');
});

test('normalizeVoiceTranscriptWithTerms 确定性还原代码标识符与术语大小写且不破坏中文正文', () => {
  const terms = ['WebBrowserPanel', 'PlaywrightBackend', 'AgentLoop', 'VoiceController.java', 'BrowserPanel'];

  assert.equal(
    normalizeVoiceTranscriptWithTerms('请修改 web browser panel 和 playwright backend，然后查 agentloop', terms),
    '请修改 WebBrowserPanel 和 PlaywrightBackend，然后查 AgentLoop'
  );
  assert.equal(
    normalizeVoiceTranscriptWithTerms('看看 voice controller.java 和 voice controller，保留 myAgentLoopHelper', terms),
    '看看 VoiceController.java 和 VoiceController，保留 myAgentLoopHelper'
  );
  assert.equal(
    normalizeVoiceTranscriptWithTerms('把 typescript、playwright 和 web socket 升级一下', []),
    '把 TypeScript、Playwright 和 WebSocket 升级一下'
  );
  assert.equal(
    normalizeVoiceTranscriptWithTerms('纯中文对话内容不会有任何改动。', terms),
    '纯中文对话内容不会有任何改动。'
  );
});

test('createVoiceInput 在服务端模式透传上下文并在收尾焦点移出时保留开始时的光标文本', async () => {
  const receivedContexts = [];
  const texts = [];
  let cursor = '正在编辑 AgentLoop';

  class FakeMediaRecorder {
    static isTypeSupported(t) { return t === 'audio/webm'; }
    state = 'inactive';
    mimeType = 'audio/webm';
    ondataavailable = null;
    onerror = null;
    onstop = null;
    start() { this.state = 'recording'; }
    stop() {
      this.state = 'inactive';
      this.ondataavailable?.({ data: new Blob([new Uint8Array([1, 2, 3])], { type: 'audio/webm' }) });
      this.onstop?.();
    }
  }

  const voice = createVoiceInput({
    environment: {
      MediaRecorder: FakeMediaRecorder,
      navigator: { mediaDevices: { getUserMedia: async () => ({ getTracks: () => [{ stop() {}, onended: null }] }) } },
      isSecureContext: true
    },
    loadLimits: async () => ({ maxBytes: 1024 * 1024, maxSeconds: 60 }),
    loadMode: async () => 'server',
    getContext: () => ({ terms: ['AgentLoop', 'WebBrowserPanel'], recentContext: '讨论 AgentLoop', cursorText: cursor }),
    transcribe: async (_audio, _signal, ctx) => {
      receivedContexts.push(ctx);
      return { text: '请优化 agent loop 和 web browser panel' };
    },
    onState: () => {},
    onText: text => texts.push(text)
  });

  await voice.start();
  // 模拟点击「完成并转写」按钮后输入框失焦，cursorText 变空
  cursor = '';
  voice.stop();
  await new Promise(resolve => setTimeout(resolve, 20));

  assert.equal(receivedContexts.length, 1);
  assert.equal(receivedContexts[0].cursorText, '正在编辑 AgentLoop');
  assert.deepEqual(receivedContexts[0].terms, ['AgentLoop', 'WebBrowserPanel']);
  assert.deepEqual(texts, ['请优化 AgentLoop 和 WebBrowserPanel']);
});

test('createVoiceInput 在浏览器免密钥模式实时术语纠偏并支持服务端纠偏接口及失败回退', async () => {
  const { FakeSpeechRecognition, instances } = createFakeRecognitionClass();
  const states = [];
  const texts = [];
  const serverPayloads = [];

  const voice = createVoiceInput({
    environment: { SpeechRecognition: FakeSpeechRecognition, navigator: { language: 'zh-CN' }, isSecureContext: true },
    loadLimits: async () => ({ maxBytes: 1024, maxSeconds: 60 }),
    loadMode: async () => 'browser',
    getContext: () => ({ terms: ['PlaywrightBackend'], recentContext: '排查 AgentLoop' }),
    transcribe: async () => ({ text: 'unused' }),
    correctText: async payload => {
      serverPayloads.push(payload);
      return { text: payload.text.replace('agent loop', 'AgentLoop') };
    },
    onState: s => states.push(s),
    onText: t => texts.push(t)
  });

  await voice.start();
  const rec = instances[0];
  rec.onresult?.({ results: [{ isFinal: false, 0: { transcript: '查看 playwright backend' } }] });
  assert.equal(states.at(-1).interim, '查看 PlaywrightBackend');

  rec.onresult?.({ results: [{ isFinal: true, 0: { transcript: '修一下 playwright backend 和 agent loop' } }] });
  voice.stop();
  await new Promise(resolve => setTimeout(resolve, 20));

  assert.equal(serverPayloads.length, 1);
  assert.equal(serverPayloads[0].text, '修一下 PlaywrightBackend 和 agent loop');
  assert.deepEqual(texts, ['修一下 PlaywrightBackend 和 AgentLoop']);
  assert.equal(states.at(-1).phase, 'idle');

  // 服务端纠偏失败时仍安全回退到本地术语纠偏结果
  const fallbackTexts = [];
  const fallbackVoice = createVoiceInput({
    environment: { SpeechRecognition: FakeSpeechRecognition, navigator: { language: 'zh-CN' }, isSecureContext: true },
    loadLimits: async () => ({ maxBytes: 1024, maxSeconds: 60 }),
    loadMode: async () => 'browser',
    getContext: () => ({ terms: ['WebBrowserPanel'] }),
    transcribe: async () => ({ text: 'unused' }),
    correctText: async () => { throw new Error('network down'); },
    onState: () => {},
    onText: t => fallbackTexts.push(t)
  });
  await fallbackVoice.start();
  instances[1].onresult?.({ results: [{ isFinal: true, 0: { transcript: '打开 web browser panel' } }] });
  fallbackVoice.stop();
  await new Promise(resolve => setTimeout(resolve, 20));
  assert.deepEqual(fallbackTexts, ['打开 WebBrowserPanel']);
});
