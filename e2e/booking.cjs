// 전용 테스트 DB, 모의 PG에서 실행한다. 대기열 활성화 시 정원은 1명으로 설정한다.
const { chromium } = require('playwright-core');
const assert = require('node:assert/strict');
const base = 'http://127.0.0.1:28090';
const errors = [];

async function open(browser, width, user) {
  const page = await browser.newPage({ viewport: { width, height: 900 } });
  page.setDefaultTimeout(18000);
  page.on('pageerror', e => errors.push(e.message));
  await page.goto(base);
  await page.locator('#live.online').waitFor();
  assert.ok(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth));
  if (process.env.SHOTS) await page.screenshot({ path: process.env.SHOTS + '/' + user + '.png', fullPage:true });
  await page.click('#account');
  await page.click('#toggle');
  await page.fill('[name=name]', user);
  const email = user + Date.now() + '@example.invalid';
  const password = 'test-' + Math.random();
  await page.fill('[name=email]', email);
  await page.fill('[name=password]', password);
  await page.click('#auth button');
  await page.getByText('로그아웃', { exact:true }).waitFor();
  return { page, email, password };
}

async function queue(page, method) {
  return page.evaluate(async action => {
    const response = await fetch('/api/reservations/queue/1', {
      method:action, headers:{ Authorization:'Bearer ' + JSON.parse(sessionStorage.penna).accessToken }
    });
    if (!response.ok) throw new Error('Queue HTTP ' + response.status);
    return action === 'DELETE' ? null : response.json();
  }, method);
}

async function main() {
  const browser = await chromium.launch({ channel:process.env.CHANNEL || 'msedge' });
  try {
    const { page:first } = await open(browser, 1360, 'desktop');
    const { page:second, email, password } = await open(browser, 390, 'mobile');
    const available = first.locator('.seat:enabled').first();
    const selector = '[data-id="' + await available.getAttribute('data-id') + '"]';
    await available.click();
    const state = (await queue(first, 'POST')).status;
    assert.ok(['ADMITTED', 'DISABLED'].includes(state));
    console.log('Queue:', state);
    await second.click(selector);
    await second.click('#reserve');
    if (state === 'ADMITTED') {
      await second.getByText('현재 대기 순번 1번').waitFor();
      await queue(first, 'DELETE');
      await second.getByText(/입장 완료/).waitFor();
      await second.click('#reserve');
    }
    await second.getByText('결제 대기', { exact:true }).waitFor();
    await first.locator(selector + ':disabled').waitFor();
    assert.equal(await first.locator('#reserve').isDisabled(), true);
    await second.click('[data-pay]');
    await second.click('#confirm');
    await second.getByText('예매 확정', { exact:true }).waitFor();
    await second.click('[data-cancel]');
    await second.click('#confirm');
    await second.getByText('취소 완료', { exact:true }).waitFor();
    await first.locator(selector + ':enabled').waitFor();
    await second.click('#account');
    await second.getByText('로그인', { exact:true }).waitFor();
    await second.click('a[href="#tickets"]');
    await second.fill('[name=email]', email);
    await second.fill('[name=password]', password);
    await second.click('#auth button');
    await second.getByText('취소 완료', { exact:true }).waitFor();
    await second.click('a[href="#alerts"]');
    for (let i = 0; i < 10 && !await second.locator('#entries article').count(); i++) {
      await second.waitForTimeout(1000);
      await second.click('#reload');
    }
    await second.locator('#entries article').first().waitFor();
    assert.deepEqual(errors, []);
    console.log('PASS booking, queue, SSE, mock payment, cancellation, login, notifications');
  } finally {
    await browser.close();
  }
}

main().catch(error => { console.error(error, errors); process.exitCode = 1; });
