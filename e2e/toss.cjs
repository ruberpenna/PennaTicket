// 외부 결제와 회원 데이터 없이 결제창 호출, 리다이렉트, 승인 요청을 검증한다.
const { chromium } = require('playwright-core');
const assert = require('node:assert/strict');
const path = require('node:path');
const root = path.resolve(__dirname, '../src/main/resources/static');
const origin = 'http://127.0.0.1:28090';

async function run() {
  const browser = await chromium.launch({ channel:process.env.CHANNEL || 'msedge' });
  try {
    for (const scenario of ['success', 'wrongAmount', 'wrongOrder', 'fail']) {
      const page = await browser.newPage();
      const approvals = [];
      const errors = [];
      page.on('pageerror', e => errors.push(e.message));
      page.setDefaultTimeout(10000);
      await page.route('**/*', async route => {
        const url = new URL(route.request().url());
        if (url.href === 'https://js.tosspayments.com/v2/standard') {
          return route.fulfill({ contentType:'application/javascript', body:`
            window.TossPayments = key => ({ payment: config => ({ requestPayment: options => {
              if (key !== 'test_ck_fixture' || config.customerKey !== 'anon' ||
                  options.method !== 'CARD' || options.amount.currency !== 'KRW' ||
                  options.amount.value !== 12000 || options.orderId !== 'penna-fixture' ||
                  options.windowTarget !== 'self') throw new Error('Wrong checkout');
              const url = new URL('${scenario}' === 'fail' ? options.failUrl : options.successUrl);
              url.searchParams.set('amount', '${scenario}' === 'wrongAmount' ? 1 : options.amount.value);
              url.searchParams.set('orderId', '${scenario}' === 'wrongOrder' ? 'other' : options.orderId);
              url.searchParams.set('paymentKey', 'payment_1');
              location.assign(url);
            } }) });
            window.TossPayments.ANONYMOUS = 'anon';
          ` });
        }
        if (url.origin !== origin) return route.abort();
        const p = url.pathname;
        if (p === '/' || ['/ui/app.js','/ui/app.css','/ui/toss.html','/ui/toss.js','/ui/stage.svg'].includes(p)) {
          return route.fulfill({ path:path.join(root, p === '/' ? 'index.html' : p) });
        }
        if (p.endsWith('/payment-config')) return route.fulfill({ json:{ enabled:true, clientKey:'test_ck_fixture' } });
        if (p.endsWith('/reservations/me')) return route.fulfill({ json:{ content:[{
          reservationId:7, performanceTitle:'테스트', startAt:'2027-01-01T12:00:00', reservedAt:'2026-12-29T12:00:00',
          price:12000, section:'A', seatNumber:'1', grade:'R', status:'PENDING'
        }] } });
        if (p.endsWith('/7/toss/checkout')) return route.fulfill({ json:{ orderId:'penna-fixture', amount:12000 } });
        if (p.endsWith('/7/toss/confirm')) {
          approvals.push(route.request().postDataJSON());
          return route.fulfill({ json:{ status:'CONFIRMED' } });
        }
        return route.abort();
      });
      await page.addInitScript(() => sessionStorage.setItem('penna', JSON.stringify({ accessToken:'fixture' })));
      await page.goto(origin + '/#tickets');
      await page.click('[data-pay]');
      await page.click('#confirm');
      await page.locator('#toast').waitFor();
      assert.deepEqual(errors, []);
      assert.equal(page.url(), origin + '/#tickets');
      assert.deepEqual(approvals, scenario === 'success'
        ? [{ paymentKey:'payment_1', orderId:'penna-fixture', amount:12000 }] : []);
      console.log('PASS', scenario);
      await page.close();
    }
  } finally {
    await browser.close();
  }
}

run().catch(error => { console.error(error); process.exitCode = 1; });
