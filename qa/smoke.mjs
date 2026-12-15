// Build-only. Confine all requests and synthetic orders to the throwaway preview.
import {chromium} from 'playwright-core';
import chromiumBin from '@sparticuz/chromium';
import assert from 'node:assert/strict';
import {setTimeout as delay} from 'node:timers/promises';

const origin = 'http://127.0.0.1:8080';
const browser = await chromium.launch({
  executablePath: await chromiumBin.executablePath(),
  args: chromiumBin.args.filter(a=>a!=='--disable-web-security'),
  headless: true
});
const page = await browser.newPage({viewport:{width:1440,height:960}});
page.setDefaultTimeout(12000);
const errors = [];
page.on('pageerror', e => { errors.push(e.message); console.error(e); });
page.on('console', m => { if(m.type()==='error') {errors.push(m.text());console.error(m.text());} });
await page.route('**/*', route => {
  const {origin:host, pathname} = new URL(route.request().url());
  return host === origin && !pathname.startsWith('/api/orders') ? route.continue() : route.abort();
});
try {
  for (let i=0; i<60; i++) {
    try {
      const response = await fetch(origin+'/demo/state?symbol=RELIANCE',{signal:AbortSignal.timeout(2000)});
      if(response.ok && (await response.json()).online) break;
    } catch { /* Wait for local server startup. */ }
    await delay(250);
  }
  const response=await page.goto(origin+'/monitor/');
  assert.equal(response.status(),200);
  await page.locator('#phases .row').nth(6).waitFor();
  assert.equal(await page.locator('#phases .row').count(),7);
  assert.equal(await page.locator('#signal').textContent(),'Live monitor');
  for (const section of ['agents','builds','tests','deployments']) {
    assert.ok(await page.locator('#'+section+' .row').count()>0, section+' is empty');
  }
  await page.locator('a.launch').click();
  await page.locator('hft-desk').waitFor();
  const demo = page.getByTestId('demo');
  await demo.click();
  const [placed] = await Promise.all([
    page.waitForResponse(r=>new URL(r.url()).pathname==='/demo/orders' && r.request().method()==='POST'),
    page.getByTestId('submit').click()
  ]);
  assert.equal(placed.status(),202);
  const command = placed.request().postDataJSON();
  const snapshot=await fetch(origin+'/demo/state?symbol='+encodeURIComponent(command.symbol));
  const state=await snapshot.json();
  assert.ok(state.demo);
  const event=state.history.find(e=>e.command.id===command.id);
  assert.ok(event,'Expected accepted order in shared paper history');
  assert.notEqual(event.result.status,'REJECTED');
  assert.deepEqual(event.steps.map(s=>s.stage),['gateway','risk','sequencer','matching','oms','telemetry']);
  assert.ok(event.steps.every(s=>s.durationNs>=0 && s.elapsedNs>=s.durationNs));
  await page.locator('[data-testid="stage"].good').nth(5).waitFor();
  assert.deepEqual(errors,[]);
  console.log('Browser smoke PASS: live project status, Angular demo, paper order, six measured stages.');
} catch (e) {
  console.error('Last screen:',await page.locator('body').innerText().catch(()=>'(unavailable)'));
  throw e;
} finally {
  await browser.close();
}
