// Browser checks for food that comes back from cancelled reservations: the shop's "Came back"
// list and its choice, the store setting, the late-cancellation warning and "Back in stock" alerts.
// Needs the app on localhost:8080 with fresh dev data.  Usage: node returns.js [screenshot dir]
const { chromium } = require('playwright');
const fs = require('fs');
const path = require('path');
const AXE = fs.readFileSync(require.resolve('axe-core/axe.min.js'), 'utf8');

// The app under test; BASE_URL lets the tests use a copy on another port (see README).
const BASE = process.env.BASE_URL || 'http://localhost:8080/';
const OUT = process.argv[2] || path.join(__dirname, 'screenshots');
fs.mkdirSync(OUT, { recursive: true });
const results = [];
const consoleErrors = [];
let browser;

async function newPage(width, height, permissions = []) {
  const ctx = await browser.newContext({ viewport: { width, height }, deviceScaleFactor: 1, permissions });
  ctx.setDefaultTimeout(15000);
  const page = await ctx.newPage();
  page.on('console', (m) => { if (m.type() === 'error') consoleErrors.push(`[${width}px] ${m.text()}`); });
  page.on('pageerror', (e) => consoleErrors.push(`[${width}px] pageerror: ${e.message}`));
  return page;
}
function record(status, name, detail = '') {
  results.push([status, name]);
  console.log(`${status.padEnd(4)}  ${name}${detail ? '\n      ' + detail : ''}`);
}
async function step(page, name, fn) {
  try { await fn(); record('PASS', name); }
  catch (e) {
    record('FAIL', name, e.message.split('\n').filter(Boolean).slice(0, 3).join(' / '));
    await page.evaluate(() => document.querySelectorAll('dialog[open]').forEach((d) => d.close())).catch(() => {});
  }
}
function expect(cond, msg) { if (!cond) throw new Error(msg); }
async function shot(page, name, full = false) { await page.waitForTimeout(300); await page.screenshot({ path: path.join(OUT, name + '.png'), fullPage: full }); }
async function axe(page, label) {
  await page.waitForTimeout(400);
  await page.evaluate(AXE); // not a script tag: the page's security policy blocks inline scripts
  const res = await page.evaluate(async () => (await axe.run(document, { runOnly: ['wcag2a', 'wcag2aa'] })).violations
    .map((v) => `${v.impact} ${v.id} (${v.nodes.length}): ${v.nodes.slice(0, 2).map((n) => n.target.join(' ')).join(' | ')}`));
  record(res.length ? 'WARN' : 'PASS', `axe WCAG A/AA on ${label}`, res.join(' ;; '));
}
async function login(page, email) {
  await page.goto(BASE);
  await page.waitForSelector('#view-auth:not([hidden])');
  await page.fill('#loginEmail', email);
  await page.fill('#loginPassword', 'demo1234');
  await page.click('#loginForm [type=submit]');
  await page.waitForSelector('#view-auth', { state: 'hidden' });
}
/** A customer reserves the pastries bag and cancels it straight away (through the API, as the page does). */
async function reserveAndCancel(page, quantity = 2) {
  await page.evaluate(async (q) => {
    const h = { Authorization: 'Bearer ' + JSON.parse(localStorage.getItem('foodrescue.token')), 'Content-Type': 'application/json' };
    const items = await (await fetch('/api/v1/food-items/nearby?lat=45.7537&lng=21.2257&radiusKm=1')).json();
    const bag = items.find((i) => i.name === 'Assorted pastries bag');
    const order = await (await fetch(`/api/v1/food-items/${bag.id}/reservations`, { method: 'POST', headers: h, body: JSON.stringify({ quantity: q }) })).json();
    await fetch(`/api/v1/orders/${order.orderId}/cancel`, { method: 'POST', headers: h });
  }, quantity);
}
async function available(page) {
  return page.evaluate(async () => (await (await fetch('/api/v1/food-items/nearby?lat=45.7537&lng=21.2257&radiusKm=1')).json())
    .find((i) => i.name === 'Assorted pastries bag').quantityAvailable);
}

