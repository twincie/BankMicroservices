import assert from 'node:assert/strict';
import { randomUUID } from 'node:crypto';

const base = process.env.BANK_TEST_URL || 'http://127.0.0.1:8088';

async function call(path, { cookie, method, body, key, expect = 200, headers = {} } = {}) {
  const requestMethod = method || (body === undefined ? 'GET' : 'POST');
  const response = await fetch(new URL(path, base), {
    method: requestMethod,
    headers: {
      ...(requestMethod === 'POST' ? { 'X-Bank-Request': '1' } : {}),
      ...(cookie ? { Cookie: cookie } : {}),
      ...(key ? { 'Idempotency-Key': key } : {}),
      ...(body === undefined ? {} : { 'Content-Type': 'application/json' }),
      ...headers
    },
    body: body === undefined ? undefined : JSON.stringify(body)
  });
  const text = await response.text();
  assert.equal(response.status, expect, `${requestMethod} ${path}: ${text}`);
  const value = response.headers.get('content-type')?.includes('json') && text ? JSON.parse(text) : text;
  return { value, headers: response.headers };
}

async function signup(name) {
  const email = `bank-smoke-${randomUUID()}@example.test`;
  const password = `Smoke-test-${randomUUID()}`;
  const { headers } = await call('/api/auth/signup', { body: { fullName: name, email, password }, expect: 201 });
  const raw = headers.get('set-cookie');
  assert.match(raw, /HttpOnly/i);
  assert.match(raw, /SameSite=Strict/i);
  return { email, password, cookie: raw.split(';')[0] };
}

function move(cookie, type, amount, options = {}) {
  const { accountNumber, key = randomUUID(), expect = 200 } = options;
  return call(`/api/movements/${type}`, {
    cookie, body: { amount, ...(accountNumber ? { accountNumber } : {}) }, key, expect
  });
}

const account = async (cookie, query = '') => (await call(`/api/account${query}`, { cookie })).value;
const home = await call('/');
assert.match(home.value, /Fieldbank/);
assert.match(home.headers.get('content-security-policy'), /frame-ancestors 'none'/);
await call('/assets/bank.js');
await call('/assets/bank.css');
assert.equal((await call('/actuator/health')).value.status, 'UP');
await call('/api/account', { expect: 401 });
await call('/api/auth/logout', { method: 'POST', headers: { 'X-Bank-Request': '0' }, expect: 403 });

const alice = await signup('Demo Alice');
const bob = await signup('Demo Bob');
await call('/api/auth/signup', { body: { fullName: 'Duplicate', email: alice.email, password: alice.password }, expect: 409 });
await call('/api/auth/login', { body: { email: alice.email, password: 'incorrect-password' }, expect: 401 });

const aliceStart = await account(alice.cookie);
const bobStart = await account(bob.cookie);
assert.equal(aliceStart.balance, '0.00');
assert.match(bobStart.accountNumber, /^9\d{9}$/);
assert.equal((await call('/api/me', { cookie: alice.cookie })).value.email, alice.email);

await move(alice.cookie, 'top-up', '-1.00', { expect: 400 });
await move(alice.cookie, 'top-up', '1.001', { expect: 400 });
await move(alice.cookie, 'top-up', '1000000.01', { expect: 400 });
await move(alice.cookie, 'transfer', '1.00', { accountNumber: aliceStart.accountNumber, expect: 400 });
await move(alice.cookie, 'transfer', '1.00', { accountNumber: '9999999999', expect: 404 });
await move(alice.cookie, 'transfer', '1.00', { accountNumber: bobStart.accountNumber, expect: 409 });

const key = randomUUID();
const topups = await Promise.all([
  move(alice.cookie, 'top-up', '1250.25', { key }),
  move(alice.cookie, 'top-up', '1250.25', { key })
]);
assert.equal(topups[0].value.reference, topups[1].value.reference);
await move(alice.cookie, 'top-up', '1250.26', { key, expect: 409 });
assert.equal((await account(alice.cookie)).balance, '1250.25');

const transfer = await move(alice.cookie, 'transfer', '250.10', { accountNumber: bobStart.accountNumber });
assert.equal(transfer.value.direction, 'DEBIT');
assert.equal((await account(alice.cookie)).balance, '1000.15');
const incoming = await account(bob.cookie);
assert.equal(incoming.balance, '250.10');
assert.equal(incoming.transactions[0].reference, transfer.value.reference);
assert.equal(incoming.transactions[0].direction, 'CREDIT');
assert.equal(incoming.transactions[0].counterparty, aliceStart.accountNumber);

const withdrawals = await Promise.all(Array.from({ length: 2 }, () => fetch(new URL('/api/movements/withdraw', base), {
  method: 'POST',
  headers: {
    Cookie: alice.cookie, 'X-Bank-Request': '1', 'Content-Type': 'application/json', 'Idempotency-Key': randomUUID()
  },
  body: JSON.stringify({ amount: '750.00' })
})));
assert.deepEqual(withdrawals.map((response) => response.status).sort(), [200, 409]);
assert.equal((await account(alice.cookie)).balance, '250.15');
assert.equal((await account(bob.cookie)).transactions.length, 1);

for (let count = 0; count < 21; count++) {
  await move(bob.cookie, 'top-up', '0.01');
}
const firstPage = await account(bob.cookie);
assert.equal(firstPage.balance, '250.31');
assert.equal(firstPage.transactions.length, 20);
assert.ok(firstPage.nextCursor);
const secondPage = await account(bob.cookie, `?before=${firstPage.nextCursor}`);
assert.equal(secondPage.transactions.length, 2);
assert.equal(secondPage.nextCursor, null);
assert.equal(new Set([...firstPage.transactions, ...secondPage.transactions].map(({ reference }) => reference)).size, 22);

const today = new Date().toISOString().slice(0, 10);
const statement = await call(`/api/statement?from=${today}&to=${today}`, { cookie: alice.cookie });
assert.match(statement.headers.get('content-disposition'), /attachment/);
assert.match(statement.value, /SANDBOX_WITHDRAWAL,DEBIT,750.00,NGN/);
assert.match(statement.value, /TRANSFER,DEBIT,250.10,NGN/);
assert.doesNotMatch(statement.value, /CREDIT,0.01,NGN/);
await call('/api/statement?from=2020-01-01&to=2025-01-01', { cookie: alice.cookie, expect: 400 });

const funding = await call('/api/funding', { cookie: alice.cookie });
if (!funding.value.paystackTest) {
  await call('/api/paystack/checkouts', {
    cookie: alice.cookie, body: { amount: '100.00' }, key: randomUUID(), expect: 404
  });
  await call('/api/paystack/webhook', { body: { event: 'charge.success' }, expect: 404 });
}
await call('/api/auth/logout', { method: 'POST', cookie: alice.cookie, expect: 204 });
await call('/api/me', { cookie: alice.cookie, expect: 401 });
const login = await call('/api/auth/login', { body: { email: alice.email, password: alice.password } });
const signedIn = login.headers.get('set-cookie').split(';')[0];
assert.equal((await account(signedIn)).balance, '250.15');

console.log('Passed: website, authentication, account isolation, money validation, idempotency, concurrent withdrawals, history, CSV, and session revocation.');
