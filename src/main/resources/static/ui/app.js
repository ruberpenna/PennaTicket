const $ = id => document.getElementById(id);
const html = value => String(value).replaceAll('&', '&amp;').replaceAll('<', '&lt;')
  .replaceAll('>', '&gt;').replaceAll('"', '&quot;').replaceAll("'", '&#39;');
const won = amount => amount.toLocaleString('ko-KR') + '원';
const date = value => new Date(value).toLocaleString('ko-KR', {
  year:'numeric', month:'long', day:'numeric', weekday:'short', hour:'2-digit', minute:'2-digit'
});
const dialog = $('dialog');
let session = JSON.parse(sessionStorage.getItem('penna') || 'null');
let refreshing, toastTimer, stream, poll, generation = 0, page = 0;
let shows = [], show, seats = [], selected, admission, working = false;
let paymentConfig;
const view = () => ['#tickets','#alerts'].includes(location.hash) ? location.hash.slice(1) : 'book';

function notify(text) {
  clearTimeout(toastTimer);
  $('toast').textContent = text;
  $('toast').hidden = false;
  toastTimer = setTimeout(() => $('toast').hidden = true, 4500);
}

function save(tokens) {
  session = tokens;
  if (tokens) sessionStorage.setItem('penna', JSON.stringify(tokens));
  else {
    sessionStorage.removeItem('penna');
    sessionStorage.removeItem('tossOrder');
  }
  $('account').textContent = tokens ? '로그아웃' : '로그인';
}

async function api(path, method = 'GET', body, retry = true) {
  const auth = !path.startsWith('/auth/') && !path.startsWith('/performances');
  const headers = { 'Content-Type':'application/json' };
  const current = session;
  if (auth && current) headers.Authorization = 'Bearer ' + current.accessToken;
  const response = await fetch('/api' + path, { method, headers, body:JSON.stringify(body), signal:AbortSignal.timeout(20000) });
  if (response.status === 401 && auth && current && retry) {
    if (current === session) {
      // 회전하는 리프레시 토큰은 한 번만 사용한다.
      refreshing ??= api('/auth/refresh', 'POST', { refreshToken:current.refreshToken })
        .then(tokens => { if (current === session) save({ ...tokens, identity:current.identity }); })
        .catch(error => {
          if (current === session && error.status === 401) {
            save(null);
            resetQueue();
            $('entries').replaceChildren();
          }
          throw error;
        }).finally(() => refreshing = null);
      await refreshing;
    }
    if (session && session.identity === current.identity) return api(path, method, body, false);
  }
  const data = await response.json().catch(() => null);
  if (response.status === 401 && auth && current === session) {
    save(null);
    resetQueue();
    $('entries').replaceChildren();
  }
  if (!response.ok) {
    const message = response.status === 401 ? '로그인 정보를 확인해 주세요.' : data?.detail || '요청을 처리하지 못했습니다.';
    throw Object.assign(new Error(message), { status:response.status });
  }
  return data;
}

function modal(title, body) {
  $('modalTitle').textContent = title;
  $('modalBody').innerHTML = body;
  $('error').textContent = '';
  if (!dialog.open) dialog.showModal();
}
$('close').onclick = () => dialog.close();

async function run(task) {
  if (working) return;
  working = true;
  $('error').textContent = '';
  selection();
  try { await task(); }
  catch (error) {
    const text = error.status ? error.message : '연결을 확인하고 내 예매에서 처리 결과를 확인해 주세요.';
    if (dialog.open) $('error').textContent = text;
    else notify(text);
  } finally {
    working = false;
    selection();
  }
}

function login(signup = false) {
  modal(signup ? '회원가입' : '로그인', `
    <form id="auth">
      ${signup ? '<label>이름<input name="name" required maxlength="50" autocomplete="name"></label>' : ''}
      <label>이메일<input name="email" type="email" required maxlength="100" autocomplete="email"></label>
      <label>비밀번호<input name="password" type="password" minlength="8" maxlength="64" required
        autocomplete="${signup ? 'new' : 'current'}-password" placeholder="8~64자"></label>
      <button class="primary">${signup ? '가입하고 로그인' : '로그인'}</button>
    </form>
    <p class="hint"><button id="toggle">${signup ? '이미 회원이라면 로그인' : '처음이라면 회원가입'}</button></p>`);
  $('toggle').onclick = () => login(!signup);
  $('auth').onsubmit = event => {
    event.preventDefault();
    const values = Object.fromEntries(new FormData(event.target));
    run(async () => {
      if (signup) await api('/auth/signup','POST',values);
      const tokens = await api('/auth/login','POST',{ email:values.email, password:values.password });
      save({ ...tokens, identity:Date.now() });
      event.target.reset();
      dialog.close();
      if (view() !== 'book') await personal(0);
      else notify('로그인했습니다. 좌석을 확인하고 예매해 주세요.');
    });
  };
}

