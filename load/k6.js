import http from 'k6/http';
import { check, fail } from 'k6';
import { Counter } from 'k6/metrics';
import exec from 'k6/execution';

const mode = __ENV.MODE || 'hot';
const vus = Number(__ENV.USERS || 20);
const rounds = Number(__ENV.ROUNDS || (mode === 'hot' ? 1 : 5));
const port = Number(__ENV.PORT || 28090);
const p95 = Number(__ENV.P95_MS || 1500);
if (!['hot', 'flow', 'read'].includes(mode) || !Number.isInteger(vus) || vus < 2 || vus > 300 ||
    !Number.isInteger(rounds) || rounds < 1 || rounds > 100 || !Number.isInteger(port) ||
    port < 1 || port > 65535 || !Number.isFinite(p95) || p95 <= 0) {
    throw new Error('Invalid MODE, USERS, ROUNDS, PORT or P95_MS');
}

const api = 'http://127.0.0.1:' + port + '/api';
const seats = '/performances/1/seats';
const wins = new Counter('reserved');
const conflicts = new Counter('conflicts');
const completed = new Counter('completed');
const expected = http.expectedStatuses(201, 409);
const thresholds = {
    checks: ['rate==1'],
    http_req_failed: ['rate==0'],
    'http_req_duration{phase:load}': ['p(95)<' + p95],
    completed: ['count==' + vus * rounds],
};
if (mode === 'hot') {
    thresholds.reserved = ['count==1'];
    thresholds.conflicts = ['count==' + (vus * rounds - 1)];
}

export const options = {
    maxRedirects: 0,
    scenarios: { ticket: { executor: 'per-vu-iterations', vus, iterations: rounds, maxDuration: '5m' } },
    thresholds,
};

function request(method, path, name, token, body, phase = 'load') {
    const params = {
        headers: { 'Content-Type': 'application/json' },
        tags: { name, phase },
        timeout: '10s',
    };
    if (token) params.headers.Authorization = 'Bearer ' + token;
    if (mode === 'hot' && name === 'reserve') params.responseCallback = expected;
    return http.request(method, api + path, body ? JSON.stringify(body) : null, params);
}

function verify(response, label, predicate) {
    if (!check(response, { [label]: predicate })) fail(label + ' HTTP ' + response.status);
}

export function setup() {
    const list = request('GET', seats, 'seats', null, null, 'setup');
    verify(list, 'seed seats', r => r.status === 200 && r.json().length > 0);
    if (mode === 'read') return {};
    const ids = list.json().filter(s => s.status === 'AVAILABLE').map(s => s.id);
    if (ids.length < (mode === 'hot' ? 1 : vus)) fail('Insufficient available seats');

    // 실행마다 새 계정을 만들어 다른 실행의 예매를 취소하지 않는다.
    const credentials = { email: 'load-' + Date.now() + '@example.invalid', password: 'test-' + Math.random() };
    const signup = request('POST', '/auth/signup', 'signup', null, { ...credentials, name: 'k6' }, 'setup');
    verify(signup, 'signup', r => r.status === 201);
    const login = request('POST', '/auth/login', 'login', null, credentials, 'setup');
    verify(login, 'login', r => r.status === 200 && !!r.json('accessToken'));
    return { ids, token: login.json('accessToken'), refreshToken: login.json('refreshToken') };
}

function cancel(id, token, phase) {
    const response = request('DELETE', '/reservations/' + id, 'cancel', token, null, phase);
    verify(response, 'seat released', r => r.status === 204);
}

export default function ({ ids, token }) {
    if (mode === 'read') {
        verify(request('GET', seats, 'seats'), 'seat list', r => r.status === 200 && r.json().length > 0);
    } else {
        const seatId = ids[mode === 'hot' ? 0 : exec.vu.idInTest - 1];
        const result = request('POST', '/reservations', 'reserve', token, { seatId });
        if (mode === 'hot' && result.status === 409) {
            conflicts.add(1);
        } else {
            verify(result, 'reserved seat', r => r.status === 201 && r.json('seatId') === seatId &&
                r.json('reservationId') > 0);
            wins.add(1);
            if (mode === 'flow') {
                const id = result.json('reservationId');
                try {
                    const paid = request('POST', '/reservations/' + id + '/payment', 'pay', token,
                        { paymentToken: 'tok_success' });
                    verify(paid, 'confirmed', r => r.status === 200 && r.json('status') === 'CONFIRMED' &&
                        r.json('reservationId') === id);
                } finally {
                    cancel(id, token, 'load');
                }
            }
        }
    }
    completed.add(1);
}

export function teardown({ ids, token, refreshToken }) {
    if (!token) return;
    try {
        if (mode === 'hot') {
            const mine = request('GET', '/reservations/me', 'mine', token, null, 'cleanup');
            verify(mine, 'single winner', r => r.status === 200 && r.json('totalElements') === 1 &&
                r.json('content.0.status') === 'PENDING');
            cancel(mine.json('content.0.reservationId'), token, 'cleanup');
        }
        const list = request('GET', seats, 'seats', null, null, 'cleanup');
        verify(list, 'all seats restored', r => {
            if (r.status !== 200) return false;
            const free = new Set(r.json().filter(s => s.status === 'AVAILABLE').map(s => s.id));
            return ids.slice(0, mode === 'hot' ? 1 : vus).every(id => free.has(id));
        });
    } finally {
        const logout = request('POST', '/auth/logout', 'logout', null, { refreshToken }, 'cleanup');
        verify(logout, 'logout', r => r.status === 204);
    }
}
