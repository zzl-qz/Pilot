import { browserOptions, artifactDirectory } from './browser-options.mjs';
// Linux 的截图需映射到虚拟显示；隐藏/恢复行为另由真实 SSE 生命周期测试覆盖。
import { once } from 'node:events';
import { electronBinary } from '../../../pilot-desktop/brand-host.mjs';
import { createServer } from 'vite';
import { chromium, _electron } from 'playwright-core';
import assert from 'node:assert/strict';
import { mkdtemp, writeFile } from 'node:fs/promises';
import { join } from 'node:path';
import { fileURLToPath, pathToFileURL } from 'node:url';
const root = fileURLToPath(new URL('..', import.meta.url));
const temp = await mkdtemp(join(artifactDirectory(), 'pilot-composer-'));
const server = await createServer({ root, publicDir: '../src/main/resources/static', server: { host: '127.0.0.1', port: 0, hmr: false, proxy: {} }, plugins: [{ name: 'composer-fixture', configureServer(server) {
  server.middlewares.use('/__composer', async (_req, res) => {
    res.setHeader('Content-Type', 'text/html');
    res.end(await server.transformIndexHtml('/__composer', `<html><head><link rel="icon" href="data:,"></head><body><div id="root"></div><script type="module">
      import React from 'react';
      import {createRoot} from 'react-dom/client';
      import {Composer} from '/src/components/Composer.jsx';
      import {UiProvider} from '/src/components/UiProvider.js';
      import {useStore} from '/src/store.js';
      import {api} from '/src/api.js'; import {installSubmissionFixture} from '/scripts/submission-fixture.mjs';
      import '/src/styles.css';
      document.documentElement.dataset.theme='dark'; window.store=useStore; window.api=api; window.sent=[];
      for(const name of Object.keys(api)) if(typeof api[name]==='function') api[name]=async()=>({});
      const attachmentLimits={maxFiles:64,maxFileBytes:2097152,maxTotalBytes:26214400,maxRequestBytes:37000000};
      api.settings=async()=>({attachmentLimits});
      installSubmissionFixture(api);
api.sendMessage=async (id, body)=>{window.sent.push({id, body}); if(window.failSend) throw Error('test failure');return {sessionId:id,runId:'r'};};
      window.notices=[];const notice=useStore.getState().showNotice;useStore.setState({sessionId:'test-a',settingsData:{attachmentLimits},showNotice:m=>{notices.push(m);notice(m);}});
      useStore.getState().setUi({themeMode:'dark'});
      createRoot(document.getElementById('root')).render(React.createElement(UiProvider, null, React.createElement(Composer)));
    </script></body></html>`));
  });
} }] });
let browser, electron;
async function checkToolbarLayout(page, name) {
  const saved = await page.evaluate(() => {
    const { settingsData, contextStatus, runUsage, running, runId } = store.getState();
    const draftText = store.getState().composerApi?.getText?.() || '';
    return { settingsData, contextStatus, runUsage, running, runId, draftText };
  });
  const sizing = await page.addStyleTag({ content: '.composer-wrap { padding: 0 !important; zoom: var(--test-composer-zoom); } .composer { width: var(--test-composer-width); max-width: 100%; }' });
  try {
    for (const viewport of [1440, 768, 390]) {
      await page.setViewportSize({ width: viewport, height: 900 });
      for (const width of [280, 320, 480, 760].filter(width => width <= viewport)) {
        for (const { longName, zoom, running } of [
          { longName: false, zoom: 1, running: false },
          { longName: true, zoom: 1, running: false },
          { longName: true, zoom: 1.5, running: false },
          { longName: true, zoom: 1, running: true }
        ]) {
          await page.evaluate(({ width, longName, zoom, running }) => {
            document.documentElement.style.setProperty('--test-composer-width', `${width}px`);
            document.documentElement.style.setProperty('--test-composer-zoom', zoom);
            store.setState({
              running,
              runId: running ? 'run-layout' : null,
              settingsData: { ...store.getState().settingsData, model: longName ? 'provider/very-long-model-name-for-narrow-chat-panels-2026' : 'gpt-5.6-sol' },
              contextStatus: { usedTokens: 100000, limitTokens: 100000 },
              runUsage: { details: {
                observedCacheRequests: 1, observedCacheInputTokens: 100000, cacheReadTokens: 99900,
                ...(running ? { pricedRequests: 1, costs: { USD: 0.042 } } : {})
              } }
            });
            store.getState().composerApi?.setText(running ? '运行中补充下一步' : '');
          }, { width, longName, zoom, running });
          await page.evaluate(() => new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve))));
          const problems = await page.locator('.composer-bar').evaluate(bar => {
            const bounds = bar.getBoundingClientRect();
            const controls = [...bar.querySelectorAll('button, #session-cost-indicator')].map(el => ({ id: el.id || el.className, rect: el.getBoundingClientRect() }));
            const issues = controls.filter(({ rect }) => rect.left < bounds.left - 1 || rect.right > bounds.right + 1 || rect.bottom > bounds.bottom + 1).map(({ id }) => `溢出: ${id}`);
            controls.forEach((a, i) => controls.slice(i + 1).forEach(b => {
              if (Math.min(a.rect.right, b.rect.right) - Math.max(a.rect.left, b.rect.left) > 1 && Math.min(a.rect.bottom, b.rect.bottom) - Math.max(a.rect.top, b.rect.top) > 1) issues.push(`重叠: ${a.id}/${b.id}`);
            }));
            const percent = bar.querySelector('#context-chip .composer-context-pct');
            const rect = percent?.getBoundingClientRect();
            const clip = percent?.parentElement?.getBoundingClientRect();
            if (!rect || !clip || rect.width < 1 || rect.left < clip.left - 1 || rect.right > clip.right + 1) {
              issues.push('上下文百分比文字被裁掉');
            }
            return issues;
          });
          assert.deepEqual(problems, [], `${name}: viewport=${viewport}, composer=${width}, longName=${longName}, zoom=${zoom}, running=${running}`);
          if (running) assert.equal(await page.locator('#session-cost-indicator').innerText(), 'USD 0.042');
          if (running && width === 760) {
            const sendText = await page.locator('#send').innerText();
            assert.match(sendText, /加入下一步/);
            assert.equal(await page.locator('#stop-run').count(), 1);
            assert.equal(await page.locator('#context-chip').count(), 1);
          }
          if (!running && viewport === 1440 && width === 320 && longName) await page.locator('.composer').screenshot({ path: join(temp, `${name}-narrow-toolbar-${zoom}.png`) });
        }
      }
    }
  } finally {
    await sizing.evaluate(el => el.remove());
    await page.evaluate(saved => {
      store.setState({ settingsData: saved.settingsData, contextStatus: saved.contextStatus, runUsage: saved.runUsage, running: saved.running, runId: saved.runId });
      store.getState().composerApi?.setText(saved.draftText);
      document.documentElement.style.removeProperty('--test-composer-width');
      document.documentElement.style.removeProperty('--test-composer-zoom');
    }, saved);
  }
  console.log(`${name}: PASS toolbar bounds and non-overlap (desktop narrow pane/tablet/mobile/long model/cache usage/running queue/150% CSS zoom)`);
}
async function run(page, name) {
  const errors=[]; page.on('pageerror', e=>{errors.push(e.message); console.error(e.message);});
  page.on('console',m=>{if(m.type()==='error') console.error(m.text());}); await page.goto(url);
  const input=page.locator('#input-flow'); await input.waitFor();
  assert.equal(await page.locator('#mode-chip').count(), 0, '模式不在工具栏提供重复的执行按钮');
  await input.press('Shift+Tab');
  assert.equal(await page.evaluate(() => store.getState().ui.executionMode), 'plan', 'Shift+Tab 仍切换到 plan 模式');
  assert.match(await input.getAttribute('data-placeholder'), /只读分析模式/);
  await input.press('Shift+Tab');
  assert.equal(await page.evaluate(() => store.getState().ui.executionMode), 'act', 'Shift+Tab 可切回执行模式');
  const chips=page.locator('[data-chip="attachment"]');
  async function transfer(kind, fileName, content='hello', type='text/plain') {
    await input.evaluate((el, {kind,fileName,content,type})=>{
      const data=new DataTransfer(); data.items.add(new File([content],fileName,{type}));
      el.dispatchEvent(kind==='paste' ? new ClipboardEvent('paste',{clipboardData:data,bubbles:true,cancelable:true}) : new DragEvent('drop',{dataTransfer:data,bubbles:true,cancelable:true}));
    },{kind,fileName,content,type});
    await page.waitForFunction(()=>document.querySelector('#input-flow').getAttribute('aria-busy')==='false');
  }
  await input.fill('请检查附件');
  const beforeUriPaste = await page.evaluate(() => store.getState().composerApi.getText());
  // URI-only 剪贴板（如部分 Linux 文件管理器）不伪装成附件，也不污染原输入。
  await input.evaluate(el => {
    const data = new DataTransfer(); data.setData('text/uri-list', 'file:///home/demo/local.txt'); data.setData('text/plain', 'file:///home/demo/local.txt');
    el.dispatchEvent(new ClipboardEvent('paste', {clipboardData:data,bubbles:true,cancelable:true}));
  });
  assert.equal(await page.evaluate(() => store.getState().composerApi.getText()), beforeUriPaste); assert.equal(await chips.count(), 0);
  assert.match(await page.evaluate(() => store.getState().ui.notice.text), /未提供文件内容/);
  // 普通 HTTP / 受限 WebView 不一定提供 randomUUID，附件读取仍应完成。
  await page.evaluate(() => Object.defineProperty(crypto, 'randomUUID', { configurable:true, value:undefined }));
  await transfer('paste','paste.txt'); assert.equal(await chips.count(),1);
  assert.equal(await input.innerText().then(t=>t.includes('请检查附件')),true);
  assert.equal(await page.locator('#send').isEnabled(),true);
  await transfer('paste','paste.txt'); assert.equal(await chips.count(),1,'去重');
  await transfer('drop','drop.txt'); assert.equal(await chips.count(),2);
  await page.locator('input[type=file]').setInputFiles({name:'picker.txt',mimeType:'text/plain',buffer:Buffer.from('picker')});
  await page.waitForFunction(()=>document.querySelectorAll('[data-chip="attachment"]').length===3);
  await transfer('paste','empty.txt',''); assert.equal(await chips.count(),3);
  await transfer('paste','large.txt','x'.repeat(2*1024*1024+1)); assert.equal(await chips.count(),3);
  // 拖到窗口空白处（不是输入框）也应加入草稿
  await page.evaluate(() => {
    const data = new DataTransfer();
    data.items.add(new File(['anywhere'], 'anywhere.bin', { type: 'application/octet-stream' }));
    document.body.dispatchEvent(new DragEvent('drop', { dataTransfer: data, bubbles: true, cancelable: true, clientX: 10, clientY: 10 }));
  });
  await page.waitForFunction(() => document.querySelectorAll('[data-chip="attachment"]').length === 4);
  await page.locator('[data-chip="attachment"]').last().locator('.chip-remove').click();
  // 从网页拖入富文本：只接受纯文本，不插入外部 DOM，也不能被当成附件
  const beforeHtmlDrop = await page.evaluate(() => store.getState().composerApi.getText());
  await input.evaluate(el => {
    const data = new DataTransfer();
    data.setData('text/html', '<b>加粗</b>');
    data.setData('text/plain', '加粗');
    el.dispatchEvent(new DragEvent('drop', { dataTransfer: data, bubbles: true, cancelable: true }));
  });
  assert.equal(await page.evaluate(() => store.getState().composerApi.getText()), beforeHtmlDrop + '加粗');
  assert.equal(await chips.count(), 3, '富文本不能变成附件');
  // SVG 是文本/文件，不能当图片附件，否则图片位置数和服务端对不上
  await transfer('paste', 'logo.svg', '<svg/>', 'image/svg+xml');
  assert.equal(await chips.count(), 4);
  assert.equal(await page.locator('[data-chip="attachment"].is-image').count(), 0, 'SVG 不应生成图片芯片');
  await page.locator('[data-chip="attachment"]').last().locator('.chip-remove').click();
  await page.evaluate(()=>store.setState({sessionId:'test-b'})); await page.waitForTimeout(50); assert.equal(await chips.count(),0);
  await page.evaluate(()=>store.setState({sessionId:'test-a'})); await page.waitForTimeout(50); assert.equal(await chips.count(),3,'切换会话保留附件');
  await page.evaluate(()=>window.failSend=true);
  await page.locator('#send').click(); await page.waitForFunction(()=>!document.querySelector('#send').disabled);
  assert.equal(await chips.count(),3,'失败保留附件');
  await page.evaluate(()=>window.failSend=false);
  await page.locator('#send').click(); await page.waitForFunction(()=>document.querySelectorAll('[data-chip="attachment"]').length===0).catch(async e=>{throw Error(e.message+': '+JSON.stringify(await page.evaluate(()=>({sent,notices,epoch:store.getState().sessionEpoch,sessionId:store.getState().sessionId,notice:store.getState().ui.notice,pending:store.getState().pendingInputs,button:document.querySelector('#send').outerHTML,pendingReceipts:Object.keys(localStorage).filter(k=>k.startsWith("pilot.pending-submission:")).length}))));});
  const body=await page.evaluate(()=>sent.at(-1).body); assert.equal(body.attachments.length,3); assert.match(body.attachments[0].dataBase64,/^data:text\/plain;base64,/);
  assert.equal(await page.locator('#send').isDisabled(),true);
  await transfer('paste','only.txt'); await page.locator('#send').click();
  await page.waitForFunction(()=>document.querySelectorAll('[data-chip="attachment"]').length===0);
  assert.equal(await page.evaluate(()=>sent.at(-1).body.attachments[0].name),'only.txt');
  await transfer('paste','screen.png','image','image/png');
  assert.equal(await page.locator('.chip-thumb').count(),1);
  // 缩略图长在输入框内部顶端，与正文同一左内边距，不能悬在框外单独占一行
  const railPlacement = await page.locator('#composer').evaluate((form) => {
    const rail = form.querySelector('.composer-attachments');
    const chip = form.querySelector('[data-chip="attachment"].is-image');
    if (!rail || !chip) return null;
    const formRect = form.getBoundingClientRect();
    const railRect = rail.getBoundingClientRect();
    const chipRect = chip.getBoundingClientRect();
    const flowRect = form.querySelector('#input-flow').getBoundingClientRect();
    return {
      inside: chipRect.top >= formRect.top && chipRect.bottom <= formRect.bottom,
      offsetTop: Math.round(chipRect.top - formRect.top),
      leftDelta: Math.round(chipRect.left - flowRect.left),
      railHeight: Math.round(railRect.height),
      chipHeight: Math.round(chipRect.height)
    };
  });
  assert.ok(railPlacement, '图片芯片必须挂在输入框内部');
  assert.equal(railPlacement.inside,true,'缩略图不能悬在输入框外');
  assert.ok(railPlacement.offsetTop <= 16,`缩略图应贴输入框内顶部，实际距顶 ${railPlacement.offsetTop}px`);
  assert.equal(railPlacement.leftDelta,0,'缩略图左边缘应与正文对齐');
  assert.ok(railPlacement.railHeight <= railPlacement.chipHeight + 4,`附件行不能撑出多余空白：rail=${railPlacement.railHeight} chip=${railPlacement.chipHeight}`);
  // 缩略图叉号必须贴内角且不溢出图片，避免压住缩略图主体或被 rail 裁掉
  const thumbRemove = await page.locator('[data-chip="attachment"].is-image').evaluate(chip => {
    const chipRect = chip.getBoundingClientRect();
    const removeRect = chip.querySelector('.chip-remove').getBoundingClientRect();
    return {
      width: removeRect.width,
      height: removeRect.height,
      gapX: chipRect.right - removeRect.right,
      gapY: removeRect.top - chipRect.top,
      inside: removeRect.right <= chipRect.right && removeRect.top >= chipRect.top
        && removeRect.left >= chipRect.left && removeRect.bottom <= chipRect.bottom
    };
  });
  assert.equal(Math.round(thumbRemove.width),16,'缩略图叉号应为 16px');
  assert.equal(Math.round(thumbRemove.height),16,'缩略图叉号应为 16px');
  assert.ok(thumbRemove.inside,'缩略图叉号不能溢出缩略图');
  assert.ok(thumbRemove.gapX >= 2 && thumbRemove.gapX <= 5 && thumbRemove.gapY >= 2 && thumbRemove.gapY <= 5,
    `缩略图叉号应贴内角 3px，实际右 ${thumbRemove.gapX}px 上 ${thumbRemove.gapY}px`);
  // 缩略图要铺满芯片内框，否则叉号会相对图片偏到外面去
  const thumbFit = await page.locator('[data-chip="attachment"].is-image').evaluate(chip => {
    const chipRect = chip.getBoundingClientRect();
    const thumbRect = chip.querySelector('.chip-thumb').getBoundingClientRect();
    return { dw: chipRect.width - thumbRect.width, dh: chipRect.height - thumbRect.height };
  });
  assert.ok(thumbFit.dw <= 2 && thumbFit.dh <= 2, `缩略图应铺满芯片，实际差 ${thumbFit.dw}x${thumbFit.dh}px`);
  // 悬停时缩略图不能缩放，否则叉号看着像换了位置
  await page.locator('[data-chip="attachment"].is-image').hover();
  await page.waitForTimeout(120);
  const hoverRemove = await page.locator('[data-chip="attachment"].is-image').evaluate(chip => {
    const chipRect = chip.getBoundingClientRect();
    const removeRect = chip.querySelector('.chip-remove').getBoundingClientRect();
    return { gapX: (chipRect.right - removeRect.right).toFixed(2), gapY: (removeRect.top - chipRect.top).toFixed(2) };
  });
  assert.equal(hoverRemove.gapX, thumbRemove.gapX.toFixed(2), '悬停时叉号不应位移');
  assert.equal(hoverRemove.gapY, thumbRemove.gapY.toFixed(2), '悬停时叉号不应位移');
  // 窄视口下同样得贴内角、不溢出
  const restoredViewport = page.viewportSize();
  await page.setViewportSize({ width: 390, height: 844 });
  await page.waitForTimeout(120);
  const narrowRemove = await page.locator('[data-chip="attachment"].is-image').evaluate(chip => {
    const chipRect = chip.getBoundingClientRect();
    const removeRect = chip.querySelector('.chip-remove').getBoundingClientRect();
    return {
      width: Math.round(removeRect.width),
      gapX: chipRect.right - removeRect.right,
      gapY: removeRect.top - chipRect.top,
      inside: removeRect.right <= chipRect.right && removeRect.top >= chipRect.top
        && removeRect.left >= chipRect.left && removeRect.bottom <= chipRect.bottom
    };
  });
  assert.equal(narrowRemove.width, 16, '窄视口下缩略图叉号仍应为 16px');
  assert.ok(narrowRemove.inside && narrowRemove.gapX >= 2 && narrowRemove.gapX <= 5 && narrowRemove.gapY >= 2 && narrowRemove.gapY <= 5,
    `窄视口下叉号应贴内角，实际右 ${narrowRemove.gapX}px 上 ${narrowRemove.gapY}px`);
  if (restoredViewport) await page.setViewportSize(restoredViewport);
  // 缩略图本身就是查看入口：点一下在弹层里看原图，不需要先下载
  const thumbSrc = await page.locator('.chip-thumb').getAttribute('src');
  await page.locator('.chip-thumb').click();
  const lightbox = page.locator('.composer-preview');
  await lightbox.waitFor();
  assert.equal(await lightbox.locator('img').getAttribute('src'), thumbSrc, '预览显示的就是原图');
  assert.equal(await chips.count(),1,'预览不能移除附件');
  await lightbox.getByRole('button',{name:'关闭预览'}).click();
  await lightbox.waitFor({state:'hidden'});
  await page.locator('.chip-remove').click(); assert.equal(await chips.count(),0);
  // 非图片、非文本的任意文件类型也必须能直接粘贴/拖入并生成文件芯片
  await transfer('paste','archive.bin','\u0000\u0001','application/octet-stream');
  assert.equal(await chips.count(),1,'任意二进制类型可粘贴');
  assert.equal(await page.locator('.chip-badge').innerText(),'BIN');
  await page.locator('.chip-remove').click();
  await input.evaluate(el => el.blur());
  await transfer('drop','archive.zip','PK','application/zip');
  assert.equal(await chips.count(),1,'任意二进制类型可拖入');
  assert.equal(await page.evaluate(() => document.activeElement?.id),'input-flow','拖入后焦点回到输入框');
  await page.locator('.chip-remove').click();
  const originalLimits = await page.evaluate(() => store.getState().settingsData.attachmentLimits);
  await page.evaluate(() => store.setState({settingsData:{attachmentLimits:{maxFiles:1,maxFileBytes:3,maxTotalBytes:3,maxRequestBytes:300}}}));
  await transfer('paste','rejected.txt','four'); assert.equal(await chips.count(),0,'下发单文件限制在读取前生效');
  await transfer('drop','accepted.txt','abc'); assert.equal(await chips.count(),1,'精确边界允许添加');
  await transfer('paste','second.txt','a'); assert.equal(await chips.count(),1,'下发数量限制生效');
  const beforeBudgetRejection = await page.evaluate(() => sent.length);
  await page.evaluate(() => store.setState({settingsData:{attachmentLimits:{maxFiles:1,maxFileBytes:2,maxTotalBytes:2,maxRequestBytes:300}}}));
  await page.locator('#send').click();
  await page.waitForFunction(()=>!document.querySelector('#send').disabled);
  assert.equal(await page.evaluate(() => sent.length), beforeBudgetRejection,'预算变小后拒绝发送旧草稿');
  assert.equal(await chips.count(),1,'拒绝发送保留草稿');
  await page.locator('.chip-remove').click();
  await page.evaluate(attachmentLimits => store.setState({settingsData:{attachmentLimits}}), originalLimits);
  await input.fill('中文'); const before=await page.evaluate(()=>sent.length);
  await input.evaluate(el=>el.dispatchEvent(new KeyboardEvent('keydown',{key:'Enter',isComposing:true,bubbles:true,cancelable:true})));
  assert.equal(await page.evaluate(()=>sent.length),before,'输入法不发送');
  await input.press('Shift+Enter'); await input.press('a'); assert.equal(await page.evaluate(()=>sent.length),before);
  // 已接受但响应丢失：原草稿与凭据跨刷新保留，重复点击只提醒，核对只查询。
  await input.fill('断线后只执行一次');
  await page.evaluate(() => {
    api.sendMessage = async (id, body, requestId) => { sent.push({id,body,requestId}); throw TypeError('响应丢失'); };
    api.submissionResult = async () => ({state:'unknown'});
  });
  await page.locator('#send').click();
  await page.waitForFunction(() => !document.querySelector('#send').disabled && document.querySelector('.submission-notice'));
  const accepted = await page.evaluate(() => sent.length);
  await page.locator('#send').click();
  await page.waitForFunction(() => !document.querySelector('#send').disabled);
  assert.equal(await page.evaluate(() => sent.length), accepted, '未知结果不得重复提交');
  assert.match(await input.innerText(), /断线后只执行一次/);
  await page.reload();
  await page.getByRole('button', {name:'查询提交结果', exact:true}).waitFor();
  assert.equal(await page.evaluate(() => sent.length), 0, '重开窗口不能自动重发');
  await page.evaluate(() => { api.submissionResult=async()=>({state:'accepted',response:{sessionId:'test-a',runId:'r'}}); });
  await page.getByRole('button', {name:'查询提交结果', exact:true}).click();
  await page.waitForFunction(() => !document.querySelector('.submission-notice'));
  assert.equal(await page.evaluate(() => sent.length), 0, '核对结果不能执行消息');
  assert.match(await input.innerText(), /断线后只执行一次/, '核对不能擦掉用户草稿');
  // + 工具菜单（含附件、快捷指令、推理力度、定时、通话）必须向上浮出，不能因为缺少定位样式把工具栏撑开
  const barHeightBefore = await page.locator('.composer-bar').evaluate(el => el.getBoundingClientRect().height);
  await page.locator('#composer-plus-chip').click();
  await page.locator('#composer-plus-menu').waitFor();
  await page.locator('#effort-menu').waitFor();
  const plusMenu = await page.locator('#composer-plus-menu').evaluate(el => {
    const style = getComputedStyle(el);
    const rect = el.getBoundingClientRect();
    return { position: style.position, background: style.backgroundColor, width: rect.width, height: rect.height };
  });
  assert.equal(plusMenu.position,'absolute','+ 工具菜单要浮出而不是占用工具栏布局');
  assert.doesNotMatch(plusMenu.background,/rgba\([^)]*,\s*0\)/,'+ 工具菜单需要不透明面板背景');
  assert.ok(plusMenu.width >= 200 && plusMenu.height >= 120,`+ 工具菜单尺寸异常：${plusMenu.width}x${plusMenu.height}`);
  const optionLayout = await page.locator('#composer-plus-menu .composer-permission-option').first().evaluate(el => {
    const text = el.querySelector('.composer-permission-text');
    const title = el.querySelector('.composer-permission-text > strong');
    return { textWidth: text.getBoundingClientRect().width, titleHeight: title.getBoundingClientRect().height, height: el.getBoundingClientRect().height };
  });
  assert.ok(optionLayout.textWidth >= 120, `+ 工具菜单文字区不能被打图标挤成竖排：width=${optionLayout.textWidth}`);
  assert.ok(optionLayout.titleHeight <= 28, `+ 工具菜单标题应保持单行：height=${optionLayout.titleHeight}`);
  assert.ok(optionLayout.height <= 72, `+ 工具菜单单项高度异常：${optionLayout.height}`);
  const barHeightAfter = await page.locator('.composer-bar').evaluate(el => el.getBoundingClientRect().height);
  assert.equal(barHeightAfter,barHeightBefore,'+ 工具菜单不能撑高工具栏');
  await page.locator('#composer-plus-chip').click();
  await page.locator('#composer-plus-menu').waitFor({state:'hidden'});
  await checkToolbarLayout(page, name);
  await page.setViewportSize({width:390,height:844}); await page.screenshot({path:join(temp,`${name}-mobile.png`)});
  await page.setViewportSize({width:1440,height:900}); await page.screenshot({path:join(temp,`${name}-desktop.png`)});
  assert.deepEqual(errors,[]); console.log(`${name}: PASS (paste/drop/picker/limits/dedup/drafts/failure/attachment-only/thumbnail/IME/newline/receipt/reload/no-retry)`);
}
let url;
try {
  const listening = once(server.httpServer, 'listening');
  server.httpServer.listen(0, '127.0.0.1');
  await listening; url=`http://127.0.0.1:${server.httpServer.address().port}/__composer`;
  browser=await chromium.launch(browserOptions({ headless: true })); await run(await browser.newPage(),'chromium'); await browser.close(); browser=null;
  const main=join(temp,'main.cjs');
  await writeFile(main,`const {app,BrowserWindow}=require('electron');app.whenReady().then(()=>{let w=new BrowserWindow({show:process.platform==='linux',webPreferences:{contextIsolation:true,nodeIntegration:false}});w.loadURL(${JSON.stringify(url)});});`);
  const env={...process.env}; delete env.ELECTRON_RUN_AS_NODE;
  electron=await _electron.launch({executablePath:electronBinary(),args:[main],env});
  await run(await electron.firstWindow(),'electron');
  // Electron 将 text/uri-list 映射到三平台原生文件格式；保存并恢复所有原有格式。
  {
    const pasteShortcut = process.platform === 'darwin' ? 'Meta+v' : 'Control+v';
    const file = join(temp, 'native-clipboard.txt'); await writeFile(file, 'native clipboard test');
    await electron.evaluate(async ({clipboard, ClipboardItem}) => {
      globalThis.savedClipboard = await Promise.all((await clipboard.read()).filter(item => item.types.length > 0).map(async item =>
        new ClipboardItem(Object.fromEntries(await Promise.all(item.types.map(async type => [type, await item.getType(type)]))))));
    });
    try {
      await electron.evaluate(async ({clipboard, ClipboardItem}, path) => {
        await clipboard.write([new ClipboardItem({
          'text/uri-list': new Blob([path + '\r\n'], {type:'text/uri-list'})
        })]);
      }, pathToFileURL(file).href);
      const page = await electron.firstWindow();
      await page.locator('#input-flow').focus(); await page.keyboard.press(pasteShortcut);
      await page.waitForFunction(()=>document.querySelector('[data-chip="attachment"]')?.textContent.includes('native-clipboard.txt'));
      console.log(`electron: PASS native ${process.platform} file clipboard + ${pasteShortcut}`);
      browser=await chromium.launch(browserOptions({ headless: false }));
      const web=await browser.newPage(); await web.goto(url); await web.bringToFront();
      await web.evaluate(() => document.addEventListener('paste', event => {
        const data = event.clipboardData;
        window.nativePaste = { files: data.files.length, types: [...data.types], uri: data.getData('text/uri-list'),
          itemFiles: [...data.items].filter(item => item.kind === 'file').map(item => item.getAsFile()?.name).filter(Boolean) };
      }, { once: true, capture: true }));
      await web.locator('#input-flow').focus(); await web.keyboard.press(pasteShortcut);
      await web.waitForFunction(()=>window.nativePaste);
      const received = await web.evaluate(()=>window.nativePaste);
      if (received.files > 0 || received.itemFiles.length > 0) {
        await web.waitForFunction(()=>document.querySelector('[data-chip="attachment"]')?.textContent.includes('native-clipboard.txt'));
        console.log(`chromium: PASS native ${process.platform} file clipboard + ${pasteShortcut}`);
      } else {
        assert(received.types.some(type => ['text/uri-list', 'x-special/gnome-copied-files', 'Files'].includes(type)),
          '文件剪贴板必须提供真实文件或可识别的文件传输标记');
        await web.waitForFunction(()=>window.notices.some(text => text.includes('未提供文件内容'))).catch(async error => {
          throw new Error(error.message + ': ' + JSON.stringify({ received, state: await web.evaluate(() => ({
            notices, input: document.querySelector('#input-flow').innerText, chips: document.querySelectorAll('[data-chip="attachment"]').length
          })) }));
        });
        assert.equal(await web.locator('[data-chip="attachment"]').count(), 0);
        assert.equal(await web.locator('#input-flow').innerText(), '');
        await web.locator('input[type=file]').setInputFiles(file);
        await web.waitForFunction(()=>document.querySelector('[data-chip="attachment"]')?.textContent.includes('native-clipboard.txt'));
        console.log(`chromium: PASS native ${process.platform} URI-only clipboard feedback / file picker fallback; direct file paste unavailable`);
      }
    } finally {
      await electron.evaluate(async ({clipboard}) => {
        if (globalThis.savedClipboard.length) await clipboard.write(globalThis.savedClipboard);
        else clipboard.clear();
      });
    }
  }
  console.log(`Screenshots: ${temp}`);
} finally { await browser?.close(); await electron?.close(); await server.close(); }
