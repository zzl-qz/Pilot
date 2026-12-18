import { shortcut } from '../../../frontend/src/lib/interaction.js';
import test from 'node:test';
import assert from 'node:assert/strict';
import {
  expandQuickCommand,
  filterPaletteActions,
  filterQuickCommands,
  hasAnyLeadingComposableMode,
  hasLeadingComposableMode,
  parseSlashCommand,
  QUICK_COMMANDS,
  resolveActiveSlashMode,
  stripSlashCommandPrefix
} from '../../../frontend/src/lib/commands.js';

test('quick commands can be found by name, alias, label, or hint', () => {
  assert.equal(filterQuickCommands('review')[0].name, '/review');
  assert.equal(filterQuickCommands('tests')[0].name, '/test');
  assert.equal(filterQuickCommands('解释代码')[0].name, '/explain');
  assert.equal(filterQuickCommands('不存在').length, 0);
});

test('quick commands expand optional arguments into task prompts', () => {
  const run = QUICK_COMMANDS.find((command) => command.name === '/run');
  assert.match(expandQuickCommand(run, 'pilot-core test'), /pilot-core test/);
  assert.match(expandQuickCommand(run), /运行当前项目测试/);
});

test('/review 直发命令原文，让服务端进入独立审查模式而不是普通对话', () => {
  const review = QUICK_COMMANDS.find((command) => command.name === '/review');
  // 展开成自然语言会让服务端识别不到命令，协议与只读裁剪都会失效——必须原样保留
  assert.equal(expandQuickCommand(review, '重点看登录模块'), '/review 重点看登录模块');
  assert.equal(expandQuickCommand(review), '/review');
  assert.equal(expandQuickCommand(review, '  '), '/review');
});

test('command palette actions search keywords and shortcuts', () => {
  assert.equal(filterPaletteActions('workspace')[0].action, 'new-session');
  assert.equal(filterPaletteActions(shortcut('J'))[0].action, 'toggle-activity');
});

test('核心斜杠模式置顶排布并具备完整元数据与参数提示检索', () => {
  const expectedModes = ['/goal', '/plan', '/review', '/browser', '/teamwork', '/swarm', '/pipeline', '/compact', '/schedule'];
  assert.deepEqual(
    QUICK_COMMANDS.slice(0, expectedModes.length).map((command) => command.name),
    expectedModes
  );
  for (const name of expectedModes) {
    const cmd = QUICK_COMMANDS.find((item) => item.name === name);
    assert.equal(cmd.kind, 'mode', `${name} 应标记为 mode`);
    assert.equal(cmd.keepPrefix, true, `${name} 应保留前缀`);
    assert.ok(cmd.argumentHint && cmd.argumentHint.length > 0, `${name} 应提供参数提示`);
  }
  assert.equal(QUICK_COMMANDS.find((item) => item.name === '/swarm')?.advanced, true);
  assert.equal(QUICK_COMMANDS.find((item) => item.name === '/pipeline')?.advanced, true);
  for (const name of ['/test', '/fix', '/run', '/explain']) {
    const cmd = QUICK_COMMANDS.find((item) => item.name === name);
    assert.equal(cmd.kind, 'command', `${name} 应标记为 command`);
  }
  assert.equal(filterQuickCommands('目标')[0].name, '/goal');
  assert.equal(filterQuickCommands('mubiao')[0].name, '/goal');
  assert.equal(filterQuickCommands('长期目标')[0].name, '/goal');
  assert.equal(filterQuickCommands('规划')[0].name, '/plan');
  assert.equal(filterQuickCommands('团队')[0].name, '/teamwork');
  assert.equal(filterQuickCommands('蜂群')[0].name, '/swarm');
  assert.equal(filterQuickCommands('流水线')[0].name, '/pipeline');
  assert.equal(filterQuickCommands('保留重点')[0].name, '/compact');
  assert.equal(filterQuickCommands('cron')[0].name, '/schedule');
  assert.equal(filterQuickCommands('网页验收')[0].name, '/browser');
});