$('account').onclick = () => {
  if (!session) return login();
  run(async () => {
    await leave();
    if (refreshing) await refreshing;
    await api('/auth/logout','POST',{ refreshToken:session.refreshToken });
    save(null);
    $('entries').replaceChildren();
    selected = null;
    location.hash = 'book';
    paint();
    notify('로그아웃했습니다.');
  });
};

$('choose').onclick = () => {
  modal('공연 목록', shows.map((p,i) => `<button class="choice" data-show="${i}">${html(p.title)}
    <small>${html(p.venue)} · ${date(p.startAt)}</small></button>`).join('') || '등록된 공연이 없습니다.');
};
$('modalBody').onclick = event => {
  const button = event.target.closest('[data-show]');
  if (!button) return;
  run(async () => {
    await leave();
    dialog.close();
    await openShow(shows[button.dataset.show]);
  });
};

async function openShow(item) {
  const id = ++generation;
  stream?.close();
  show = item;
  selected = null;
  seats = [];
  $('seats').textContent = '좌석을 불러오는 중입니다.';
  $('prices').replaceChildren();
  $('title').textContent = item.title;
  $('details').innerHTML = `<span><svg width="16" height="16" viewBox="0 0 16 16" fill="none" stroke="currentColor">
    <path d="M8 15S2 9 2 6a6 6 0 1 1 12 0c0 3-6 9-6 9Z"/><circle cx="8" cy="6" r="2"/></svg>${html(item.venue)}</span>
    <span><svg width="16" height="16" viewBox="0 0 16 16" fill="none" stroke="currentColor">
    <rect x="1" y="3" width="14" height="12" rx="2"/><path d="M4 0v6m8-6v6M1 8h14"/></svg>${date(item.startAt)}</span>`;
  online(false);
  selection();
  const path = '/performances/' + item.id + '/seats';
  const list = await api(path);
  if (id !== generation) return;
  seats = list;
  const groups = new Map();
  for (const seat of seats) {
    if (!groups.has(seat.section)) groups.set(seat.section, []);
    groups.get(seat.section).push(seat);
  }
  $('seats').innerHTML = Array.from(groups, ([name, block]) =>
    `<div class="block"><strong>${html(name)}구역</strong><div class="grid">${block.map(s =>
      `<button class="seat" data-grade="${html(s.grade)}" data-id="${s.id}"
        aria-label="${html(name)}구역 ${html(s.seatNumber)}번 ${html(s.grade)} ${won(s.price)}">${html(s.seatNumber)}</button>`
    ).join('')}</div></div>`).join('') || '등록된 좌석이 없습니다.';
  paint();
  stream = new EventSource('/api' + path + '/stream');
  const byId = new Map(seats.map(s => [s.id,s]));
  for (const type of ['snapshot','changes']) {
    stream.addEventListener(type, event => {
      if (id !== generation) return;
      for (const update of JSON.parse(event.data)) {
        const seat = byId.get(update.id);
        if (seat) seat.status = update.status;
      }
      if (selected && selected.status !== 'AVAILABLE') {
        selected = null;
        if (!working) notify('다른 분이 먼저 선택한 좌석입니다. 다른 좌석을 골라 주세요.');
      }
      online(true);
      paint();
    });
  }
  stream.onerror = () => { if (id === generation) online(false); };
}

function online(connected) {
  $('live').className = connected ? 'online' : '';
  $('live').textContent = connected ? '실시간 연결' : '연결 중';
}

function paint() {
  const prices = new Map();
  const byId = new Map();
  for (const seat of seats) {
    byId.set(seat.id, seat);
    const key = seat.grade + '-' + seat.price;
    if (!prices.has(key)) prices.set(key, { grade:seat.grade, price:seat.price, free:0 });
    if (seat.status === 'AVAILABLE') prices.get(key).free++;
  }
  for (const button of $('seats').querySelectorAll('[data-id]')) {
    const seat = byId.get(Number(button.dataset.id));
    button.disabled = seat.status !== 'AVAILABLE';
    button.setAttribute('aria-pressed', String(seat === selected));
  }
  $('prices').innerHTML = Array.from(prices.values(), p =>
    `<div class="row"><b class="grade" data-grade="${html(p.grade)}">${html(p.grade)}석</b>
    <small>잔여 ${p.free}석</small><b>${won(p.price)}</b></div>`).join('');
  selection();
}

