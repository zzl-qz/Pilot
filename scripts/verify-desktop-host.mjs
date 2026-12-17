#!/usr/bin/env node
// 在实际宿主上执行，Gitee/GitHub runner 和本地使用同一入口。只使用隔离数据，不调用模型。
import assert from 'node:assert/strict';
import {spawn} from 'node:child_process';
import {mkdir,writeFile} from 'node:fs/promises';
import {resolve,join} from 'node:path';
import {fileURLToPath} from 'node:url';
import {release} from 'node:os';
import {redactPairingCodes as redact} from './smoke-env.mjs';
const root=fileURLToPath(new URL('..',import.meta.url));
const output=resolve(process.env.PILOT_DESKTOP_REPORT_DIR||join(root,'pilot-desktop-tauri/out/host-report',`${process.platform}-${process.arch}`));
await mkdir(output,{recursive:true});
const report={platform:process.platform,arch:process.arch,osRelease:release(),environment:process.env.CI?'CI runner':'local process',startedAt:new Date().toISOString(),stages:[],success:false};
let active;
for(const signal of ['SIGTERM','SIGINT'])process.once(signal,()=>{active?.kill(signal);process.exitCode=1;});
async function stage(name,action){
  const started=Date.now();const item={name,success:false};report.stages.push(item);
  try{await action();item.success=true;}catch(error){item.error=redact(error.message);throw error;}
  finally{item.seconds=(Date.now()-started)/1000;await writeFile(join(output,'host.json'),JSON.stringify(report,null,2));}
}
async function run(name,args,bin=process.execPath){
  await stage(name,async()=>{
    let logs='';
    const code=await new Promise((resolveCode,reject)=>{
      active=spawn(bin,args,{cwd:root,env:{...process.env,PILOT_DESKTOP_REPORT_DIR:output},stdio:['ignore','pipe','pipe'],windowsHide:true});
      const timer=setTimeout(()=>active?.kill('SIGTERM'),6*60_000);
      const capture=chunk=>{const value=redact(String(chunk));logs=(logs+value).slice(-2*1024*1024);process.stdout.write(value);};
      active.stdout.on('data',capture);active.stderr.on('data',capture);
      active.once('error',error=>{clearTimeout(timer);reject(error);});
      active.once('close',value=>{clearTimeout(timer);resolveCode(value);});
    });
    active=null;await writeFile(join(output,name+'.log'),logs);
    assert.equal(code,0,`${name} 失败，查看宿主报告`);
  });
}
try{
  await run('tauri-units',['test','--manifest-path','pilot-desktop-tauri/src-tauri/Cargo.toml'],'cargo');
  await run('tauri-clippy',['clippy','--manifest-path','pilot-desktop-tauri/src-tauri/Cargo.toml','--all-targets','--','-D','warnings'],'cargo');
  await run('native-bridge',['pilot-mobile/scripts/direct-qr-smoke.mjs','--direct']);
  await run('component-repair',['pilot-mobile/scripts/environment-smoke.mjs']);
  await run('bridge-recovery',['pilot-mobile/scripts/backend-smoke.mjs','--direct','--recovery']);
  report.success=true;
  console.log(`宿主验证通过：${process.platform}/${process.arch}；环境 ${report.environment}`);
}catch(error){console.error(redact(error.message));process.exitCode=1;}
finally{
  report.finishedAt=new Date().toISOString();
  await writeFile(join(output,'host.json'),JSON.stringify(report,null,2));
  console.log('报告：'+output);
}
