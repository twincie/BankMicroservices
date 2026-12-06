const root = document.querySelector('#root');
const node = (id) => document.getElementById(id);
const language = 'en-NG';
const dates = new Intl.DateTimeFormat(language, { dateStyle: 'medium', timeStyle: 'short', timeZone: 'Africa/Lagos' });
const descriptions = {
  TRANSFER: 'Internal transfer',
  SANDBOX_TOP_UP: 'Sandbox top-up',
  SANDBOX_WITHDRAWAL: 'Sandbox withdrawal',
  PAYSTACK_TOP_UP: 'Paystack test top-up'
};
const actions = {
  'top-up': ['Top up', 'Choose a funding method and enter a test amount.'],
  transfer: ['Send a transfer', 'Confirm the recipient account number and the amount to send.'],
  withdraw: ['Withdraw test funds', 'Simulate a withdrawal from your sandbox balance.'],
  statement: ['Download statement', 'Choose a date range to export the activity on your account.']
};

let renderNumber = 0;
const checkoutReference = new URL(location.href).searchParams.get('reference');
if (checkoutReference && /^fb-[0-9a-f-]{36}$/.test(checkoutReference)) {
  sessionStorage.setItem('bank.checkout.return', checkoutReference);
  history.replaceState(null, '', '/#/app');
}

function mount(...ids) {
  root.replaceChildren(...ids.map((id) => node(id).content.cloneNode(true)));
}

async function api(path, { body, method = body === undefined ? 'GET' : 'POST', key } = {}) {
  const headers = {};
  if (method === 'POST') headers['X-Bank-Request'] = '1';
  if (key) headers['Idempotency-Key'] = key;
  if (body !== undefined) headers['Content-Type'] = 'application/json';
  const response = await fetch(path, {
    method, headers, body: body === undefined ? undefined : JSON.stringify(body), credentials: 'same-origin'
  });
  if (!response.ok) {
    const detail = await response.json().catch(() => ({}));
    const error = new Error(detail.message || 'The request could not be completed. Try again.');
    error.status = response.status;
    throw error;
  }
  if (response.status === 204) return null;
  return response.headers.get('content-type')?.includes('text/csv') ? response.blob() : response.json();
}

function amountText(value) {
  const [units, cents] = value.split('.');
  return `₦${BigInt(units).toLocaleString(language)}.${cents}`;
}

function element(tag, text, className) {
  const item = document.createElement(tag);
  if (text) item.textContent = text;
  if (className) item.className = className;
  return item;
}

function renderAuth(signup) {
  mount('public-header', 'auth');
  const action = signup ? 'Open an account' : 'Sign in';
  document.title = `${action} | Fieldbank`;
  const panel = root.querySelector('.auth-panel');
  const form = node('auth-form');
  panel.querySelector('h1').textContent = action;
  panel.querySelector('.auth-intro').textContent = signup
    ? 'Create your NGN sandbox account to try Fieldbank.'
    : 'Enter your details to access your Fieldbank account.';
  const name = form.elements.fullName;
  name.required = signup;
  name.minLength = 2;
  name.closest('[data-name-field]').hidden = !signup;
  form.elements.password.autocomplete = signup ? 'new-password' : 'current-password';
  if (signup) form.elements.password.minLength = 12;
  node('password-hint').textContent = signup ? 'Use at least 12 characters.' : '';
  const submit = form.querySelector('button');
  submit.textContent = action;
  const link = element('a', signup ? 'Sign in' : 'Open an account');
  link.href = signup ? '#/login' : '#/signup';
  panel.querySelector('.auth-switch').append(signup ? 'Already have an account? ' : 'New to Fieldbank? ', link);

  form.addEventListener('submit', async (event) => {
    event.preventDefault();
    submit.disabled = true;
    const message = form.querySelector('.form-message');
    message.textContent = '';
    const { fullName, email, password } = Object.fromEntries(new FormData(form));
    try {
      await api(signup ? '/api/auth/signup' : '/api/auth/login', {
        body: signup ? { fullName, email, password } : { email, password }
      });
      if (form.isConnected) location.hash = '/app';
    } catch (error) {
      message.textContent = error.message;
    } finally {
      submit.disabled = false;
    }
  });
}

