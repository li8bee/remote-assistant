import { chromium } from 'playwright';
import assert from 'node:assert/strict';
import { createApp } from './apps/server/dist/app.js';
import { readConfig } from './apps/server/dist/config.js';
const origin='http://127.0.0.1:3000';
const config=readConfig({NODE_ENV:'test',APP_ORIGIN:origin,HOST:'127.0.0.1',PORT:'3000',
  ADMIN_PASSWORD:'e2e-admin-password',CLIENT_ACCESS_CODE:'e2e-client-code',
  LIVEKIT_API_KEY:'devkey',LIVEKIT_API_SECRET:'local-development-secret-do-not-use-in-prod',
  LIVEKIT_INTERNAL_URL:'http://127.0.0.1:7880',LIVEKIT_PUBLIC_URL:'ws://127.0.0.1:7880'});
const app=await createApp(config);
let browser;
try {
  await app.listen(3000,'127.0.0.1');
  browser=await chromium.launch({headless:true,args:['--disable-gpu','--single-process','--no-zygote',
      '--disable-features=WebRtcHideLocalIpsWithMdns','--allow-loopback-in-peer-connection']});
  const page=await browser.newPage();
  page.setDefaultTimeout(22000);
  await page.goto(origin+'/admin');
  await page.getByLabel('Пароль администратора').fill(config.adminPassword);
  await page.getByRole('button',{name:'Войти',exact:true}).click();
  await page.getByText('Пока нет подключений').waitFor();
  await page.route('**/test-sdk.js',route=>route.fulfill({path:'node_modules/livekit-client/dist/livekit-client.umd.js',contentType:'application/javascript'}));
  await page.addScriptTag({url:origin+'/test-sdk.js'});
  await page.evaluate(async code=>{
    const sdk=window.LivekitClient;
    const res=await fetch('/api/sessions',{method:'POST',headers:{'Content-Type':'application/json','X-Screen-Request':'1'},
      body:JSON.stringify({name:'Test',accessCode:code,mode:'control',controlFeedback:1})});
    if(res.status!==201) throw new Error('test session failed');
    const info=await res.json();
    const room=window.testRoom=new sdk.Room({adaptiveStream:false});
    window.commands=[];
    let probes=0;
    room.on(sdk.RoomEvent.DataReceived,async(data,peer,kind,topic)=>{
      if (peer?.identity !== info.controllerIdentity) return;
      if (topic==='phone-control-ready.v1' && data.length===1 && data[0]===1) {
        if (++probes===1) return; // Force one retry even if the first sender is already known.
        await room.localParticipant.publishData(data,{reliable:true,topic,destinationIdentities:[info.controllerIdentity]});
        return;
      }
      if (topic!=='phone-control.v1')return;
      const cmd=JSON.parse(new TextDecoder().decode(data));
      window.commands.push(cmd.type);
      const result=cmd.type==='swipe'?'FRAME_MISMATCH':'COMPLETED';
      await room.localParticipant.publishData(new TextEncoder().encode(JSON.stringify({v:1,seq:cmd.seq,result})),
        {reliable:true,topic:'phone-control-result.v1',destinationIdentities:[info.controllerIdentity]});
    });
    await room.connect(info.url,info.token,{autoSubscribe:false});
    const canvas=document.createElement('canvas');
    canvas.width=180;canvas.height=400;
    const ctx=canvas.getContext('2d');
    window.testTimer=setInterval(()=>{ctx.fillStyle='#175cd3';ctx.fillRect(0,0,180,400);ctx.fillStyle='white';ctx.fillText(String(Date.now()),10,200)},300);
    await room.localParticipant.publishTrack(canvas.captureStream(3).getVideoTracks()[0],{source:sdk.Track.Source.ScreenShare,simulcast:false});
  },config.clientAccessCode);
  page.once('dialog',d=>d.accept());
  await page.getByRole('button',{name:'Управлять',exact:true}).click();
  await page.getByText('Телефон поддерживает подтверждения').waitFor();
  const video=page.locator('video');
  await page.waitForFunction(()=>document.querySelector('video')?.videoWidth>0);
  await video.click();
  await page.getByText('Команда выполнена',{exact:true}).waitFor();
  const b=await video.boundingBox();
  await page.mouse.move(b.x+b.width/2,b.y+b.height*0.75);await page.mouse.down();
  await page.mouse.move(b.x+b.width/2,b.y+b.height*0.25,{steps:5});await page.mouse.up();
  await page.getByText('Пропорции кадра не совпадают с экраном телефона').waitFor();
  await page.getByRole('button',{name:'Домой',exact:true}).click();
  await page.getByText('Команда выполнена',{exact:true}).waitFor();
  assert.deepEqual(await page.evaluate(()=>window.commands),['tap','swipe','home']);
  page.once('dialog',d=>d.accept());
  await page.getByRole('button',{name:'Завершить',exact:true}).click();
  await page.getByText('Пока нет подключений').waitFor();
  console.log('PASS: portrait video, tap, swipe, home, success and refusal, room cleanup');
} finally { await browser?.close(); await app.close(); }
