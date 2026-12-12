import { electronBinary } from '../../../pilot-desktop/brand-host.mjs';
import { build, preview } from 'vite';
import { chromium, _electron } from 'playwright-core';
import { browserOptions } from './browser-options.mjs';
import assert from 'node:assert/strict';
import { mkdtemp, writeFile, rm, cp } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { fileURLToPath } from 'node:url';
import { spawn } from 'node:child_process';

const root = fileURLToPath(new URL('..', import.meta.url));
const temp = await mkdtemp(join(tmpdir(), 'pilot-request-usage-'));
const categories = ['system','tools','rules','skills','mcp','agents','runtime','summary','conversation'];
const labels = ['系统提示','工具定义','项目约定与记忆','技能','MCP 工具','子代理定义','任务状态','压缩摘要','对话与工具结果'];
const report = { id:'request-1', purpose:'main', model:'test-model', provider:'generic', startedAt:100, durationMs:2310, firstTokenMs:321, status:'completed',
  usage:{inputTokens:61200,outputTokens:500,cachedInputTokens:48960,cacheWriteTokens:0,exact:true,cacheReadObserved:true,cacheWriteObserved:true},
  context:{totalTokens:61200,estimated:true,attachments:1,parts:categories.map((category,i)=>({category,label:labels[i],tokens:[1100,5100,156,4600,3700,1500,944,6900,37200][i]}))},
  cost:{currency:'USD',total:0.005,input:0.002,cachedInput:0.001,cacheWrite:0,output:0.002,source:'测试报价',note:'按模型用量与单价估算，以服务商账单为准'},
  prefix:{change:'append_only'} };
const totals = {requests:1,observedCacheRequests:1,observedCacheInputTokens:61200,cacheReadTokens:48960,cacheWriteTokens:0,pricedRequests:1,costs:{USD:0.005},exact:true};
const fixture = `<html lang="zh-CN"><head><meta charset="UTF-8"><meta name="viewport" content="width=device-width, initial-scale=1"><title>Pilot 请求用量</title><link rel="icon" href="data:,"></head><body><div id="root"></div><script type="module">
      import React from 'react'; import {createRoot} from 'react-dom/client';
      import {Composer} from '/src/components/Composer.jsx'; import {UiProvider} from '/src/components/UiProvider.js'; import {ModelRuntimeSettings} from '/src/components/model/ModelRuntimeSettings.jsx';
      import {useStore} from '/src/store.js'; import {api} from '/src/api.js';
      import {UsageSettings} from '/src/components/settings/UsageSettings.tsx';
      import {applyEvent, initialThread, prependHistoryPage} from '/src/thread-reducer.js';
      import '/src/styles.css';
      import '/src/components/settings.css';
      document.documentElement.dataset.theme='dark'; window.store=useStore; window.api=api; window.applyEvent=applyEvent; window.initialThread=initialThread;
      window.EventSource=class { constructor(){window.sse=this;this.handlers={};} addEventListener(type,handler){this.handlers[type]=handler;} close(){} };
      window.event=(event,live=true)=>{if(live) { window.sse.handlers[event.type]?.({data:JSON.stringify(event)}); useStore.getState().flushEvents(); } else useStore.setState(d=>applyEvent(d,event,{live:false}));};
      window.reset=()=>useStore.setState({sessionId:'usage-test',runId:null,running:false,cursor:0,requestReports:[],latestContextReport:null,runUsage:null,thread:initialThread(),pendingInputs:[],queue:[],contextStatus:{limitTokens:300000,usedTokens:61200,canCompact:true},settingsData:{model:'test-model',modelEndpoint:'https://example.test/v1'}});
      reset(); useStore.getState().setUi({themeMode:'dark'}); useStore.getState().connectSse('usage-test',0);
      api.context=async()=>{if(window.failContext) throw Error('测试上下文离线');return {usedTokens:61200,limitTokens:300000,canCompact:!useStore.getState().running};};
      window.runtimeTarget={model:'test-model',endpoint:'https://example.test/v1'};window.runtimeValues={};
      window.runtimeKey=()=>JSON.stringify(window.runtimeTarget);
      api.modelRuntime=async()=>({timeoutDefaults:{totalSeconds:900,idleSeconds:600},timeouts:{totalSeconds:900,idleSeconds:600},...window.runtimeTarget,options:{provider:'auto',cacheMode:'auto',pricing:{currency:'USD'}},effective:{provider:'generic'},...window.runtimeValues[runtimeKey()],capabilityDiscovery:window.capabilityReport,webSearchSource:window.capabilityReport?.message});
      const realSaveModelRuntime=api.saveModelRuntime;
      api.saveModelRuntime=async(value)=>{window.saved=value; if(window.failSave)throw Error('测试保存失败');const result=await realSaveModelRuntime(value);window.runtimeValues[JSON.stringify({model:value.model,endpoint:value.endpoint})]=result;return result;};
      const mount=createRoot(document.getElementById('root'));
      window.settingsVersion=0;
      window.renderUsage=()=>mount.render(React.createElement(UiProvider,null,React.createElement('div',{id:'settings',style:{maxWidth:620,margin:'24px auto',padding:16}},React.createElement(UsageSettings))));
      window.renderSettings=()=>mount.render(React.createElement(UiProvider,null,React.createElement('div',{id:'settings',style:{maxWidth:620,margin:'24px auto',padding:16}},React.createElement(ModelRuntimeSettings,{key:++window.settingsVersion,...window.runtimeTarget}))));
      mount.render(React.createElement(UiProvider,null,React.createElement('div',{style:{height:'100dvh',display:'flex',flexDirection:'column',justifyContent:'flex-end',padding:'20px'}},React.createElement(Composer))));
      if(new URL(location.href).searchParams.has('inspect')) {
        const report=${JSON.stringify(report)},details=${JSON.stringify(totals)};
        useStore.setState({requestReports:[report],latestContextReport:report,runUsage:{details}});
        api.context=async()=>({limitTokens:300000,usedTokens:61200,canCompact:true});
        setTimeout(()=>document.getElementById('context-chip')?.click(),200);
      }
    </script></body></html>`;