$('seats').onclick = event => {
  if (working || !event.target.dataset.id) return;
  const seat = seats.find(s => s.id === Number(event.target.dataset.id));
  selected = seat === selected ? null : seat;
  paint();
};

function selection() {
  const label = selected ? html(selected.section) + '구역 ' + html(selected.seatNumber) + '번 · ' + html(selected.grade) + '석'
    : '좌석을 선택해 주세요';
  $('selection').innerHTML = `<p>${label}</p><div class="row">총 결제 금액 <b class="money">${won(selected?.price || 0)}</b></div>`;
  const waiting = admission?.status === 'WAITING';
  $('reserve').disabled = working || !selected || waiting;
  $('reserve').textContent = waiting ? '입장 대기 중' : working ? '처리 중' : '예매하기';
  $('leave').hidden = !admission;
  $('queue').textContent = !admission ? '' : waiting ? '현재 대기 순번 ' + admission.position + '번'
    : '입장 완료 · ' + Math.ceil(admission.remainingMs / 1000) + '초 이내에 예매하세요.';
}

const queuePath = () => '/reservations/queue/' + show.id;
function resetQueue() {
  clearTimeout(poll);
  admission = null;
  selection();
}
async function leave() {
  if (admission && session) await api(queuePath(), 'DELETE');
  resetQueue();
}
$('leave').onclick = () => run(leave);

function monitor(state) {
  resetQueue();
  if (state.status === 'ABSENT' || state.status === 'DISABLED') {
    notify('대기가 종료됐습니다. 다시 예매해 주세요.');
    return;
  }
  admission = state;
  selection();
  poll = setTimeout(async () => {
    try {
      const next = await api(queuePath());
      if (admission === state) monitor(next);
    } catch (e) {
      if (admission === state) {
        resetQueue();
        notify('대기 상태를 확인하지 못했습니다. 다시 예매해 주세요.');
      }
    }
  }, state.status === 'WAITING' ? 5000 : Math.min(5000, state.remainingMs + 50));
}

$('reserve').onclick = () => {
  if (!session) return login();
  const seat = selected;
  const id = generation;
  const path = queuePath();
  run(async () => {
    const state = await api(path,'POST');
    if (id !== generation) {
      if (state.status !== 'DISABLED') await api(path,'DELETE');
      return;
    }
    if (state.status === 'WAITING') return monitor(state);
    if (state.status === 'ADMITTED') monitor(state);
    if (!['ADMITTED', 'DISABLED'].includes(state.status)) return notify('이미 처리 중입니다. 내 예매를 확인해 주세요.');
    if (seat !== selected) return notify('다른 좌석을 선택해 주세요.');
    resetQueue();
    try {
      await api('/reservations','POST',{ seatId:seat.id, performanceId:show.id });
      selected = null;
      if (view() === 'tickets') await personal(0);
      else location.hash = 'tickets';
      notify('좌석을 확보했습니다. 내 예매에서 결제해 주세요.');
    } catch (e) {
      if (e.status === 409) {
        seat.status = 'RESERVED';
        selected = null;
        paint();
      }
      throw e;
    }
  });
};

const labels = { PENDING:'결제 대기', CONFIRMED:'예매 확정', CANCELLED:'취소 완료', REFUND_PENDING:'환불 확인 중' };