function transactionRow(posting) {
  const credit = posting.direction === 'CREDIT';
  const item = element('div', '', 'transaction');
  const symbol = element('span', credit ? '↙' : '↗', 'symbol');
  symbol.setAttribute('aria-hidden', 'true');
  const text = element('div');
  const when = dates.format(new Date(posting.postedAt));
  const details = posting.counterparty ? `${when} · ${posting.counterparty}` : when;
  text.append(element('strong', descriptions[posting.kind]), element('small', details));
  const value = element('strong', `${credit ? '+' : '−'}${amountText(posting.amount)}`, credit ? 'credit' : '');
  item.append(symbol, text, value);
  return item;
}

async function renderDashboard(version) {
  mount('dashboard');
  document.title = 'Account overview | Fieldbank';
  let customer;
  let account;
  let methods;
  let activeAction;
  const dialog = node('action-dialog');
  const form = node('action-form');
  const submit = form.querySelector('[type="submit"]');
  const formMessage = form.querySelector('.form-message');
  const portalMessage = node('portal-message');
  const more = node('more');
  const activity = node('activity-list');
  let ready = false;

  function announce(message, error = false) {
    portalMessage.toggleAttribute('data-error', error);
    portalMessage.textContent = message;
  }

  function handleFailure(error) {
    if (error.status === 401) {
      location.hash = '/login';
    } else {
      announce(error.message, true);
    }
  }

  async function updateAccount(append = false) {
    const query = append ? `?before=${encodeURIComponent(account.nextCursor)}` : '';
    const result = await api(`/api/account${query}`);
    if (version !== renderNumber) return;
    account = result;
    node('balance').textContent = amountText(result.balance);
    node('account-number').textContent = result.accountNumber;
    node('copy').disabled = false;
    root.querySelector('[data-move="transfer"]').disabled = false;
    root.querySelector('[data-move="top-up"]').disabled = !(result.sandboxFunding || methods.paystackTest);
    root.querySelector('[data-move="withdraw"]').disabled = !result.sandboxFunding;
    if (!append) activity.replaceChildren();
    if (!append && result.transactions.length === 0) {
      activity.append(element('p', 'New transactions will appear here.', 'empty'));
    } else {
      activity.append(...result.transactions.map(transactionRow));
    }
    more.hidden = !result.nextCursor;
    ready = true;
  }

  function open(action) {
    if (!ready) return;
    activeAction = action;
    form.reset();
    formMessage.textContent = '';
    const isStatement = action === 'statement';
    const isTransfer = action === 'transfer';
    const isTopUp = action === 'top-up';
    const showFundingChoice = isTopUp && methods.paystackTest && account.sandboxFunding;
    node('dialog-title').textContent = actions[action][0];
    node('dialog-intro').textContent = isTopUp && !showFundingChoice
      ? (methods.paystackTest ? 'Open Paystack test checkout to add test funds.' : 'Add simulated funds to your account.')
      : actions[action][1];
    node('destination-field').hidden = !isTransfer;
    form.elements.accountNumber.required = isTransfer;
    node('funding-field').hidden = !showFundingChoice;
    node('amount-field').hidden = isStatement;
    form.elements.amount.required = !isStatement;
    node('date-fields').hidden = !isStatement;
    form.elements.from.required = isStatement;
    form.elements.to.required = isStatement;
    if (isStatement) {
      const today = new Date().toISOString().slice(0, 10);
      form.elements.from.value = `${today.slice(0, 7)}-01`;
      form.elements.to.value = today;
    }
    submit.textContent = ['transfer', 'withdraw'].includes(action) ? actions[action][0] : isStatement ? 'Download CSV' : 'Continue';
    dialog.showModal();
  }

  async function verifyReturn(reference) {
    if (!reference) return;
    const status = await api(`/api/paystack/checkouts/${encodeURIComponent(reference)}/verify`, { method: 'POST' });
    if (status.status === 'credited') {
      sessionStorage.removeItem('bank.checkout.return');
      sessionStorage.removeItem(`bank.checkout.${customer.id}`);
      await updateAccount();
      announce('Your Paystack test payment was verified and credited.');
    } else {
      announce('Your Paystack test payment is awaiting confirmation.');
      const retry = element('button', 'Check again', 'button outline verify-button');
      retry.type = 'button';
      retry.addEventListener('click', async () => {
        retry.disabled = true;
        try {
          await verifyReturn(reference);
        } catch (error) {
          handleFailure(error);
        }
      });
      portalMessage.append(' ', retry);
    }
  }

  node('logout').addEventListener('click', async (event) => {
    const button = event.currentTarget;
    button.disabled = true;
    try {
      await api('/api/auth/logout', { method: 'POST' });
      if (button.isConnected) location.hash = '/login';
    } catch (error) {
      handleFailure(error);
    } finally {
      button.disabled = false;
    }
  });
  node('copy').addEventListener('click', async () => {
    try {
      await navigator.clipboard.writeText(account.accountNumber);
      announce('Account number copied.');
    } catch {
      announce('Select the account number and copy it from the balance card.', true);
    }
  });
  more.addEventListener('click', async () => {
    more.disabled = true;
    try {
      await updateAccount(true);
    } catch (error) {
      handleFailure(error);
    } finally {
      more.disabled = false;
    }
  });
  node('statement').addEventListener('click', () => open('statement'));
  root.querySelectorAll('[data-move]').forEach((button) => button.addEventListener('click', () => open(button.dataset.move)));
  dialog.querySelector('.dialog-close').addEventListener('click', () => {
    if (!submit.disabled) dialog.close();
  });
  dialog.addEventListener('cancel', (event) => {
    if (submit.disabled) event.preventDefault();
  });

  form.addEventListener('submit', async (event) => {
    event.preventDefault();
    submit.disabled = true;
    formMessage.textContent = '';
    try {
      const { amount, accountNumber, method, from, to } = Object.fromEntries(new FormData(form));
      if (activeAction === 'statement') {
        const blob = await api(`/api/statement?${new URLSearchParams({ from, to })}`);
        const url = URL.createObjectURL(blob);
        const link = element('a');
        link.href = url;
        link.download = `fieldbank-${from}-to-${to}.csv`;
        link.click();
        setTimeout(() => URL.revokeObjectURL(url), 10_000);
        dialog.close();
        return;
      }
      const checkout = activeAction === 'top-up' && methods.paystackTest && (!account.sandboxFunding || method === 'paystack');
      const payload = { amount, ...(activeAction === 'transfer' ? { accountNumber } : {}) };
      const target = checkout ? '/api/paystack/checkouts' : `/api/movements/${activeAction}`;
      const storageKey = `bank.request.${customer.id}.${target}`;
      const fingerprint = JSON.stringify(payload);
      const previous = JSON.parse(sessionStorage.getItem(storageKey) || 'null');
      const key = previous?.fingerprint === fingerprint ? previous.key : crypto.randomUUID();
      sessionStorage.setItem(storageKey, JSON.stringify({ fingerprint, key }));
      const result = await api(target, { body: payload, key });
      sessionStorage.removeItem(storageKey);
      if (checkout) {
        sessionStorage.setItem(`bank.checkout.${customer.id}`, result.reference);
        location.assign(result.authorizationUrl);
      } else {
        dialog.close();
        announce(`Transaction posted · ${result.reference}`);
        try {
          await updateAccount();
        } catch (error) {
          handleFailure(error);
        }
      }
    } catch (error) {
      if (error.status === 401) {
        location.hash = '/login';
      } else {
        formMessage.textContent = error.message;
      }
    } finally {
      submit.disabled = false;
    }
  });

  try {
    [customer, methods] = await Promise.all([api('/api/me'), api('/api/funding')]);
    if (version !== renderNumber) return;
    node('greeting').textContent = `Hello, ${customer.fullName.split(/\s+/)[0]}.`;
    await updateAccount();
    if (version !== renderNumber) return;
    const returned = sessionStorage.getItem('bank.checkout.return');
    const own = sessionStorage.getItem(`bank.checkout.${customer.id}`);
    if (returned) sessionStorage.removeItem('bank.checkout.return');
    if (methods.paystackTest) await verifyReturn(own || returned);
  } catch (error) {
    if (version === renderNumber) handleFailure(error);
  }
}

function render() {
  if (location.hash === '#main') {
    const main = node('main');
    main?.setAttribute('tabindex', '-1');
    main?.focus();
    return;
  }
  const version = ++renderNumber;
  switch (location.hash) {
    case '#/signup': renderAuth(true); break;
    case '#/login': renderAuth(false); break;
    case '#/app': renderDashboard(version); break;
    default:
      mount('public-header', 'landing');
      document.title = 'Fieldbank | Digital banking';
      if (location.hash === '#features') {
        requestAnimationFrame(() => node('features')?.scrollIntoView());
        return;
      }
  }
  window.scrollTo(0, 0);
}

window.addEventListener('hashchange', render);
render();