(async () => {
  browser = await chromium.launch();
  const o = await newPage(1280, 900, ['notifications']); // as if the owner allowed notifications
  const c = await newPage(1280, 900);
  const fan = await newPage(1280, 900);

  await step(o, 'the shop has a notifications button on its Today page', async () => {
    await login(o, 'owner@example.com');
    await o.waitForSelector('#storeContent:not([hidden]) .stat');
    // Headless Chromium always reports notifications as blocked; then the page explains that instead.
    const blocked = await o.evaluate(() => Notification.permission === 'denied');
    if (blocked) expect((await o.textContent('#ownerPushStatus')).includes('blocked'), 'no explanation');
    else expect(await o.isVisible('#ownerPushEnable'), 'no notifications button');
    expect(await o.isHidden('#returnsBlock'), 'Came back shown with nothing in it');
  });

  await step(o, 'the dashboard is connected for live updates (WebSocket)', async () => {
    await o.waitForSelector('#liveBadge:not([hidden])');
  });

  await step(fan, 'a follower of the shop wants favourite alerts', async () => {
    await login(fan, 'student@example.com');
    await fan.evaluate(async () => {
      const h = { Authorization: 'Bearer ' + JSON.parse(localStorage.getItem('foodrescue.token')) };
      const stores = await (await fetch('/api/v1/food-items/nearby?lat=45.7537&lng=21.2257&radiusKm=1')).json();
      await fetch(`/api/v1/me/favourites/stores/${stores.find((i) => i.storeName === 'Corner Bakery').storeId}`, { method: 'PUT', headers: h });
    });
  });

  await step(o, 'a cancellation shows up under "Came back" with a toast, and the shop can take it off the app', async () => {
    await login(c, 'beneficiary@example.com');
    // A reservation alone already shows up live under "Waiting to be collected".
    const orderId = await c.evaluate(async () => {
      const h = { Authorization: 'Bearer ' + JSON.parse(localStorage.getItem('foodrescue.token')), 'Content-Type': 'application/json' };
      const items = await (await fetch('/api/v1/food-items/nearby?lat=45.7537&lng=21.2257&radiusKm=1')).json();
      const bag = items.find((i) => i.name === 'Assorted pastries bag');
      return (await (await fetch(`/api/v1/food-items/${bag.id}/reservations`, { method: 'POST', headers: h, body: JSON.stringify({ quantity: 2 }) })).json()).orderId;
    });
    await o.waitForFunction(() => document.querySelector('#waitingCount').textContent === '1', null, { timeout: 5000 });
    await c.evaluate(async (id) => {
      await fetch(`/api/v1/orders/${id}/cancel`, { method: 'POST', headers: { Authorization: 'Bearer ' + JSON.parse(localStorage.getItem('foodrescue.token')) } });
    }, orderId);
    expect(await available(c) === 6, 'not back in the app');
    // No refresh: the WebSocket brings it within moments.
    await o.waitForSelector('#returnsBlock:not([hidden]) .return-row.is-open', { timeout: 5000 });
    await o.waitForFunction(() => document.querySelector('#waitingCount').textContent === '0', null, { timeout: 5000 });
    await o.waitForSelector('.toast:has-text("came back: a reservation was cancelled")');
    expect((await o.textContent('#storeReturns')).includes('Assorted pastries bag × 2'), 'row text');
    await shot(o, 'returns-01-came-back');
    await o.click('#storeReturns [data-where="SHOP"]');
    await o.waitForSelector('.toast:has-text("Taken off the app")');
    await o.waitForSelector('#storeReturns .badge:has-text("Back to the shelf")');
    expect(await available(c) === 4, 'still in the app: ' + await available(c));
  });
  await axe(o, 'Today with food that came back');

  await step(fan, 'the follower got a "Back in stock" alert, the canceller did not', async () => {
    const titles = await fan.evaluate(async () => (await (await fetch('/api/v1/me/notifications', {
      headers: { Authorization: 'Bearer ' + JSON.parse(localStorage.getItem('foodrescue.token')) } })).json()).items.map((n) => n.title));
    expect(titles.includes('Back in stock at Corner Bakery'), 'fan inbox: ' + titles);
    const mine = await c.evaluate(async () => (await (await fetch('/api/v1/me/notifications', {
      headers: { Authorization: 'Bearer ' + JSON.parse(localStorage.getItem('foodrescue.token')) } })).json()).items.length);
    expect(mine === 0, 'the customer who cancelled was alerted');
  });

  await step(o, 'a store set to "back to the shelf" takes cancelled food off the app by itself', async () => {
    await o.click('#editStore');
    await o.waitForSelector('#storeDialog[open]');
    expect((await o.inputValue('#storeReturnsPolicy')) === 'ASK', 'default is not Ask');
    await o.selectOption('#storeReturnsPolicy', 'SHOP');
    await o.click('#storeSubmit');
    await o.waitForSelector('.toast:has-text("Store details saved")');
    const before = await available(c);
    await reserveAndCancel(c, 1);
    // The reserved unit never returns to the app: stock stays one lower.
    expect(await available(c) === before - 1, 'went back into the app: ' + before + ' → ' + await available(c));
    await o.waitForFunction(() => document.querySelectorAll('#storeReturns .return-row').length === 2, null, { timeout: 5000 });
    expect(!(await o.locator('#storeReturns .return-row.is-open').count()), 'still asks');
  });

  await step(c, 'cancelling close to the end of pickup warns that it counts as a missed pickup', async () => {
    await c.evaluate(async () => {
      const h = { Authorization: 'Bearer ' + JSON.parse(localStorage.getItem('foodrescue.token')), 'Content-Type': 'application/json' };
      const items = await (await fetch('/api/v1/food-items/nearby?lat=45.7537&lng=21.2257&radiusKm=1')).json();
      await fetch(`/api/v1/food-items/${items.find((i) => i.name === 'Fresh vegetable box').id}/reservations`, { method: 'POST', headers: h, body: JSON.stringify({ quantity: 1 }) });
    });
    await c.reload();
    await c.waitForSelector('#view-auth', { state: 'hidden' });
    await c.click('#mainNav [data-view="orders"]');
    await c.waitForSelector('[data-cancel]');
    await c.click('[data-cancel]');
    await c.waitForSelector('#confirmDialog[open]');
    expect(!(await c.textContent('#confirmBody')).includes('missed pickup'), 'warned while there is plenty of time');
    await c.click('#confirmCancel');
    // The reservation is held for an hour; pretend the shop's late-cancel window is longer than that.
    await c.evaluate(() => { lateCancelMinutes = 120; });
    await c.click('[data-cancel]');
    await c.waitForSelector('#confirmDialog[open]');
    expect((await c.textContent('#confirmBody')).includes('counts as a missed pickup'), 'no warning');
    await shot(c, 'returns-02-late-cancel');
    await c.click('#confirmCancel');
  });

  const ph = await newPage(390, 844);
  await step(ph, 'the list fits on a phone', async () => {
    await login(ph, 'owner@example.com');
    await ph.waitForSelector('#returnsBlock:not([hidden])');
    await ph.locator('#returnsBlock').scrollIntoViewIfNeeded();
    const sw = await ph.evaluate(() => document.documentElement.scrollWidth);
    expect(sw <= 390, 'overflow ' + sw);
    await shot(ph, 'returns-03-phone');
  });

  await browser.close();
  const count = (s) => results.filter((x) => x[0] === s).length;
  console.log(`\n${count('PASS')} passed, ${count('FAIL')} failed, ${count('WARN')} accessibility warnings`);
  console.log('Console errors: ' + (consoleErrors.length ? '\n  ' + [...new Set(consoleErrors)].join('\n  ') : 'none'));
  process.exitCode = count('FAIL') ? 1 : 0;
})();