async function personal(number) {
  const id = ++generation;
  page = number;
  const tickets = view() === 'tickets';
  $('heading').textContent = tickets ? '내 예매' : '알림';
  $('pages').replaceChildren();
  $('entries').textContent = '불러오는 중입니다.';
  if (!session) {
    $('entries').textContent = '로그인 후 확인할 수 있습니다.';
    return login();
  }
  const [data, config] = await Promise.all([
    api(tickets ? '/reservations/me?page=' + page : '/notifications/me'),
    tickets ? api('/reservations/payment-config') : null
  ]).catch(error => {
    if (id === generation) $('entries').textContent = '조회에 실패했습니다. 다시 시도해 주세요.';
    throw error;
  });
  if (id !== generation) return;
  if (!tickets) {
    $('entries').innerHTML = data.map(n => `<article><time>${date(n.createdAt)}</time><p>${html(n.message)}</p></article>`).join('')
      || '아직 알림이 없습니다.';
    return;
  }
  paymentConfig = config;
  const payLabel = config.enabled ? '토스 테스트 결제' : '모의 결제';
  $('entries').innerHTML = data.content.map(r => `<article>
    <div class="row"><h2>${html(r.performanceTitle)}</h2><span class="tag">${labels[r.status]}</span></div>
    <p>${date(r.startAt)} · ${html(r.section)}구역 ${html(r.seatNumber)}번 · ${html(r.grade)}석</p>
    <div class="row"><b>${won(r.price)}</b><div>
    ${['PENDING','CONFIRMED'].includes(r.status) ? '<button data-cancel="' + r.reservationId + '">예매 취소</button>' : ''}
    ${r.status === 'PENDING' ? '<button class="primary" data-pay="' + r.reservationId + '">' + payLabel + '</button>' : ''}
    </div></div>
    <small>예매 번호 R-${r.reservationId} · ${date(r.reservedAt)}</small>
  </article>`).join('') || '예매 내역이 없습니다.';
  if (data.totalPages > 1) $('pages').innerHTML = `
    <button data-page="${page-1}" ${!page ? 'disabled' : ''}>이전</button>${page+1} / ${data.totalPages}
    <button data-page="${page+1}" ${page+1 >= data.totalPages ? 'disabled' : ''}>다음</button>`;
}
$('pages').onclick = event => {
  if (event.target.dataset.page) run(() => personal(Number(event.target.dataset.page)));
};
$('reload').onclick = () => run(() => personal(page));
$('entries').onclick = event => {
  const { pay, cancel } = event.target.dataset;
  if (!pay && !cancel) return;
  modal(pay ? event.target.textContent : '예매 취소', `
    <p>예매 번호 R-${pay || cancel}</p>
    <p>${pay ? '실제 금액은 청구되지 않습니다.' : '취소하면 좌석이 반환되며 되돌릴 수 없습니다.'}</p><br>
    <button id="confirm" class="primary">${pay ? '결제하기' : '취소 확정'}</button>`);
  $('confirm').onclick = () => run(async () => {
    const path = '/reservations/' + (pay || cancel);
    if (pay && paymentConfig.enabled) {
      const order = await api(path + '/toss/checkout','POST');
      sessionStorage.setItem('tossOrder', JSON.stringify({ ...order, id:pay, clientKey:paymentConfig.clientKey }));
      location.assign('/ui/toss.html');
      return;
    }
    if (pay) await api(path + '/payment','POST',{ paymentToken:'tok_success' });
    else await api(path,'DELETE');
    dialog.close();
    if (view() === 'tickets') await personal(page);
    notify(pay ? '결제가 완료됐습니다.' : '취소 요청을 접수했습니다. 예매 상태를 확인해 주세요.');
  });
};

async function route() {
  dialog.close();
  stream?.close();
  const id = ++generation;
  if (admission) await leave().catch(() => resetQueue());
  if (id !== generation) return;
  const name = view();
  for (const link of document.querySelectorAll('nav a')) link.classList.toggle('active', link.hash === '#' + name);
  $('book').hidden = name !== 'book';
  $('personal').hidden = name === 'book';
  window.scrollTo(0,0);
  if (name !== 'book') return personal(0);
  const list = await api('/performances');
  if (id !== generation) return;
  shows = list;
  if (!shows.length) {
    $('title').textContent = '등록된 공연이 없습니다';
    return;
  }
  await openShow(shows.find(p => p.id === show?.id) || shows[0]);
}
function navigate() {
  route().catch(e => {
    if (view() === 'book') $('seats').textContent = '공연 정보를 가져오지 못했습니다. 새로고침해 주세요.';
    notify(e.status ? e.message : '연결을 확인하고 새로고침해 주세요.');
  });
}
async function start() {
  save(session);
  const query = new URLSearchParams(location.search);
  if (query.has('toss')) {
    history.replaceState(null, '', '/#tickets');
    const order = JSON.parse(sessionStorage.getItem('tossOrder'));
    sessionStorage.removeItem('tossOrder');
    const paymentKey = query.get('paymentKey');
    if (query.get('toss') !== 'success' || !session || !order || !paymentKey ||
        order.orderId !== query.get('orderId') || order.amount !== Number(query.get('amount'))) {
      notify('결제 인증이 취소됐거나 주문 정보가 일치하지 않습니다.');
    } else {
      $('title').textContent = '결제 승인 확인 중';
      try {
        await api('/reservations/' + order.id + '/toss/confirm', 'POST',
          { paymentKey, orderId:order.orderId, amount:order.amount });
        notify('토스 테스트 결제가 완료됐습니다.');
      } catch {
        notify('승인 결과를 확인하지 못했습니다. 내 예매를 새로고침해 주세요.');
      }
    }
  }
  window.addEventListener('hashchange', navigate);
  navigate();
}
start();