const entry = `.request-usage-fixture-${process.pid}.html`, file = join(root,entry);
try { await writeFile(file,fixture); await build({root,build:{outDir:temp,emptyOutDir:false,rollupOptions:{input:file}}}); }
finally { await rm(file,{force:true}); }
await cp(join(root,'../src/main/resources/static/fonts'),join(temp,'fonts'),{recursive:true});
const server=await preview({root,build:{outDir:temp},preview:{host:'127.0.0.1',port:0,proxy:{}}});
let browser,electron,url;
async function run(page,name){
  await page.route('**/api/settings/model/runtime',async route=>{
    assert.equal(route.request().method(),'PUT');
    assert.match(route.request().headers()['content-type'] || '',/application\/json/,'保存请求使用 JSON Content-Type');
    const body=route.request().postDataJSON();
    const total=body.options.timeoutSeconds??900,idle=body.options.idleTimeoutSeconds??600;
    await route.fulfill({contentType:'application/json',body:JSON.stringify({...body,supportedCompactionModes:['auto','local','short','prefix'],effective:{provider:'generic',compactionMode:body.options.compactionMode},timeoutDefaults:{totalSeconds:900,idleSeconds:600},timeouts:{totalSeconds:total,idleSeconds:idle===0?total:Math.min(idle,total)}})});
  });
  const errors=[]; page.on('pageerror',e=>errors.push(e.message)); await page.goto(url); await page.locator('#context-chip').waitFor();
  assert.equal(await page.evaluate(()=>typeof sse.handlers['model.request']), 'function','真实 SSE 订阅包含明细');
  let seq=0;
  const send=async(type,payload,runId='run-a',live=true)=>page.evaluate(({type,payload,runId,sequence,live})=>window.event({type,payload,runId,sequence,sessionId:'usage-test',timestamp:Date.now()},live),{type,payload,runId,sequence:++seq,live});
  await send('run.started',{input:'检查请求成本'});
  await send('model.request',{report}); await send('model.request',{report});
  await send('run.usage',{modelRequests:1,inputTokens:61200,outputTokens:500,cachedInputTokens:48960,contextTokens:61200,contextLimit:300000,exact:true,details:totals});
  assert.equal(await page.evaluate(()=>store.getState().requestReports.length),1,'重复 SSE 不重复明细');
  assert.equal(await page.evaluate(()=>store.getState().thread.rows.find(row=>row.type==='turn').requests.length),1);
  await page.locator('#context-chip').click();
  const panel=page.getByRole('dialog',{name:'上下文与请求用量'}); await panel.waitFor();
  assert.equal(await panel.locator('.context-composition-list li').count(),9);
  assert.equal(await panel.locator('.context-composition-list').evaluate(el=>getComputedStyle(el).display),'grid','分类列表不被旧菜单样式覆盖');
  assert.match(await panel.innerText(),/80%/); assert.match(await panel.innerText(),/USD 0.005/);
  assert.match(await panel.innerText(),/媒体开销未计入/);
  assert.equal(await panel.getByRole('button',{name:'压缩上下文',exact:true}).isDisabled(),true,'运行期间禁止手动压缩');
  for(const width of [1440,768,390]){
    await page.setViewportSize({width,height:900});
    const box=await panel.boundingBox(); assert.ok(box.x>=0 && box.x+box.width<=width+1 && box.y>=0,`${name} ${width}: panel within viewport`);
    assert.equal(await panel.evaluate(el=>el.scrollWidth<=el.clientWidth+1),true,`${name} ${width}: no horizontal overflow`);
    await page.screenshot({path:join(temp,`${name}-${width}.png`)});
    if (width === 390) {
      await panel.evaluate(el => el.scrollTop = el.scrollHeight);
      await page.screenshot({path:join(temp,`${name}-coverage.png`)});
      await panel.evaluate(el => el.scrollTop = 0);
    }
  }
  await page.setViewportSize({width:390,height:500});
  assert.equal(await panel.evaluate(el=>el.clientHeight<el.scrollHeight),true,'低矮视口可以滚动查看全部明细');
  assert.ok((await panel.locator('.context-composition-bar').boundingBox()).height>=6,'进度条不被低矮视口挤没');
  await page.evaluate(()=>store.getState().setTheme('light'));
  await page.screenshot({path:join(temp,`${name}-light-compact.png`)});
  await page.setViewportSize({width:390,height:900}); await page.evaluate(()=>store.getState().setTheme('dark'));
  await panel.getByRole('button',{name:'查看请求明细'}).click();
  await panel.locator('.request-group > summary').click(); await panel.locator('.request-item > summary').click();
  assert.match(await panel.innerText(),/缓存读取/); assert.match(await panel.innerText(),/0.32s/); assert.match(await panel.innerText(),/实际缓存命中以端点用量为准/);
  await page.keyboard.press('Escape'); await panel.waitFor({state:'hidden'}); assert.equal(await page.locator('#context-chip').evaluate(el=>el===document.activeElement),true);
  const failed={...report,id:'failed',purpose:'subagent',status:'failed',usage:{inputTokens:100,outputTokens:0,exact:false},cost:{total:null},startedAt:101};
  await send('model.request',{report:failed});
  await send('run.usage',{modelRequests:2,inputTokens:61300,outputTokens:500,contextTokens:61200,contextLimit:300000,exact:false,details:{...totals,requests:2}});
  await page.evaluate(()=>window.failContext=true);
  await page.locator('#context-chip').click();
  await panel.getByRole('alert').filter({hasText:'测试上下文离线'}).waitFor();
  assert.match(await panel.innerText(),/费用合计不完整/);
  assert.match((await panel.innerText()).replaceAll(',', ''), /已观测输入 61200 tokens，命中 48960，未命中 12240/);
  await page.evaluate(()=>window.failContext=false);
  await panel.getByRole('button',{name:'重试',exact:true}).click();
  await panel.getByRole('alert').waitFor({state:'hidden'});
  assert.equal(await panel.getByRole('heading').evaluate(el=>el===document.activeElement),true);
  assert.equal(await panel.locator('.request-overview dd').first().innerText(),'—','缺失缓存不是 0%');
  await page.keyboard.press('Escape');
  // 手动压缩不污染上一任务的用量卡片；压缩后清除失效的请求组成。
  const oldStats=await page.evaluate(()=>store.getState().thread.rows.find(row=>row.type==='turn').stats);
  const beforeCompact=await page.evaluate(()=>store.getState().runUsage);
  await send('model.request',{report:{...report,id:'compact',purpose:'compaction'}},'compact_x');
  await send('run.usage',{modelRequests:1,inputTokens:100,outputTokens:10,contextTokens:100,contextLimit:1,exact:true,details:totals},'compact_x');
  assert.deepEqual(await page.evaluate(()=>store.getState().thread.rows.find(row=>row.type==='turn').stats),oldStats);
  assert.deepEqual(await page.evaluate(()=>store.getState().runUsage),beforeCompact);
  assert.equal(await page.evaluate(()=>store.getState().requestReports.at(-1)?.purpose),'manual-compaction');
  await send('context.compacted',{coveredMessages:4,charactersBefore:2000,charactersAfter:500,summary:'summary'},'compact_x');
  assert.equal(await page.evaluate(()=>store.getState().latestContextReport),null);
  // 同样的持久化事件按历史模式回放，零命中可显示，旧事件仍然未知。
  await page.evaluate(()=>reset());
  await send('run.started',{input:'历史回放'},'run-old',false);
  await send('model.request',{report:{...report,usage:{...report.usage,cachedInputTokens:0}}},'run-old',false);
  await send('run.usage',{modelRequests:1,inputTokens:61200,outputTokens:500,contextTokens:61200,contextLimit:300000,exact:true},'run-old',false);
  await page.locator('#context-chip').click(); assert.equal(await panel.locator('.request-overview dd').first().innerText(),'0%');
  assert.equal(await panel.locator('.request-overview dd').nth(2).innerText(),'—');
  await page.keyboard.press('Escape');
  await page.evaluate(()=>{
    window.runtimeValues[runtimeKey()] = {
      supportedCompactionModes:['auto','local','short','prefix'],
      effective:{provider:'glm',compactionMode:'short'},providerOptions:{auto:'自动识别',glm:'智谱 GLM',newProvider:'新厂商'},
      options:{provider:'auto',webSearchMode:'auto',reasoningEffort:'off',pricing:{currency:'USD'}},
      effectiveProtocol:'chat-completions',effectiveReasoningEffort:'low',
      supportedReasoningEfforts:['low','high','max'],rejectedParameters:['thinking.clear_thinking']
    };
    store.getState().setUi({reasoningEffort:'off'});
  });
  await page.locator('#composer-plus-chip').click();
  const effortMenu=page.locator('#effort-menu');
  await effortMenu.getByText(/无法关闭/).waitFor();
  assert.deepEqual(await effortMenu.getByRole('menuitemradio').allTextContents(), ['跟随设置','低','高','最高']);
  await effortMenu.getByText('跟随设置',{exact:true}).click();
  assert.equal(await page.evaluate(()=>store.getState().ui.reasoningEffort),'');
  await page.evaluate(()=>{window.runtimeValues[runtimeKey()].endpoint='https://stale.test/v1';});
  await page.locator('#composer-plus-chip').click();
  await effortMenu.getByText(/无法确认当前模型档位/).waitFor();
  assert.deepEqual(await effortMenu.getByRole('menuitemradio').allTextContents(),['跟随设置'],'旧端点返回的档位不可沿用');
  await page.locator('#composer-plus-chip').click();
  await page.evaluate(()=>{delete window.runtimeValues[runtimeKey()].endpoint;renderSettings();});
  const runtime=page.locator('.request-runtime-settings');
  await runtime.getByText(/智谱 GLM.*Chat Completions.*推理低/).waitFor();
  await runtime.getByText(/thinking\.clear_thinking/).waitFor();
  const provider=runtime.getByLabel('模型供应商');
  assert.equal(await provider.locator('option[value="newProvider"]').textContent(),'新厂商');
  const effort=runtime.getByLabel('推理力度');
  assert.deepEqual(await effort.locator('option:enabled').evaluateAll(list=>list.map(el=>el.value)),['','low','high','max']);
  assert.equal(await effort.inputValue(),'off','保留旧设置直到用户主动调整');
  await runtime.getByLabel('协议与网页搜索').selectOption('chat-completions');
  await provider.selectOption('glm');
  await runtime.getByRole('button',{name:'恢复自动'}).click();
  assert.equal(await provider.inputValue(),'auto');assert.equal(await effort.inputValue(),'');
  assert.equal(await runtime.getByLabel('协议与网页搜索').inputValue(),'auto');
  await runtime.getByText('缓存、兼容与压缩',{exact:true}).click();
  await runtime.getByLabel('上下文压缩').selectOption('local');
  await runtime.getByText(/本地压缩保留任务要求/).waitFor();
  const pricing=runtime.getByText('等待时限与计价',{exact:true});
  await pricing.click();
  const input=page.getByLabel('普通输入每百万 token 单价'); await input.waitFor(); await input.fill('1.5');
  await page.getByLabel('缓存读取每百万 token 单价').fill('0');
  const totalLimit=page.getByLabel('单次请求总时限（秒）'),idleLimit=page.getByLabel('无数据等待时限（秒）');
  await totalLimit.fill('1200');await idleLimit.fill('0');
  const save=page.getByRole('button',{name:'保存请求设置'});
  await save.click();
  await page.getByText('已保存，仅对该端点与模型的后续请求生效。').waitFor();
  assert.equal(await page.evaluate(()=>saved.options.pricing.input),1.5); assert.equal(await page.evaluate(()=>saved.options.pricing.cachedInput),0);
  assert.equal(await page.evaluate(()=>saved.options.pricing.output),null);
  assert.equal(await page.evaluate(()=>saved.options.compactionMode),'local');
  assert.equal(await runtime.getByLabel('上下文压缩').inputValue(),'local');
  assert.equal(await page.evaluate(()=>saved.options.timeoutSeconds),1200);assert.equal(await page.evaluate(()=>saved.options.idleTimeoutSeconds),0);
  await page.getByText('已保存的有效时限：总计 1200 秒，无数据 1200 秒。',{exact:false}).waitFor();
  for (const width of [1440,768,390]) {
    await page.setViewportSize({width,height:900});
    const settings=page.locator('.request-runtime-settings');
    assert.equal(await settings.evaluate(el=>el.scrollWidth<=el.clientWidth+1),true,`${name} ${width}: request settings do not overflow`);
    await page.screenshot({path:join(temp,`${name}-settings-${width}.png`),fullPage:true});
  }
  await page.evaluate(()=>{runtimeTarget.model='another-model';renderSettings();});
  assert.equal(await runtime.getByLabel('思考模式').inputValue(),'auto','旧版仍提供思考模式');
  assert.equal(await provider.locator('option[value="glm"]').count(),0);
  assert.equal(await runtime.getByLabel('上下文压缩').locator('option[value="local"]').count(),0);
  assert.equal(await runtime.getByLabel('协议与网页搜索').locator('option[value="chat-completions"]').count(),0);
  await runtime.getByLabel('思考模式').selectOption('adaptive');
  await effort.selectOption('high');
  assert.equal(await runtime.getByLabel('思考模式').inputValue(),'adaptive','旧版单独调整力度不能重置思考模式');
  await pricing.click();
  await totalLimit.waitFor();assert.equal(await totalLimit.inputValue(),'');assert.equal(await idleLimit.inputValue(),'');
  await page.evaluate(()=>{runtimeTarget.model='test-model';runtimeTarget.endpoint='https://another.test/v1';renderSettings();});
  await pricing.click();
  await totalLimit.waitFor();assert.equal(await totalLimit.inputValue(),'');
  await page.evaluate(()=>{runtimeTarget.endpoint='https://example.test/v1';renderSettings();});
  await pricing.click();
  await totalLimit.waitFor();assert.equal(await totalLimit.inputValue(),'1200');assert.equal(await idleLimit.inputValue(),'0');
  assert.equal(await runtime.getByLabel('上下文压缩').inputValue(),'local');
  await runtime.getByRole('button',{name:'恢复自动'}).click();
  assert.equal(await runtime.getByLabel('上下文压缩').inputValue(),'auto');
  await page.evaluate(()=>window.saved=null);await totalLimit.fill('1.5');await pricing.click();await save.click();
  await totalLimit.waitFor();
  assert.equal(await page.evaluate(()=>window.saved),null,'无效整数被表单拒绝');
  await totalLimit.fill('');await idleLimit.fill('');await save.click();
  await page.getByText('已保存的有效时限：总计 900 秒，无数据 600 秒。',{exact:false}).waitFor();
  assert.equal(await page.evaluate(()=>saved.options.timeoutSeconds),null);assert.equal(await page.evaluate(()=>saved.options.idleTimeoutSeconds),null);
  await page.evaluate(()=>window.failSave=true); await save.click(); await page.getByRole('alert').waitFor();
  assert.match(await page.getByRole('alert').innerText(),/测试保存失败/); assert.equal(await input.inputValue(),'1.5');
  await page.evaluate(()=>{
    window.failSave=false;
    window.capabilityReport={state:'checking',message:'后台正在验证',expiresAt:Date.now()+60000};
    renderSettings();
  });
  await page.getByText('正在自动验证，无需手动配置。',{exact:false}).waitFor();
  await pricing.click();
  await input.fill('7.25');
  await totalLimit.fill('800');
  await page.evaluate(()=>{window.capabilityReport={state:'verified',message:'已自动验证服务端搜索',probeRequests:1,expiresAt:Date.now()+3600000};});
  await page.getByText('已自动验证服务端搜索',{exact:false}).waitFor();
  assert.equal(await input.inputValue(),'7.25','后台能力刷新不能覆盖未保存的报价');
  assert.equal(await totalLimit.inputValue(),'800','后台能力刷新不能覆盖未保存的等待时限');
  await page.evaluate(()=>{
    window.capabilityReport=null;
    window.runtimeValues[runtimeKey()] = {
      effective:{provider:'anthropic'},effectiveProtocol:'anthropic-messages',effectiveReasoningEffort:'auto',
      options:{provider:'auto',reasoningEffort:'auto',pricing:{currency:'USD'}},supportedReasoningEfforts:[],rejectedParameters:['thinking']
    };
    renderSettings();
  });
  await runtime.getByText(/不支持指定推理力度.*thinking/).waitFor();
  assert.equal(await effort.inputValue(),'','显式 auto 和空档位均显示自动');
  assert.equal(await effort.isDisabled(),true);
  assert.equal(await runtime.getByLabel('思考模式').count(),0,'不提供已被端点拒绝的思考开关');
  await page.evaluate(()=>{
    Object.assign(window.runtimeValues[runtimeKey()],{effectiveProtocol:'gemini-generate-content',effective:{provider:'gemini'},rejectedParameters:[]});
    renderSettings();
  });
  await runtime.getByText(/Gemini GenerateContent/).first().waitFor();
  assert.equal(await effort.count(),0,'Gemini 不展示无效的力度');
  const thinking=runtime.getByLabel('思考模式');
  await thinking.selectOption('enabled');
  await page.evaluate(()=>{
    Object.assign(window.runtimeValues[runtimeKey()],{effectiveProtocol:'anthropic-messages',effective:{provider:'anthropic'},supportedReasoningEfforts:['off','low','medium','high','max']});
    renderSettings();
  });
  await effort.selectOption('high');
  assert.equal(await thinking.inputValue(),'adaptive');
  await thinking.selectOption('enabled');
  assert.equal(await effort.inputValue(),'','固定预算与自适应力度不能同时选中');
  await effort.selectOption('off');
  assert.equal(await thinking.inputValue(),'off');
  await effort.selectOption('');
  assert.equal(await thinking.inputValue(),'auto');
  await page.evaluate(()=>{api.modelRuntime=async()=>({});renderSettings();});
  await page.getByText('端点未提供完整的缓存与计价配置，请刷新或升级服务端。').waitFor();
  assert.equal(await page.getByRole('button',{name:'重试',exact:true}).count(),1);
  await page.evaluate(details=>{
    api.usage=async()=>({totalRequests:3,totalInputTokens:200000,totalOutputTokens:600,daily:[],details,
      sessions:[{sessionId:'recent',title:'部分请求有记录',requests:3,inputTokens:200000,outputTokens:600,details},
        {sessionId:'legacy',title:'历史会话',requests:1,inputTokens:10,outputTokens:5}]});
    renderUsage();
  },{...totals,requests:3});
  const sessions=page.locator('#usage-sessions');
  await sessions.getByText('缓存命中 80% · 覆盖 1/3').waitFor();
  assert.doesNotMatch(await sessions.locator('li').last().innerText(),/命中/);
  assert.match(await page.locator('.settings-usage').innerText(),/未命中 12,?240/);
  assert.equal(await sessions.evaluate(el=>el.scrollWidth<=el.clientWidth+1),true);
  await page.screenshot({path:join(temp,`${name}-sessions.png`),fullPage:true});
  assert.deepEqual(errors,[]); console.log(`${name}: PASS SSE / 去重 / 9 类构成 / 估价 / 命中覆盖 / 历史回放 / 压缩隔离 / 设置 / 键盘 / 3 个视口`);
}
try{
  url=`http://127.0.0.1:${server.httpServer.address().port}/${entry}`;
browser=await chromium.launch(browserOptions({headless:true})); await run(await browser.newPage(),'chromium'); await browser.close(); browser=null;
  const main=join(temp,'main.cjs'); await writeFile(main,`const {app,BrowserWindow}=require('electron');app.whenReady().then(()=>{new BrowserWindow({webPreferences:{contextIsolation:true,nodeIntegration:false}}).loadURL(${JSON.stringify(url)});});`);
  const env={...process.env}; delete env.ELECTRON_RUN_AS_NODE;
  electron=await _electron.launch({executablePath:electronBinary(),args:[main],env}); await run(await electron.firstWindow(),'electron');
  if(process.env.PILOT_UI_INSPECTOR) await new Promise((resolve,reject)=>{
    // 这是独立弹层组件夹具，无页面标题；不为检查器向产品内添加多余的 h1。
    const processChild=spawn(process.execPath,[process.env.PILOT_UI_INSPECTOR,url+'?inspect','--app','--allow','no-title','--out',join(temp,'inspection')],{stdio:'inherit'});
    processChild.on('error',reject);processChild.on('exit',code=>code===0?resolve():reject(Error('UI inspection exit '+code)));
  });
  console.log(`Screenshots: ${temp}`);
}finally{await browser?.close();await electron?.close();await new Promise(resolve=>server.httpServer.close(resolve));}
