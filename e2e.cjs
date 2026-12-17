const { _electron } = require('/opt/node-tools/node_modules/playwright');
(async () => {
  const app = await _electron.launch({ executablePath: '/home/user/riyadesk/desktop/node_modules/electron/dist/electron', args: ['--no-sandbox','--disable-gpu','/home/user/riyadesk/desktop'] });
  const p = await app.firstWindow();
  const errs=[]; p.on('pageerror', e => errs.push(e.message)); p.on('console', m => m.type()==='error' && errs.push(m.text()));
  const go = async v => { await p.evaluate(v=>location.hash=v, v); await p.waitForTimeout(250); };
  for (const [w,h,name] of [[1280,800,'desk'],[390,844,'phone']]) {
    await app.evaluate(({BrowserWindow},[w,h]) => BrowserWindow.getAllWindows()[0].setContentSize(w,h), [w,h]);
    await go('test');
    await p.click('#callbtn');
    for (const t of ["do cold coffee aur ek samosa chahiye","15th floor pe bhej do","basement mein bhej do","naam Rahul"]) { await p.fill('#sayin', t); await p.click('#saybtn'); await p.waitForTimeout(300); }
    await p.screenshot({ path: `/home/user/riyadesk/shot-${name}-test.png` });
    await go('today'); await p.screenshot({ path: `/home/user/riyadesk/shot-${name}-today.png` });
    await p.click('[data-act=accept]');
    await go('menu'); await p.screenshot({ path: `/home/user/riyadesk/shot-${name}-menu.png` });
    for (const v of ['orders','callbacks','agent','calls','settings']) await go(v);
    await p.screenshot({ path: `/home/user/riyadesk/shot-${name}-settings.png` });
  }
  console.log('errors:', errs);
  console.log(await p.evaluate(()=>{const s=JSON.parse(localStorage.getItem('riyadesk.v1'));return s.orders.map(o=>o.number+' '+o.status+' '+o.floor+' '+o.total).join(' | ')}));
  await app.close();
})().catch(e=>{console.error(e);process.exit(1)});