test('/goal、/plan、/browser、/teamwork、/swarm、/pipeline、/compact、/schedule 展开时保留命令原文', () => {
  for (const [name, args] of [
    ['/goal', '端到端交付登录改造'],
    ['/plan', '分析依赖升级风险'],
    ['/browser', 'https://example.com 验收首页'],
    ['/teamwork', '并行改造前后端模块'],
    ['/swarm', '跨模块协同排查性能'],
    ['/pipeline', 'review src/'],
    ['/compact', '保留接口契约'],
    ['/schedule', '每天 9 点检查构建']
  ]) {
    const cmd = QUICK_COMMANDS.find((item) => item.name === name);
    assert.equal(expandQuickCommand(cmd, args), `${name} ${args}`);
    assert.equal(expandQuickCommand(cmd, ''), name);
    assert.equal(expandQuickCommand(cmd, '   '), name);
  }
});

test('parseSlashCommand 与 resolveActiveSlashMode 严格遵守词边界与大小写不敏感', () => {
  assert.deepEqual(parseSlashCommand('/GOAL 完成端到端验证'), { command: '/goal', args: '完成端到端验证' });
  assert.deepEqual(parseSlashCommand('  /Plan\n先排查根因  '), { command: '/plan', args: '先排查根因' });
  assert.equal(parseSlashCommand('/goal/subpath'), null);
  assert.equal(parseSlashCommand('请使用 /goal 模式'), null);

  assert.equal(resolveActiveSlashMode('/goal ')?.badge, '目标模式');
  assert.equal(resolveActiveSlashMode('/GOAL 实现功能')?.command, '/goal');
  assert.equal(resolveActiveSlashMode('/goal: 冒号写法')?.command, '/goal');
  assert.equal(resolveActiveSlashMode('/boost 排查并发竞态')?.badge, '深度推理');
  assert.equal(resolveActiveSlashMode('/BOOST：排查死锁')?.command, '/boost');
  assert.equal(resolveActiveSlashMode('/plan')?.badge, '只读规划');
  assert.equal(resolveActiveSlashMode('/review src/')?.badge, '独立审查');
  assert.equal(resolveActiveSlashMode('/browser https://a.test')?.badge, '浏览器任务');
  assert.equal(resolveActiveSlashMode('/ego-browser https://a.test')?.badge, 'Ego Lite 浏览器');
  assert.equal(resolveActiveSlashMode('/teamwork 并行拆分')?.badge, '团队分工');
  assert.equal(resolveActiveSlashMode('/swarm 多模块')?.badge, '蜂群协同');
  assert.equal(resolveActiveSlashMode('/swarm: 拆分三模块')?.command, '/swarm');
  assert.equal(resolveActiveSlashMode('/pipeline review')?.badge, '流水线编排');
  assert.equal(resolveActiveSlashMode('/compact 保留重点')?.badge, '压缩上下文');
  assert.equal(resolveActiveSlashMode('/schedule')?.badge, '定时任务');

  assert.equal(hasLeadingComposableMode('/goal /boost 排查 bug', '/boost'), true);
  assert.equal(hasLeadingComposableMode('/swarm /goal: 跨模块重构', '/goal'), true);
  assert.equal(hasLeadingComposableMode('/goal 修复 /boost 路由问题', '/boost'), false);
  assert.equal(hasAnyLeadingComposableMode('/goal /boost 排查 bug'), true);
  assert.equal(hasAnyLeadingComposableMode('/effort high'), false);
  assert.equal(hasAnyLeadingComposableMode('请使用 /goal'), false);

  assert.equal(resolveActiveSlashMode('/goalx 测试'), null);
  assert.equal(resolveActiveSlashMode('/planner 方案'), null);
  assert.equal(resolveActiveSlashMode('/compact-all'), null);
  assert.equal(resolveActiveSlashMode('/test'), null);

  assert.equal(stripSlashCommandPrefix('/goal 完成迁移'), '完成迁移');
  assert.equal(stripSlashCommandPrefix('/goal: 完成迁移'), '完成迁移');
  assert.equal(stripSlashCommandPrefix('/goal '), '');
  assert.equal(stripSlashCommandPrefix('/plan\n第一行\n第二行'), '第一行\n第二行');
});
