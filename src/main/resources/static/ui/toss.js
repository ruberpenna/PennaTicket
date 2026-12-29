async function openPayment() {
  const { clientKey, orderId, amount, id } = JSON.parse(sessionStorage.getItem('tossOrder'));
  if (!clientKey.startsWith('test_ck_')) throw new Error('Test key required');
  const payment = window.TossPayments(clientKey).payment({ customerKey:window.TossPayments.ANONYMOUS });
  await payment.requestPayment({
    method:'CARD',
    amount:{ currency:'KRW', value:amount },
    orderId,
    orderName:'Penna Ticket 공연 예매 R-' + id,
    windowTarget:'self',
    successUrl:location.origin + '/?toss=success',
    failUrl:location.origin + '/?toss=fail'
  });
}

openPayment().catch(() => {
  document.getElementById('progress').textContent = '결제창을 열지 못했습니다. 내 예매에서 다시 시도해 주세요.';
});
