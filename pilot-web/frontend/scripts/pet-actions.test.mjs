import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import {
  buildPetQuickActions,
  petCommandSuggestions
} from '../src/lib/pet-actions.ts';

const commands = [
  { name: '/review', label: '独立审查', hint: '只读审查改动', aliases: ['rv'], keepPrefix: true },
  { name: '/test', label: '运行测试', hint: '执行测试命令', aliases: [], keepPrefix: false },
  { name: '/schedule', label: '定时任务', hint: '创建周期或延时任务', aliases: [], keepPrefix: false }
];

assert.deepEqual(
  buildPetQuickActions({ connected: false, changedFiles: 3, outcome: 'error', planDone: 0, planTotal: 2 }),
  [],
  '未连接时不应给出会失败的快捷任务'
);

const contextual = buildPetQuickActions({
  connected: true, changedFiles: 3, outcome: 'failed', planDone: 1, planTotal: 2
});
assert.deepEqual(contextual.map((action) => action.id), ['review', 'fix', 'plan']);
assert.ok(contextual.every((action) => action.label && action.prompt && action.hint));

const idle = buildPetQuickActions({ connected: true, changedFiles: 0, outcome: 'ok', planDone: 0, planTotal: 0 });
assert.deepEqual(idle.map((action) => action.id), ['test']);

assert.deepEqual(
  petCommandSuggestions('/re', commands).map((command) => command.name),
  ['/review'],
  '输入斜杠前缀应筛出匹配的模式或技能'
);
assert.deepEqual(
  petCommandSuggestions('/rv', commands).map((command) => command.name),
  ['/review'],
  '别名也应参与匹配'
);
assert.deepEqual(petCommandSuggestions('/review 审查', commands), [], '已经输入参数后应收起候选菜单');
assert.deepEqual(petCommandSuggestions('普通文本', commands), []);

const workbench = readFileSync(new URL('../src/components/PetDoroWorkbench.tsx', import.meta.url), 'utf8');
assert.match(workbench, /submitInput\(prompt\)/, '执行入口必须复用现有任务提交管线');
assert.match(workbench, /setUi\(\{ ideasOpen: true, ideaSeed: null \}\)/, '记想法为空时应打开想法库');
assert.match(workbench, /saveIdea\(/, '输入内容应能直接写入想法库');
assert.match(workbench, /api\.memoryCreateEntry\(/, '记住按钮应写入项目记忆');
assert.match(workbench, /api\.controlSchedule\(/, '定时任务气泡应支持暂停、恢复、立即执行与取消');
assert.match(workbench, /controlSchedule\(nextJob, 'run_now'\)/, '立即执行必须使用服务端认可的 run_now 动作');
assert.match(workbench, /resultsOpen: true/, '结果入口应打开现有收件箱');

console.log('pet-actions: 全部断言通过');
