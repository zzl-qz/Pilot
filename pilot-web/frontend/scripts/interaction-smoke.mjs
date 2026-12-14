import { once } from 'node:events';
import { electronBinary } from '../../../pilot-desktop/brand-host.mjs';
import { createServer } from 'vite';
import { chromium, _electron } from 'playwright-core';
import assert from 'node:assert/strict';
import { mkdtemp, writeFile } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { fileURLToPath } from 'node:url';
import { browserOptions } from './browser-options.mjs';
import { checkQueue } from './queue-cases.mjs';
import { checkVoice } from './voice-cases.mjs';
import { checkWorkbench } from './workbench-cases.mjs';
import { checkReview } from './review-cases.mjs';
import { checkSideChat } from './side-chat-cases.mjs';
const root = fileURLToPath(new URL('..', import.meta.url));
const temp = await mkdtemp(join(tmpdir(), 'pilot-interaction-'));
function makePdfFixture() {
  const stream = 'BT /F1 24 Tf 72 720 Td (PDF.js preview works) Tj ET';
  const objects = [
    '<< /Type /Catalog /Pages 2 0 R >>',
    '<< /Type /Pages /Kids [3 0 R] /Count 1 >>',
    '<< /Type /Page /Parent 2 0 R /MediaBox [0 0 612 792] /Resources << /Font << /F1 4 0 R >> >> /Contents 5 0 R >>',
    '<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>',
    `<< /Length ${Buffer.byteLength(stream)} >>\nstream\n${stream}\nendstream`,
  ];
  let source = '%PDF-1.4\n';
  const offsets = [0];
  objects.forEach((object, index) => {
    offsets.push(Buffer.byteLength(source));
    source += `${index + 1} 0 obj\n${object}\nendobj\n`;
  });
  const xref = Buffer.byteLength(source);
  source += `xref\n0 ${objects.length + 1}\n0000000000 65535 f \n${offsets.slice(1).map(offset => `${String(offset).padStart(10, '0')} 00000 n \n`).join('')}trailer\n<< /Size ${objects.length + 1} /Root 1 0 R >>\nstartxref\n${xref}\n%%EOF`;
  return Buffer.from(source, 'ascii');
}
const fixture = `<html><head><link rel="icon" href="data:,"></head><body><div id="root"></div><script type="module">
import React from 'react'; import {createRoot} from 'react-dom/client';
import App from '/src/components/App.jsx'; import {useStore} from '/src/store.js'; import {api} from '/src/api.js'; import {installSubmissionFixture} from '/scripts/submission-fixture.mjs';
import '/src/styles.css';
document.documentElement.dataset.theme='dark'; window.store=useStore; window.api=api; window.realTranscribe=api.transcribeVoice; window.calls=[];
for(const name of Object.keys(api)) if(typeof api[name]==='function') api[name]=async (...args)=>{calls.push({name,args});return {};};
api.workProducts=api.skillDrafts=async()=>[];
api.settings=async()=>({attachmentLimits:{maxFiles:64,maxFileBytes:2097152,maxTotalBytes:26214400,maxRequestBytes:37000000},voiceLimits:{maxBytes:10485760,maxSeconds:73}});
api.worktreeInfo=async()=>({branch:'feature/ui',worktree:false});
api.filesFlat=api.workspaceFiles=async()=>({files:['src/组件.jsx','src/App.jsx','src/space file.js']});
api.context=async()=>({usedTokens:10,limitTokens:100}); api.queue=async()=>({items:[]});
window.diff='diff --git a/src/App.jsx b/src/App.jsx\\n--- a/src/App.jsx\\n+++ b/src/App.jsx\\n@@ -1,3 +1,3 @@\\n const a = 1;\\n-old();\\n+fixed();\\n done();\\n';
window.report={gitRepository:true,files:[{path:'src/App.jsx',status:'M',added:1,removed:1}],diff:window.diff};
api.diff=async()=>window.report; api.runChanges=async()=>({...window.report,files:[{...window.report.files[0],diff:window.diff}]});
useStore.setState({init:async()=>{},sessionId:'test-a',workspace:'/workspace/demo',currentProjectId:'p',sessionTitle:'审阅输入与交互',projects:[{id:'p',name:'Pilot',folders:['/workspace/demo']}],lastRunId:'run-a',sessionEpoch:1});
installSubmissionFixture(api); api.sendMessage=async(id,body)=>{calls.push({name:'sendMessage',args:[id,body]});return {sessionId:id,runId:'r'};};
if (new URL(location.href).searchParams.has('queue')) {
  let entries=[{content:'按照参考图精简按钮，把操作放到消息队列里'},{content:'完成后检查粘贴附件、语音和窄屏布局'}];
  const snapshot=()=>({entries:entries.map(e=>({...e})),revision:String(entries.length)});
  api.queue=async()=>snapshot();
  api.steerQueueItem=async(_id,index)=>{entries.splice(index,1);return snapshot();};
  api.deleteQueueItem=api.steerQueueItem;
  api.updateQueueItem=async(_id,index,body)=>{entries[index]={content:body.content};return snapshot();};
  api.moveQueueItem=async(_id,from,to)=>{entries.splice(to,0,entries.splice(from,1)[0]);return snapshot();};
  installSubmissionFixture(api);
api.sendMessage=async(_id,body)=>{entries.push({content:body.content});return {sessionId:_id,runId:'r'};};
  api.cancelRun=async()=>{useStore.setState({running:false,queueHeld:true});};
  useStore.setState({running:true,runId:'run-a',sessionTitle:'精简输入与队列交互',settingsData:{model:'gpt-6-sol'},queueEntries:entries.map(e=>({...e})),queueRevision:'2',thread:{...useStore.getState().thread,rows:[{key:'u',type:'user',text:'按参考图优化输入区，加入语音输入'},{key:'t',type:'turn',runIds:['run-a'],tools:[],blocks:[{blockId:'t-b0',runId:'run-a',ordinal:0,kind:'text',phase:'final',revision:1,settled:true,text:'正在整理输入区的操作与队列交互。'}],reply:{text:'正在整理输入区的操作与队列交互。'},stats:{}}],cursor:1}});
}
createRoot(document.getElementById('root')).render(React.createElement(App));
</script></body></html>`;
const server = await createServer({ root, optimizeDeps:{include:['react/jsx-dev-runtime','pdfjs-dist']}, server:{host:'127.0.0.1',port:0,hmr:false,proxy:{}},plugins:[{name:'interaction-fixture',configureServer(server){
  server.middlewares.use('/__interaction',async(_req,res)=>{res.setHeader('Content-Type','text/html');res.end(await server.transformIndexHtml('/__interaction',fixture));});
  // 用空事件流承接测试会话的重连，避免开发代理把请求转发给本地外部服务。
  server.middlewares.use('/api/sessions/test-a/events',(_req,res)=>{res.writeHead(204);res.end();});
  server.middlewares.use('/api/sessions/ui-audit/commands',(_req,res)=>{res.setHeader('Content-Type','application/json');res.end('{"tasks":[]}');});
}}]});
let browser, electron;
async function run(page,name,url) {
  page.setDefaultTimeout(5000);
  await page.setViewportSize({width:1440,height:900});
  const errors=[];page.on('pageerror',e=>errors.push(e.message));
  await page.goto(url); await page.locator('#input-flow').waitFor();
  const input=page.locator('#input-flow'), chips=page.locator('[data-chip=attachment]');
  const mod=process.platform==='darwin'?'Meta':'Control';
  async function paste(name='note.txt') {
    await input.evaluate((el,name)=>{const data=new DataTransfer();data.items.add(new File(['content'],name,{type:'text/plain'}));el.dispatchEvent(new ClipboardEvent('paste',{clipboardData:data,bubbles:true,cancelable:true}));},name);
    await page.waitForFunction(()=>document.querySelector('#input-flow').getAttribute('aria-busy')==='false');
  }
  async function clear(){await page.evaluate(()=>store.getState().composerApi.setText(''));await input.focus();}
  // 先粘贴文件再选示例，示例只填正文，重复点击不追加相同内容。
  await paste('示例.txt');
  const starter = page.locator('.conversation-prompt').first();
  await starter.click();
  const example = await input.innerText();
  assert.match(example, /分析当前工作区/);
  assert.equal(await chips.count(), 1, '填入任务示例时保留附件');
  await starter.click();
  assert.equal(await input.innerText(), example);
  assert.equal(await chips.count(), 1);
  assert.equal(await page.evaluate(() => document.activeElement.id), 'input-flow');
  await clear();
  // Pointer and keyboard completion preserve chips, prefix and suffix. Unicode and spaces in paths.
  await input.fill('前文 '); await paste(); await input.press('End'); await input.pressSequentially('@组');
  await page.getByRole('option',{name:'src/组件.jsx',exact:true}).click();
  assert.equal(await chips.count(),1); assert.match(await input.innerText(),/前文/);
  assert.match(await page.evaluate(()=>store.getState().composerApi.getText()),/@src\/组件.jsx/);
  await input.pressSequentially('/test'); await input.press('Enter'); assert.equal(await chips.count(),1);
  assert.match(await input.innerText(),/运行项目测试/); assert.equal((await input.innerText()).includes('（test）'),false);
  await clear();await input.fill('前文 @App 后文');
  await input.evaluate(el=>{const r=document.createRange();r.setStart(el.firstChild,7);r.collapse(true);const s=getSelection();s.removeAllRanges();s.addRange(r);el.dispatchEvent(new InputEvent('input',{bubbles:true}));});
  await page.getByRole('option',{name:'src/App.jsx',exact:true}).click(); assert.match(await input.innerText(),/后文/);
  // Switching workspace under the same session invalidates cached references.
  await page.evaluate(()=>{api.filesFlat=async()=>({files:['fresh.js']});store.setState({workspace:'/workspace/next'});});
  await clear();await input.fill('@fresh');await page.getByRole('option',{name:'fresh.js',exact:true}).click();
  await page.evaluate(()=>store.setState({workspace:'/workspace/demo'}));
  // First-message references work without creating a session; all new-task entries retain workspace.
  await page.locator('#new-session').click();assert.equal(await page.evaluate(()=>store.getState().workspace),'/workspace/demo');
  assert.equal(await page.evaluate(()=>store.getState().sessionId),null);
  await input.fill('@space');await page.getByRole('option',{name:'src/space file.js',exact:true}).click();
  assert.match(await page.evaluate(()=>store.getState().composerApi.getText()),/@src\/space file.js/);
  await input.press(`${mod}+n`);assert.equal(await page.locator('#picker').count(),0);
  assert.equal(await page.evaluate(()=>store.getState().workspace),'/workspace/demo');
  // Stale async @ response must not reopen menu after Esc or replace another session's index.
  await page.evaluate(()=>{store.setState({fileIndex:{items:[]}});api.workspaceFiles=()=>new Promise(resolve=>window.resolveFiles=resolve);});
  await clear();await input.fill('@');await page.waitForFunction(()=>!!window.resolveFiles);
  const beforeLoadingEnter=await page.evaluate(()=>calls.length); await input.press('Enter'); assert.equal(await page.evaluate(()=>calls.length),beforeLoadingEnter,'读取引用时 Enter 不发送');
  await input.press('Escape');await page.evaluate(()=>resolveFiles({files:['late.txt']}));await page.waitForTimeout(50);
  assert.equal(await page.locator('.composer-suggestions').count(),0);
  // Popovers: only one open, outside click / Escape close before global task cancellation.
  await page.evaluate(()=>store.setState({sessionId:'test-a',running:true,runId:'run-a',lastRunId:'run-a'}));
  for(const id of ['perm','model','context']) {
    await page.locator(`#${id}-chip`).click();await page.keyboard.press('Escape');
    assert.equal(await page.locator(`#${id}-chip`).getAttribute('aria-expanded'),'false');
    assert.equal(await page.evaluate(()=>calls.filter(c=>c.name==='cancelRun').length),0);
    await page.locator(`#${id}-chip`).click();await page.locator('.topbar').click({position:{x:2,y:2}});
    assert.equal(await page.locator(`#${id}-chip`).getAttribute('aria-expanded'),'false');
  }
  const permission = page.locator('#perm-chip');
  await permission.press('Enter');
  assert.equal(await page.evaluate(()=>document.activeElement.getAttribute('aria-checked')), 'true');
  await page.keyboard.press('ArrowDown');
  assert.equal(await page.evaluate(()=>document.activeElement.getAttribute('role')), 'menuitemradio');
  await page.keyboard.press('Home');
  assert.equal(await page.locator('#perm-menu button').first().evaluate(el=>el===document.activeElement),true);
  await page.locator('#model-chip').click();
  assert.equal(await page.locator('#perm-menu').count(),0);await page.keyboard.press('Escape');
  // 权限与用量菜单在缺少 CSS Anchor / Popover API 时仍可键盘操作。
  await page.evaluate(()=>{
    window.savedLayerSupport={css:CSS.supports,popover:HTMLElement.prototype.showPopover};
    CSS.supports=(...args)=>args.some(arg=>arg.includes('anchor')) ? false : savedLayerSupport.css(...args);
    HTMLElement.prototype.showPopover=undefined;
  });
  await permission.press('ArrowDown');
  await page.locator('#perm-menu').waitFor();
  await page.keyboard.press('Escape');
  assert.equal(await permission.evaluate(el=>el===document.activeElement),true);
  const contextChip = page.locator('#context-chip');
  await contextChip.press('Enter');
  await page.getByRole('dialog',{name:'上下文与请求用量'}).waitFor();
  await page.keyboard.press('Escape');
  assert.equal(await contextChip.evaluate(el=>el===document.activeElement),true);
  await page.evaluate(()=>{
    CSS.supports=savedLayerSupport.css;
    HTMLElement.prototype.showPopover=savedLayerSupport.popover;
    delete window.savedLayerSupport;
  });

  // 审批失败后允许重试；发送给服务端的判定仍由用户选择，卡片等 SSE 确认后才消失。
  await page.evaluate(()=>{
    store.setState({pendingApprovals:{'approval-ui':{callId:'approval-ui',agent:null,name:'运行检查命令',args:'npm run check'}}});
    window.failApproval=true;
    api.approval=async (...args)=>{calls.push({name:'approval',args});if(failApproval) throw Error('模拟审批失败');};
  });
  const approval = page.getByRole('region',{name:'待审批操作'});
  await approval.getByRole('button',{name:'拒绝',exact:true}).press('Enter');
  await page.locator('#notice-text').filter({hasText:/模拟审批失败/}).waitFor();
  assert.equal(await approval.getByRole('button',{name:'批准',exact:true}).isEnabled(),true);
  await page.evaluate(()=>window.failApproval=false);
  await approval.getByRole('button',{name:'批准',exact:true}).press('Enter');
  await approval.getByRole('status').filter({hasText:'正在确认审批'}).waitFor();
  assert.deepEqual(await page.evaluate(()=>calls.filter(call=>call.name==='approval').map(call=>call.args)),[
    ['approval-ui',false,undefined,undefined],['approval-ui',true,undefined,undefined]
  ]);
  await page.evaluate(async()=>{
    const {applyEvent}=await import('/src/thread-reducer.js');
    store.setState(draft=>applyEvent(draft,{type:'approval.resolved',sequence:3,payload:{callId:'approval-ui',decision:'APPROVED'}},{live:true}));
  });
  await approval.waitFor({state:'hidden'});
  await page.evaluate(()=>store.getState().hideNotice());

  // Failed settings save preserves the form; this fixture never changes real credentials.
  await page.locator('#model-chip').click();
  await page.locator('#model-menu').getByRole('button',{name:'模型设置'}).click();
  await page.getByLabel('模型名称',{exact:true}).fill('test-model');
  await page.evaluate(()=>api.saveModel=async()=>{throw Error('offline');});
  await page.locator('#settings-model-save').click();
  assert.equal(await page.getByLabel('模型名称',{exact:true}).inputValue(),'test-model');
  const settingsClose = page.getByRole('button', { name: '关闭弹窗', exact: true });
  // 隐藏窗口里的 Electron 不推帧，弹层入场缩放缓存在 0.95，量渲染尺寸会得到 34.2。这里量布局尺寸。
  const closeBounds = await settingsClose.evaluate(el => { const style = getComputedStyle(el); return { width: parseFloat(style.width), height: parseFloat(style.height) }; });
  assert.ok(closeBounds.width >= 28 && closeBounds.height >= 28);
  assert.match(await settingsClose.getAttribute('title'), /Esc/);
  await page.screenshot({path:join(temp,`${name}-settings-close.png`)});
  await page.keyboard.press('Escape');
  await page.evaluate(()=>store.getState().setUi({settingsOpen:true}));
  await settingsClose.click();
  assert.equal(await page.locator('.modal').count(),0,'统一关闭按钮关闭设置弹窗');
  await input.fill('暂停请求中不能发'); await page.evaluate(()=>store.setState({pausing:true}));
  await input.press('Enter');assert.equal(await page.evaluate(()=>calls.filter(c=>c.name==='sendMessage').length),0);
  await page.evaluate(()=>store.setState({pausing:false}));
  // One primary action: stop with empty draft, queue with text/files; steer lives on its queue row.
  await clear();await page.getByRole('button',{name:'停止当前任务',exact:true}).click();
  assert.equal(await page.evaluate(()=>calls.filter(c=>c.name==='cancelRun').length),1);
  assert.equal(await page.getByLabel('运行中发送方式').count(),0);
  assert.equal(await page.locator('#task-live-controls').count(),0);
  await input.fill('排队要求');await page.locator('#send').click();
  await page.waitForFunction(()=>calls.filter(c=>c.name==='sendMessage').length===1);
  assert.equal(await page.evaluate(()=>calls.filter(c=>c.name==='sendMessage').length),1);
  await page.evaluate(()=>{api.queue=async()=>({entries:[{content:'按图优化'}],revision:'v1'});store.setState({running:true,runId:'run-a',cancelling:false,queueEntries:[{text:'按图优化'}],queueRevision:'v1'});api.steerQueueItem=async(...args)=>{calls.push({name:'steerQueueItem',args});return {entries:[],revision:'v2'};};});
  await page.getByRole('button',{name:'立即发送',exact:true}).click();
  assert.equal(await page.evaluate(()=>calls.filter(c=>c.name==='steerQueueItem').length),1);
  assert.deepEqual(await page.evaluate(()=>calls.find(c=>c.name==='steerQueueItem').args),['test-a',0,{runId:'run-a',revision:'v1'}]);
  await page.evaluate(()=>{store.setState({queueEntries:[{text:'失败时保留'}],queueRevision:'v2'});api.queue=async()=>({entries:[{content:'失败时保留'}],revision:'v2'});api.steerQueueItem=async()=>{throw Error('任务已结束');};});
  await page.getByRole('button',{name:'立即发送',exact:true}).click();await page.waitForFunction(()=>!store.getState().queueBusy);
  assert.match(await page.locator('.queue-text').innerText(),/失败时保留/);
  assert.match(await page.locator('#notice').innerText(),/立即发送失败/);
  await page.evaluate(()=>api.queue=async()=>({items:[]}));
  await paste();await input.press('Escape');assert.equal(await chips.count(),1,'停止任务保留草稿附件');
  // Queue takeback failure rollback / success restores editable draft in composer.
  await clear();await page.evaluate(()=>{store.setState({running:false,queueEntries:[{text:'queued'}],queueRevision:'v3'});api.queue=async()=>({entries:[{content:'queued'}],revision:'v3'});api.deleteQueueItem=async()=>{throw Error('offline');};});
  await page.getByRole('button',{name:'收回',exact:true}).click();await page.waitForFunction(()=>!store.getState().queueTakingBack&&!store.getState().queueBusy);
  assert.match(await page.locator('.queue-text').innerText(),/queued/);
  await page.evaluate(()=>{api.deleteQueueItem=async()=>{api.queue=async()=>({entries:[]});return {entries:[]};};});
  await page.getByRole('button',{name:'收回',exact:true}).click();await page.waitForFunction(()=>store.getState().queueEntries.length===0&&!store.getState().queueTakingBack);
  assert.match(await input.innerText(),/queued/);
  await clear();
  // In-flight send, switch session, late failure cannot mutate the new conversation or lose original draft.
  await input.fill('slow original');await paste('slow.txt');
  await page.evaluate(()=>{api.sendMessage=()=>new Promise((resolve,reject)=>{window.rejectSend=reject;window.resolveSend=resolve;});});
  await page.locator('#send').click();await page.waitForFunction(()=>!!window.rejectSend);
  await page.evaluate(()=>store.setState(s=>{s.sessionId='test-b';s.sessionEpoch++;s.thread.rows=[];}));
  await page.evaluate(()=>rejectSend(Error('late failure')));await page.waitForFunction(()=>document.querySelector('#input-flow').getAttribute('aria-busy')==='false');
  assert.equal(await input.innerText(),'');assert.equal(await page.evaluate(()=>store.getState().thread.rows.length),0);
  await page.evaluate(()=>store.setState(s=>{s.sessionId='test-a';s.sessionEpoch++;}));await page.waitForFunction(()=>document.querySelectorAll('[data-chip=attachment]').length===1);
  assert.match(await input.innerText(),/slow original/);
  // Presentation keeps unique content and actions, folds details, reveals failure.
  await page.evaluate(()=>{store.setState(s=>{s.thread.rows=[
    {key:'u',type:'user',text:'检查',sequence:1},
    {key:'p',type:'plan',items:[]},
    {key:'t',type:'turn',tools:[{callId:'t1',name:'run_command',args:'npm test',status:'error',body:'failure detail'}],blocks:[{blockId:'t-c1',ordinal:0,kind:'tool',revision:1,settled:true,toolCall:{callId:'t1',name:'run_command',args:'npm test',status:'error',body:'failure detail'}},{blockId:'t-r1',ordinal:1,kind:'text',phase:'final',revision:1,settled:true,text:'唯一结论'}],reply:{text:'唯一结论'},stats:{inputTokens:12,outputTokens:4,finishedAt:Date.now()}},
    {key:'r',type:'result',title:'已完成',detail:'唯一结论',tone:'ok',runIds:['run-a']}
  ];});});
  assert.equal(await page.locator('.plan-card').count(),0);assert.equal(await page.getByText('唯一结论',{exact:true}).count(),1);
  assert.equal(await page.locator('.turn-stats-detail').getAttribute('open'),null);
  assert.equal(await page.locator('.tool-group').getAttribute('open'),null,'操作组默认收起，失败也不替他撑开');
  assert.equal(await page.locator('.tool-row').count(),0,'收起时组内不挂载操作行，上滑历史不为它付出渲染成本');
  await page.locator('.tool-group.conversation-tools > summary').click();
  await page.locator('.tool-row').first().waitFor({ state: 'attached' });
  assert.equal(await page.locator('.tool-row.is-open').count(),1,'组内只有失败行自动露出详情');
  await page.locator('.tool-group.conversation-tools > summary').click();
  // 已中断只是收尾常态，不该把单行详情撑开（上滑历史时尤其不该顶走阅读位置）。
  await page.evaluate(()=>{store.setState(s=>{s.thread.rows=[
    {key:'u',type:'user',text:'检查',sequence:1},
    {key:'t',type:'turn',tools:[{callId:'t2',name:'grep',args:'cacheHit',status:'interrupted',body:'已中断：这一轮结束时没有收到结果'}],blocks:[{blockId:'t-c2',ordinal:0,kind:'tool',revision:1,settled:true,toolCall:{callId:'t2',name:'grep',args:'cacheHit',status:'interrupted',body:'已中断：这一轮结束时没有收到结果'}},{blockId:'t-r2',ordinal:1,kind:'text',phase:'final',revision:1,settled:true,text:'唯一结论'}],reply:{text:'唯一结论'},stats:{inputTokens:12,outputTokens:4,finishedAt:Date.now()}}
  ];});});
  await page.locator('.tool-group.conversation-tools > summary').click();
  await page.locator('.tool-row').first().waitFor({ state: 'attached' });
  assert.equal(await page.locator('.tool-group').getAttribute('open'), '', '点组头才展开操作组');
  assert.equal(await page.locator('.tool-row.is-open').count(), 0, '已中断的行保持收起');
  assert.match(await page.locator('.conversation-tool-state.is-interrupted').innerText(),/已中断/,'收起时仍在行内标出已中断');
  await page.locator('button.conversation-tool-line').first().click();
  assert.equal(await page.locator('.tool-row.is-open').count(),1,'手动点击才展开');
  // Submitted text files survive history replay as one downloadable card; task summary omits local paths.
  await page.evaluate(()=>{
    const filePath='/home/u/.pilot/attachments/test-a/12345678-1234-1234-1234-123456789abc-notes.docx';
    const inline='[附件 notes.docx (application/vnd.openxmlformats-officedocument.wordprocessingml.document)]\nline one\nline two\n[附件结束 notes.docx]';
    const saved=`[附件 notes.docx (application/vnd.openxmlformats-officedocument.wordprocessingml.document) 已保存到 ${filePath}，需要时用工具读取]`;
    const text=`检查这个\n\n${inline}\n\n${saved}`;
    store.setState(s=>{
      s.task={originalGoal:text,acceptance:[{text:'验证附件路径不暴露',checked:false}]};
      s.thread.rows=[{key:'attachment',type:'user',text,sequence:2,attachments:[],imagePositions:[],start:2,end:2}];
    });
  });
  assert.equal(await page.locator('.msg-user .file-card').count(),1);
  assert.equal(await page.locator('.msg-user .file-card-action[download]').getAttribute('href'),'/api/sessions/test-a/attachments/12345678-1234-1234-1234-123456789abc-notes.docx?name=notes.docx');
  assert.equal(await page.locator('.msg-user .file-card-name').innerText(),'notes.docx');
  await page.evaluate(()=>{window.api.attachmentPreviewText=async()=>({text:'line one\nline two'});});
  await page.getByRole('button',{name:'预览附件 notes.docx'}).click();
  await page.getByRole('dialog',{name:'附件预览：notes.docx'}).waitFor();
  assert.match(await page.locator('.attachment-preview pre').innerText(),/line one\nline two/);
  assert.match(await page.locator('.attachment-preview footer[role="status"]').innerText(),/不还原 Office 版式/);
  if(name==='chromium') {
    await page.screenshot({path:join(temp,'chromium-attachment-preview.png'),animations:'disabled'});
    await page.setViewportSize({width:390,height:844});
    const previewBounds=await page.locator('.attachment-preview').boundingBox();
    assert.ok(previewBounds.x>=0 && previewBounds.x+previewBounds.width<=390,'附件预览在手机宽度内');
    assert.equal(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth+1),true,'附件预览不造成横向溢出');
    await page.screenshot({path:join(temp,'chromium-attachment-preview-mobile.png'),animations:'disabled'});
    await page.setViewportSize({width:1440,height:900});
  }
  const previewTrigger = page.getByRole('button',{name:'预览附件 notes.docx'});
  const beforeEscape = await page.evaluate(()=>calls.filter(call=>call.name==='cancelRun').length);
  await page.evaluate(()=>store.setState({running:true}));
  await page.keyboard.press('Escape');
  await page.locator('.attachment-preview').waitFor({state:'hidden'});
  assert.equal(await previewTrigger.evaluate(el=>el===document.activeElement),true);
  assert.equal(await page.evaluate(()=>calls.filter(call=>call.name==='cancelRun').length),beforeEscape);
  await page.evaluate(()=>{
    store.setState({running:false});
    window.savedShowModal=HTMLDialogElement.prototype.showModal;
    HTMLDialogElement.prototype.showModal=undefined;
  });
  await previewTrigger.click();
  const inlinePreview = page.getByRole('region',{name:'附件预览：notes.docx'});
  await inlinePreview.getByText('line one', {exact:false}).waitFor();
  await inlinePreview.getByRole('button',{name:'关闭预览'}).press('Escape');
  await inlinePreview.waitFor({state:'hidden'});
  assert.equal(await previewTrigger.evaluate(el=>el===document.activeElement),true);
  await page.evaluate(()=>{HTMLDialogElement.prototype.showModal=savedShowModal;});
  assert.equal(await page.locator('#task-contract-summary').innerText().then(text=>text.includes('/home/u/.pilot/attachments')),false);
  // PDF is fetched as attachment data and rendered by PDF.js; never navigate to the PDF URL.
  await page.evaluate(()=>{
    const path='/home/u/.pilot/attachments/test-a/12345678-1234-1234-1234-123456789abc-sample.pdf';
    const inline='[附件 sample.pdf (application/pdf)]\n[附件结束 sample.pdf]';
    const saved=`[附件 sample.pdf (application/pdf) 已保存到 ${path}，需要时用工具读取]`;
    const text=`查看 PDF\n\n${inline}\n\n${saved}`;
    store.setState(s=>{s.task={originalGoal:text};s.thread.rows=[{key:'pdf-attachment',type:'user',text,sequence:3,attachments:[],imagePositions:[],start:3,end:3}];});
  });
  let pdfRequestType='';
  const pdfConsoleErrors=[];
  const capturePdfConsole=message=>{if(message.type()==='error')pdfConsoleErrors.push(message.text());};
  page.on('console',capturePdfConsole);
  await page.route('**/api/sessions/test-a/attachments/*',route=>{
    if(!route.request().url().includes('sample.pdf')) return route.continue();
    pdfRequestType=route.request().resourceType();
    return route.fulfill({status:200,contentType:'application/pdf',body:makePdfFixture()});
  });
  await page.getByRole('button',{name:'预览附件 sample.pdf'}).click();
  await page.getByRole('group',{name:'PDF 阅读工具'}).getByText('1 / 1',{exact:true}).waitFor().catch(async error => {
    console.error('PDF preview:', await page.locator('body').innerText(), errors, pdfConsoleErrors);
    throw error;
  });
  await page.waitForFunction(()=>{
    const canvas=document.querySelector('.pdf-attachment-scroll canvas');
    if(!canvas || canvas.hidden || canvas.width<500 || canvas.height<600) return false;
    const pixels=canvas.getContext('2d').getImageData(0,0,canvas.width,canvas.height).data;
    let ink=0;for(let i=0;i<pixels.length;i+=4) if(pixels[i]<180&&pixels[i+1]<180&&pixels[i+2]<180) ink++;
    return ink>100;
  }).catch(async error=>{
    const snapshot=await page.locator('.pdf-attachment-viewer').evaluate(viewer=>{
      const canvas=viewer.querySelector('canvas'),context=canvas?.getContext('2d');
      return {text:viewer.innerText,
        canvas:canvas&&[canvas.width,canvas.height,canvas.clientWidth,canvas.hidden],
        scroll:viewer.querySelector('.pdf-attachment-scroll')?.clientWidth,
        darkPixels:context ? context.getImageData(0,0,canvas.width,canvas.height).data.filter((v,i)=>i%4===0&&v<180).length : null};
    });
    throw new Error(`PDF 预览没有完成：${JSON.stringify(snapshot)} ${pdfConsoleErrors.join(' | ')}`,{cause:error});
  });
  page.off('console',capturePdfConsole);
  assert.deepEqual(pdfConsoleErrors,[],`PDF.js 控制台错误: ${pdfConsoleErrors.join(' | ')}`);
  assert.equal(pdfRequestType,'fetch','PDF 作为数据请求，不通过浏览器文档导航触发系统下载器');
  assert.equal(await page.getByRole('button',{name:'下一页'}).isDisabled(),true);
  const pdfWidthBeforeZoom=await page.locator('.pdf-attachment-scroll canvas').evaluate(canvas=>{
    window.__pdfHiddenMutations = 0;
    const obs = new MutationObserver(() => { if (canvas.hidden) window.__pdfHiddenMutations++; });
    obs.observe(canvas, { attributes: true, attributeFilter: ['hidden'] });
    window.__pdfObs = obs;
    return canvas.clientWidth;
  });
  await page.getByRole('button',{name:'放大'}).click();
  assert.equal(await page.getByText('110%').count(),1);
  await page.waitForFunction(before=>document.querySelector('.pdf-attachment-scroll canvas')?.clientWidth>before,pdfWidthBeforeZoom);
  const pdfFlickerCount = await page.evaluate(() => { window.__pdfObs?.disconnect(); return window.__pdfHiddenMutations; });
  assert.equal(pdfFlickerCount, 0, 'PDF 缩放重绘期间画布保持双缓冲显示，不得隐藏闪烁');
  if(name==='chromium') {
    await page.screenshot({path:join(temp,'chromium-pdf-preview.png'),animations:'disabled'});
    await page.setViewportSize({width:390,height:844});
    const pdfBounds=await page.locator('.attachment-preview').boundingBox();
    assert.ok(pdfBounds.x>=0 && pdfBounds.x+pdfBounds.width<=390,'PDF 预览在手机宽度内');
    await page.screenshot({path:join(temp,'chromium-pdf-preview-mobile.png'),animations:'disabled'});
    await page.setViewportSize({width:1440,height:900});
  }
  await page.keyboard.press('Escape');
  // Structured XLSX spreadsheet table preview with sheet tabs and right-aligned numeric columns.
  await page.evaluate(()=>{
    const xlsxPath='/home/u/.pilot/attachments/test-a/12345678-1234-1234-1234-123456789abc-summary.xlsx';
    const text=`检查报表\n\n[附件 summary.xlsx (application/vnd.openxmlformats-officedocument.spreadsheetml.sheet) 已保存到 ${xlsxPath}，需要时用工具读取]`;
    window.api.attachmentPreviewText=async()=>({text:'[sheet] 采购汇总\n物料 | 数量 | 金额\n伺服电机 | 12 | 4800.00\n传感器 | 5 | 950.50\n[sheet] 备注\n项 | 说明\n币种 | CNY'});
    store.setState(s=>{s.thread.rows=[{key:'xlsx-attachment',type:'user',text,sequence:4,attachments:[],imagePositions:[],start:4,end:4}];});
  });
  await page.getByRole('button',{name:'预览附件 summary.xlsx'}).click();
  await page.locator('.sdoc-table').waitFor();
  assert.equal(await page.locator('.sdoc-tab').count(),2,'多工作表展示页签切换');
  assert.equal(await page.locator('.sdoc-table td.is-num').first().evaluate(el=>getComputedStyle(el).textAlign),'right','表格数值列自动右对齐');
  if(name==='chromium') await page.screenshot({path:join(temp,'chromium-xlsx-preview.png'),animations:'disabled'});
  await page.keyboard.press('Escape');
  // Review expanded, line-range feedback preserves draft attachments; never sends automatically.
  await page.locator('#toggle-activity').click();await page.locator('#panel-changes').waitFor();
  await page.getByRole('button',{name:'全屏审阅',exact:true}).click();await page.locator('.change-row-name').getByText('App.jsx',{exact:true}).click();
  await page.getByRole('button',{name:'选择原文件第 2 行',exact:true}).click();
  await page.getByRole('button',{name:'选择现文件第 2 行',exact:true}).click({modifiers:['Shift']});
  await page.getByLabel('审阅意见').fill('处理空输入边界');
  const sentBefore=await page.evaluate(()=>calls.filter(c=>c.name==='sendMessage').length);
  await page.getByRole('button',{name:'引用到输入框',exact:true}).click();
  assert.equal(await chips.count(),1);assert.match(await input.innerText(),/处理空输入边界/);
  assert.match(await input.innerText(),/原文件:2 → 现文件:2/);
  assert.equal(await page.evaluate(()=>calls.filter(c=>c.name==='sendMessage').length),sentBefore);
  await page.getByLabel('审阅范围').selectOption('run');await page.waitForTimeout(80);
  assert.match(await page.locator('.review-scope-note').innerText(),/差异仍相对 HEAD/);
  await page.locator('.change-row-name').getByText('App.jsx',{exact:true}).click();
  assert.equal(await page.locator('.change-view-undo').count(),0,'最近任务范围仅供审阅');
  await page.getByLabel('审阅范围').selectOption('workspace');
  // 关闭尚在读取的检查点，旧响应到达时不能重新打开弹窗。
  await page.evaluate(()=>{
    api.checkpoints=()=>new Promise(resolve=>{window.finishCheckpoint=resolve;});
    window.pendingCheckpoint=store.getState().openCheckpoint(1);
  });
  const checkpoint=page.locator('#checkpoint-dialog');
  await checkpoint.getByRole('status').filter({hasText:'正在检查后续改动…'}).waitFor();
  await page.keyboard.press('Escape');
  await page.evaluate(async ()=>{
    const info={input:'原输入',runs:1,conversationAvailable:true,code:{ready:true,files:[]}};
    finishCheckpoint(info);
    await pendingCheckpoint;
    window.checkpointFixture=info;
  });
  assert.equal(await checkpoint.count(),0);
  await page.evaluate(()=>store.getState().setUi({checkpointDialog:{sequence:1,info:checkpointFixture}}));
  await checkpoint.getByText('没有文件需要还原。',{exact:false}).waitFor();
  assert.equal(await checkpoint.getByRole('radio',{name:/只撤代码/}).isDisabled(),true);
  await page.keyboard.press('Escape');
  await checkReview(page, name, temp);
  await checkSideChat(page, name, temp);
  await checkVoice(page, name, temp);
  await checkQueue(page, name, temp);
  await checkWorkbench(page, name, temp).catch(async error => {
    console.error('Page errors:', errors);
    console.error(await page.locator('body').innerText());
    if(name==='chromium') await page.screenshot({ path: join(temp, name + '-failure.png') }).catch(() => {});
    throw error;
  });
  // Final responsive evidence; reject page-level overflow and hidden stop action.
  await page.evaluate(()=>store.getState().setUi({inspectorOpen:false,sidebarOpen:false}));
  for(const width of [1440,768,390]) {
    await page.setViewportSize({width,height:900});await page.waitForFunction(()=>document.querySelector('.main').getBoundingClientRect().width >= innerWidth - (innerWidth > 960 ? 60 : 0) - 2);
    if(width<=960) await page.waitForFunction(()=>document.querySelector('#sidebar').getBoundingClientRect().right<=1);
    assert.equal(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth+1),true,`${width}px 不横向溢出`);
    assert.ok(await page.locator('.main').evaluate(el=>el.getBoundingClientRect().width)>=width-(width>960?60:0)-2,`${width}px 主区占满可用宽度`);
    if(name==='chromium') await page.screenshot({path:join(temp,`${name}-${width}.png`),animations:'disabled'});
    if(width===390) {
      await page.evaluate(()=>store.setState({running:true,runId:'run-a'}));
      await page.waitForFunction(()=>document.querySelector('#send')?.getBoundingClientRect().right<=innerWidth);
      assert.ok(await page.locator('#send').isVisible());
      if(name==='chromium') await page.screenshot({path:join(temp,`${name}-mobile-running.png`),animations:'disabled'});
      await page.evaluate(()=>store.setState({running:false}));
    }
  }
  await page.setViewportSize({width:1440,height:900});await page.evaluate(()=>store.getState().setUi({inspectorOpen:true,reviewExpanded:true,changeView:'src/App.jsx'}));
  await page.waitForTimeout(250); if(name==='chromium') await page.screenshot({path:join(temp,`${name}-review.png`),animations:'disabled'});
  await page.setViewportSize({width:390,height:844});await page.reload();await input.waitFor();
  await page.waitForFunction(()=>document.querySelector('#sidebar').getBoundingClientRect().right<=1);
  await page.locator('#sidebar-toggle').click();
  await page.waitForFunction(()=>document.querySelector('#sidebar').getBoundingClientRect().left<=innerWidth-52);
  await page.getByRole('button',{name:'关闭导航',exact:true}).click({position:{x:380,y:100}});
  await page.waitForFunction(()=>document.querySelector('#sidebar').getBoundingClientRect().right<=1);
  assert.deepEqual(errors,[]);console.log(`${name}: PASS combined interactions, failure/race boundaries, review, responsive layouts`);
}
try {
  const listening = once(server.httpServer, 'listening');
  server.httpServer.listen(0, '127.0.0.1');
  await listening;
  const url=`http://127.0.0.1:${server.httpServer.address().port}/__interaction`;
  if(process.argv.includes('--serve')) { console.log('Fixture:',url); await new Promise(()=>{}); }
  browser=await chromium.launch({...browserOptions(),args:['--use-fake-device-for-media-stream','--use-fake-ui-for-media-stream']});await run(await browser.newPage(), 'chromium',url);await browser.close();browser=null;
  if (!process.argv.includes('--chromium-only')) {
    const main=join(temp,'main.cjs');await writeFile(main,`const {app,BrowserWindow}=require('electron');app.commandLine.appendSwitch('use-fake-device-for-media-stream');app.commandLine.appendSwitch('use-fake-ui-for-media-stream');app.whenReady().then(()=>{let w=new BrowserWindow({show:false,webPreferences:{contextIsolation:true,nodeIntegration:false}});w.loadURL(${JSON.stringify(url)});});`);
    const env={...process.env};delete env.ELECTRON_RUN_AS_NODE;
    electron=await _electron.launch({executablePath:electronBinary(),args:[main],env});
    await run(await electron.firstWindow(),'electron',url);
  }
  console.log('Screenshots:',temp);
} finally {await browser?.close();await electron?.close();await server.close();}
