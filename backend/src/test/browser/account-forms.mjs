import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { createHash, randomBytes } from 'node:crypto';
import { readFile, writeFile, readdir } from 'node:fs/promises';
import { join } from 'node:path';

const [origin, devToolsPort, directory, phase] = process.argv.slice(2);
const [page] = await (await fetch(`http://127.0.0.1:${devToolsPort}/json/list`)).json();
const socket = new WebSocket(page.webSocketDebuggerUrl);
await new Promise((resolve, reject) => {
  socket.onopen = resolve;
  socket.onerror = () => reject(Error('Could not connect to Chrome DevTools'));
});

let sequence = 0;
const commands = new Map();
const requests = [];
const latestRequest = new Map();
const requestChains = new Map();
const wireHeaderChains = new Map();
const consoleErrors = [];
const header = (headers, name) =>
  Object.entries(headers).find(([key]) => key.toLowerCase() === name)?.[1];
const protectedPages = new Set(['/profile', '/forgot-password', '/reset-password', '/profile/email/confirm']);

function appendToChain(chains, id, value) {
  if (!chains.has(id)) chains.set(id, []);
  chains.get(id).push(value);
}

const wireHeaders = request => wireHeaderChains.get(request.id)?.[request.index];

socket.onmessage = ({ data }) => {
  const message = JSON.parse(data);
  const event = message.params;
  if (message.method === 'Network.requestWillBeSent') {
    const previous = latestRequest.get(event.requestId);
    if (previous && event.redirectResponse) previous.status = event.redirectResponse.status;
    const source = new URL(event.documentURL || origin);
    const destination = new URL(event.request.url);
    const request = {
      id: event.requestId,
      index: requestChains.get(event.requestId)?.length ?? 0,
      path: destination.pathname,
      targetOrigin: destination.origin,
      method: event.request.method,
      resourceType: event.type,
      sourcePath: source.pathname,
      tokenPage: source.searchParams.has('token'),
    };
    requests.push(request);
    appendToChain(requestChains, event.requestId, request);
    latestRequest.set(event.requestId, request);
  }
  if (message.method === 'Network.requestWillBeSentExtraInfo') {
    appendToChain(wireHeaderChains, event.requestId, {
      referrerPresent: header(event.headers, 'referer') !== undefined,
      origin: header(event.headers, 'origin'),
      site: header(event.headers, 'sec-fetch-site'),
    });
  }
  if (message.method === 'Network.responseReceived') {
    const request = latestRequest.get(event.requestId);
    if (request) {
      request.status = event.response.status;
      request.policy = header(event.response.headers, 'referrer-policy');
      request.cache = header(event.response.headers, 'cache-control');
    }
  }
  if (message.method === 'Runtime.exceptionThrown') consoleErrors.push(true);
  commands.get(message.id)?.(message);
  commands.delete(message.id);
};

function cdp(method, params = {}) {
  return new Promise((resolve, reject) => {
    const id = ++sequence;
    commands.set(id, response => response.error
      ? reject(Error(`Chrome DevTools command failed: ${method}`)) : resolve(response.result));
    socket.send(JSON.stringify({ id, method, params }));
  });
}

async function evaluate(expression, byValue = true) {
  const result = await cdp('Runtime.evaluate', { expression, returnByValue: byValue, awaitPromise: true });
  if (result.exceptionDetails) throw Error('Browser expression failed');
  return byValue ? result.result.value : result.result.objectId;
}

async function wait(predicate, label) {
  for (let attempt = 0; attempt < 100; attempt++) {
    if (await predicate()) return;
    await new Promise(resolve => setTimeout(resolve, 100));
  }
  throw Error(`Timed out waiting for ${label}`);
}

const visible = selector => wait(
  async () => {
    try {
      return await evaluate(`Boolean(document.querySelector(${JSON.stringify(selector)}))`);
    } catch {
      return false;
    }
  },
  selector,
);

async function navigate(path, selector, expected = 200) {
  const offset = requests.length;
  await cdp('Page.navigate', { url: origin + path });
  const pathname = new URL(path, origin).pathname;
  await wait(() => requests.slice(offset).some(row => row.path === pathname && row.status === expected),
    `GET ${pathname} response ${expected}`);
  if (selector) await visible(selector);
  if (protectedPages.has(pathname)) {
    const response = requests.slice(offset).find(row => row.path === pathname && row.status === expected);
    assert.equal(response.policy, 'no-referrer');
    assert.match(response.cache ?? '', /no-store/);
  }
}

async function submit(path, selector, fields, expected, { privateForm = false, csrf = 'valid' } = {}) {
  await visible(selector);
  // Older migration-test builds have no confirmation control.
  if (path === '/register' && fields.confirmation === undefined
    && await evaluate("Boolean(document.querySelector('#auth-confirmation'))")) {
    fields = { ...fields, confirmation: fields.password };
  }
  const offset = requests.length;
  const hasCsrf = await evaluate(`(() => {
    const form = document.querySelector(${JSON.stringify(selector)});
    for (const [name, value] of Object.entries(${JSON.stringify(fields)})) form.elements.namedItem(name).value = value;
    if (${csrf === 'missing'}) form.elements.namedItem('_csrf').remove();
    if (${csrf === 'invalid'}) form.elements.namedItem('_csrf').value = 'invalid-fixture';
    const hasCsrf = Boolean(form.elements.namedItem('_csrf')?.value);
    form.requestSubmit();
    return hasCsrf;
  })()`);
  assert.equal(hasCsrf, csrf !== 'missing');
  const request = () => requests.slice(offset).find(row => row.method === 'POST' && row.path === path);
  await wait(() => request()?.status !== undefined, `POST ${path} response`);
  assert.equal(request().status, expected, `POST ${path}`);
  if (privateForm) {
    await wait(() => wireHeaders(request()), `wire headers for ${path}`);
    assert.equal(wireHeaders(request()).origin, 'null');
    assert.equal(wireHeaders(request()).site, 'same-origin');
    assert.equal(wireHeaders(request()).referrerPresent, false);
    console.log(`POST ${path} | no-referrer | Origin null | CSRF ${csrf} | ${expected}`);
  }
}

async function mailLink(kind) {
  let link;
  if (process.env.TEST_MAILPIT_ORIGIN) {
    const inbox = process.env.TEST_MAILPIT_ORIGIN;
    const subject = kind === 'confirm'
      ? 'Confirm your Cloud Storage email change' : 'Redefina sua senha do Cloud Storage';
    await wait(async () => {
      const listing = await fetch(inbox + '/api/v1/messages').then(response => response.json());
      const email = listing.messages.find(item => item.Subject === subject);
      if (!email) return false;
      const message = await fetch(inbox + '/api/v1/message/' + email.ID).then(response => response.json());
      link = message.Text.split(/\r?\n/).find(line => line.startsWith(origin + '/'));
      return Boolean(link);
    }, `Mailpit ${kind} email`);
  } else {
    await wait(async () => {
      try {
        link = await readFile(join(directory, kind), 'utf8');
        return true;
      } catch (error) {
        if (error.code !== 'ENOENT') throw error;
        return false;
      }
    }, `local ${kind} email`);
  }
  const url = new URL(link);
  assert.equal(url.origin, origin);
  return url.pathname + url.search;
}

async function account() {
  return evaluate("fetch('/api/users/me').then(response => response.json())");
}

async function signIn(email, password, success = true) {
  await navigate('/login', '#auth-form');
  await submit('/login', '#auth-form', { email, password }, success ? 302 : 401);
  if (success) await visible('#user-email');
}

async function independentSession(email, password) {
  const csrf = await fetch(origin + '/api/auth/csrf');
  const cookie = csrf.headers.getSetCookie()[0].split(';', 1)[0];
  const { token } = await csrf.json();
  const login = await fetch(origin + '/api/auth/login', {
    method: 'POST',
    headers: { Cookie: cookie, 'X-CSRF-TOKEN': token, 'Content-Type': 'application/json' },
    body: JSON.stringify({ email, password }),
  });
  assert.equal(login.status, 200);
  return login.headers.getSetCookie()[0].split(';', 1)[0];
}

async function assertRevoked(cookie) {
  assert.equal((await fetch(origin + '/api/users/me', { headers: { Cookie: cookie } })).status, 401);
}

async function api(path, expected, method = 'GET', body = null, etag = null) {
  const response = await evaluate(`(async () => {
    const method = ${JSON.stringify(method)};
    const body = ${JSON.stringify(body)};
    const headers = {};
    if (method !== 'GET') headers['X-CSRF-TOKEN'] = (await fetch('/api/auth/csrf').then(r => r.json())).token;
    const etag = ${JSON.stringify(etag)};
    if (etag) headers['If-Match'] = etag;
    let data;
    if (body?.fixture) {
      data = new FormData();
      data.append('file', new Blob([body.fixture]), 'revision.txt');
    } else if (body) {
      headers['Content-Type'] = 'application/json';
      data = JSON.stringify(body);
    }
    const r = await fetch(${JSON.stringify(path)}, { method, headers, body: data });
    return { status: r.status, etag: r.headers.get('etag'),
      data: r.ok && r.headers.get('content-type')?.includes('json') ? await r.json() : null };
  })()`);
  assert.equal(response.status, expected, `${method} ${path}`);
  return response;
}

async function digestUrl(path) {
  return evaluate(`(async () => {
    const r = await fetch(${JSON.stringify(path)});
    if (!r.ok) return null;
    return Array.from(new Uint8Array(await crypto.subtle.digest('SHA-256', await r.arrayBuffer())),
      byte => byte.toString(16).padStart(2, '0')).join('');
  })()`);
}

async function verifyServerPages(child) {
  for (const width of [1440, 1024, 768, 390]) {
    await cdp('Emulation.setDeviceMetricsOverride', {
      width, height: 900, deviceScaleFactor: 1, mobile: false,
    });
    for (const [path, selector] of [['/folders/' + child, '#breadcrumbs'], ['/profile', '#display-name']]) {
      await navigate(path, selector);
      assert.ok(await evaluate('document.documentElement.scrollWidth <= innerWidth + 1'),
        `No horizontal page overflow at ${width}px on ${path}`);
    }
  }
  await cdp('Emulation.clearDeviceMetricsOverride');

  await verifyWithoutScripts([
    ['/folders/' + child, ['#breadcrumbs a', '#file-table-body a[href$="/download"]']],
    ['/profile', ['#display-name', 'nav.language-switch a']],
  ]);
  console.log('PASS: script-disabled folder and profile rendering, and layouts at 1440/1024/768/390 px');
}

async function verifyWithoutScripts(pages) {
  await cdp('Emulation.setScriptExecutionDisabled', { value: true });
  try {
    for (const [path, selectors] of pages) {
      await navigate(path);
      for (const selector of selectors) {
        await wait(async () => {
          try {
            const { root } = await cdp('DOM.getDocument');
            const { nodeId } = await cdp('DOM.querySelector', { nodeId: root.nodeId, selector });
            return nodeId !== 0;
          } catch {
            return false;
          }
        }, `server-rendered ${selector} with scripts disabled`);
      }
    }
  } finally {
    await cdp('Emulation.setScriptExecutionDisabled', { value: false });
  }
}

async function verifyWorkspaceNavigation(child) {
  const folder = '/folders/' + child;
  await navigate('/files', '#app-view');
  await navigate(folder, '#file-table-body tr');
  const history = await cdp('Page.getNavigationHistory');
  for (const offset of [-1, 0]) {
    const entry = history.entries[history.currentIndex + offset];
    const path = offset === -1 ? '/files' : folder;
    assert.equal(new URL(entry.url).pathname, path);
    await cdp('Page.navigateToHistoryEntry', { entryId: entry.id });
    await wait(async () => {
      try {
        return await evaluate(`location.pathname === ${JSON.stringify(path)} && Boolean(document.querySelector('#breadcrumbs'))`);
      } catch {
        return false;
      }
    }, 'workspace history navigation');
  }

  await wait(() => evaluate(`(() => {
    const search = document.querySelector('#search-input');
    const row = document.querySelector('#file-table-body tr');
    search.value = 'no-matching-filename';
    search.dispatchEvent(new Event('input', { bubbles: true }));
    return row.hidden;
  })()`), 'workspace search module initialization');
  console.log('PASS: workspace back and forward navigation and localized client-side search');
}

async function verifyData(state) {
  assert.equal((await account()).id, state.id);
  const { data } = await api('/api/folders/' + state.child + '/contents', 200);
  assert.ok(data.files.some(row => row.id === state.fileId && row.name === 'verified.bin'));
  for (const [n, hash] of state.hashes.entries()) {
    assert.equal(await digestUrl(`/api/files/${state.fileId}/versions/${n + 1}/download`), hash);
  }
  assert.equal(await digestUrl(`/api/files/${state.fileId}/download`), state.hashes[0]);
}

try {
  await cdp('Network.enable', { maxPostDataSize: 0 });
  await cdp('Network.setCacheDisabled', { cacheDisabled: true });
  await cdp('Runtime.enable');
  if (['restart', 'container-restart', 'upgrade-check'].includes(phase)) {
    const state = JSON.parse(await readFile(join(directory, 'restart-fixture'), 'utf8'));
    await navigate("/login", "#auth-form");
    assert.equal(await evaluate("fetch('/api/users/me').then(r => r.status)"), 401);
    await signIn(state.email, state.password);
    await verifyData(state);
    if (phase === 'restart' || phase === 'container-restart') {
      const rootFile = (await api('/api/files', 200)).data.find(row => row.name === 'browser-fixture.bin');
      assert.ok(rootFile, 'second uploaded object persisted');
      assert.equal(await digestUrl('/api/files/' + rootFile.id + '/download'), state.hashes[0]);
      await navigate('/profile', '#display-name');
      assert.equal(await evaluate("document.querySelector('#display-name').value"), 'Browser regression fixture');
      await navigate(state.consumedReset, '[role="alert"]', 400);
      console.log('PASS: full process restart preserved profile, nested files, four checksums, and consumed reset state');
    } else {
      console.log('PASS: populated upgrade preserved sign-in, account ID, folder, and all revision checksums');
    }
  } else {
    const email = 'native-browser@example.test';
    const newEmail = 'changed-browser@example.test';
    const original = randomBytes(24).toString('hex');
    const changed = randomBytes(24).toString('hex');
    const recovered = randomBytes(24).toString('hex');

    if (phase !== 'upgrade-seed') {
      await navigate('/files', null, 302);
      await visible('#auth-form');
      await verifyWithoutScripts([
        ['/login', ['#auth-form', 'nav.language-switch']],
        ['/register', ['#auth-confirmation', 'a.recovery-link']],
        ['/forgot-password', ['#recovery-email', 'nav.language-switch']],
      ]);
      console.log('PASS: script-disabled login, registration and recovery views');
      for (const csrf of ['missing', 'invalid']) {
        await navigate('/register?lang=pt-BR', '#auth-confirmation');
        await submit('/register', '#auth-form', { email, password: original }, 403, {csrf});
        await visible('main.recovery-panel h1');
        assert.equal(await evaluate("document.contentType"), 'text/html');
      }
      await navigate('/register?lang=pt-BR', '#auth-confirmation');
      await submit('/register', '#auth-form', { email, password: original, confirmation: changed }, 400);
      await visible('[role="alert"]');
      assert.ok(await evaluate("document.body.innerText.includes('As senhas não coincidem.')"));
      assert.equal(await evaluate("document.querySelector('#auth-password').value"), '');
    }
    await navigate('/register?lang=pt-BR', '#auth-form');
    await submit('/register', '#auth-form', { email, password: original }, 302);
    await visible('#user-email');
    const id = (await account()).id;
    assert.ok(id);
    const objectId = await evaluate("document.querySelector('#file-input')", false);
    await cdp('DOM.setFileInputFiles', { objectId, files: [join(directory, 'browser-fixture.bin')] });
    let file;
    await wait(async () => {
      file = await evaluate("fetch('/api/files').then(r => r.json()).then(files => files[0] ?? null)");
      return Boolean(file);
    }, 'browser upload');
    const checksum = createHash('sha256').update(await readFile(join(directory, 'browser-fixture.bin'))).digest('hex');
    assert.equal(file.sha256, checksum);
    const root = (await api('/api/folders', 201, 'POST', {name: 'Regression root'})).data.id;
    const child = (await api('/api/folders', 201, 'POST', {name: 'Regression child', parentId: root})).data.id;
    await api('/api/files/' + file.id, 200, 'PATCH', {name: 'verified.bin', folderId: child});
    const versions = '/api/files/' + file.id + '/versions';
    const hashes = [checksum];
    let etag = (await api(versions, 200)).etag;
    for (const fixture of ['revision 2', 'revision 3']) {
      etag = (await api(versions, 201, 'POST', {fixture}, etag)).etag;
      hashes.push(createHash('sha256').update(fixture).digest('hex'));
    }
    await api(versions + '/1/restore', 201, 'POST', null, etag);
    hashes.push(checksum);
    let storedHashes;
    if (process.env.TEST_STORAGE_CONTAINER_ID) {
      const check = spawnSync('docker', ['exec', process.env.TEST_STORAGE_CONTAINER_ID,
        'sh', '-c', 'sha256sum /app/storage/*'], { encoding: 'utf8', timeout: 10000 });
      assert.equal(check.status, 0, 'hashing disposable container storage');
      storedHashes = check.stdout.trim().split('\n').map(line => line.split(' ')[0]);
    } else {
      storedHashes = await Promise.all((await readdir(join(directory, 'storage'), {withFileTypes: true}))
        .filter(entry => entry.isFile()).map(async entry =>
          createHash('sha256').update(await readFile(join(directory, 'storage', entry.name))).digest('hex')));
    }
    assert.ok(hashes.every(hash => storedHashes.includes(hash)));
    if (phase === 'upgrade-seed') {
      await writeFile(join(directory, 'restart-fixture'), JSON.stringify({
        id, fileId: file.id, child, hashes, email, password: original,
      }), {mode: 0o600});
      console.log('PASS: prior application populated account, nested folder and revision fixture');
    } else {



      await navigate('/profile?lang=en', '#display-name');
      const privateForm = { privateForm: true };
      await submit('/profile', 'form[action="/profile"]', { displayName: 'Browser regression fixture' }, 302, privateForm);
      await visible('#display-name');
      assert.equal(await evaluate("document.querySelector('#display-name').value"), 'Browser regression fixture');
      assert.equal((await account()).id, id);
      await submit('/profile', 'form[action="/profile"]', { displayName: 'Must not persist' }, 403,
        { privateForm: true, csrf: 'missing' });
      await navigate('/profile', '#display-name');
      await submit('/profile', 'form[action="/profile"]', { displayName: 'Must not persist' }, 403,
        { privateForm: true, csrf: 'invalid' });
      await navigate('/profile', '#display-name');
      assert.equal(await evaluate("document.querySelector('#display-name').value"), 'Browser regression fixture');
      await submit('/profile/email', 'form[action="/profile/email"]', { newEmail, currentPassword: recovered }, 400, privateForm);
      await submit('/profile/email', 'form[action="/profile/email"]', { newEmail, currentPassword: original }, 302, privateForm);
      await visible('#display-name');
      assert.equal((await account()).email, email);
      const confirmation = await mailLink('confirm');
      await navigate(confirmation, 'input[name="confirmationId"]');
      await submit('/profile/email/confirm', 'form[action="/profile/email/confirm"]', {}, 302, privateForm);
      await visible('#auth-form');
      await signIn(email, original, false);
      await signIn(newEmail, original);
      assert.equal((await account()).id, id);

      const oldPasswordSession = await independentSession(newEmail, original);
      await navigate('/profile', '#password-current');
      await submit('/profile/password', 'form[action="/profile/password"]', {
        currentPassword: original, newPassword: changed, confirmation: changed,
      }, 302, privateForm);
      await visible('#auth-form');
      await assertRevoked(oldPasswordSession);
      await signIn(newEmail, original, false);
      await signIn(newEmail, changed);

      const oldRecoverySession = await independentSession(newEmail, changed);
      await submit('/logout', 'form[action="/logout"]', {}, 302);
      await navigate('/register?lang=pt-BR', '#auth-confirmation');
      await submit('/register', '#auth-form', {
        email: newEmail.toUpperCase(), password: changed,
      }, 409);
      await visible('[role="alert"]');
      assert.ok(await evaluate("document.body.innerText.includes('Se você já tem uma conta')"));
      const recoveryLink = await evaluate("document.querySelector('.recovery-link').getAttribute('href')");
      assert.equal(recoveryLink, '/forgot-password');
      await navigate(recoveryLink, '#recovery-email');
      console.log('PASS: localized native registration validation and duplicate recovery navigation');
      assert.equal(await evaluate('document.documentElement.lang'), 'pt-BR');
      await submit('/forgot-password', 'form[action="/forgot-password"]', { email: newEmail }, 302, privateForm);
      const reset = await mailLink('reset');
      await navigate(reset, '#new-password');
      await submit('/reset-password', 'form[action="/reset-password"]', {
        password: recovered, confirmation: recovered,
      }, 302, privateForm);
      await visible('#auth-form');
      await assertRevoked(oldRecoverySession);
      await navigate(reset, '[role="alert"]', 400);
      await signIn(newEmail, changed, false);
      await signIn(newEmail, recovered);
      assert.equal((await account()).id, id);
      const downloaded = await evaluate(`(async () => {
        const response = await fetch('/api/files/' + ${JSON.stringify(file.id)} + '/download');
        if (!response.ok) return null;
        const hash = await crypto.subtle.digest('SHA-256', await response.arrayBuffer());
        return Array.from(new Uint8Array(hash), byte => byte.toString(16).padStart(2, '0')).join('');
      })()`);
      assert.equal(downloaded, checksum);

      const clientDownload = join(directory, 'client-download.bin');
      const client = spawnSync('java', ['-cp', join(directory, 'cli'), 'DocsClient', origin], {
        input: ['1', newEmail, recovered, '3', file.id, clientDownload, '1', join(directory, 'browser-fixture.bin'), '', '14', ''].join('\n'),
        timeout: 20000,
      });
      assert.equal(client.status, 0, 'Java client exited normally');
      assert.equal(createHash('sha256').update(await readFile(clientDownload)).digest('hex'), checksum);
      const cliFile = (await api('/api/files', 200)).data.find(row => row.name === 'browser-fixture.bin');
      assert.ok(cliFile, 'Java upload appears in the browser account');
      assert.equal(await digestUrl('/api/files/' + cliFile.id + '/download'), checksum);


      // CDP attributes some top-level navigations to the previous document. Check the
      // native form navigation headers separately in submit(), and subresources here.
      const sensitiveRequests = requests.filter(row => row.tokenPage && protectedPages.has(row.sourcePath)
        && row.resourceType !== 'Document');
      for (const sourcePath of ['/reset-password', '/profile/email/confirm']) {
        assert.ok(sensitiveRequests.some(row => row.path === '/assets/styles.css' && row.sourcePath === sourcePath),
          `Observed a stylesheet request from ${sourcePath}`);
      }
      for (const row of sensitiveRequests) {
        assert.equal(row.targetOrigin, origin, `${row.sourcePath} makes only first-party requests`);
        await wait(() => wireHeaders(row), `wire headers for ${row.resourceType} from ${row.sourcePath}`);
        assert.equal(wireHeaders(row).referrerPresent, false, `${row.sourcePath} omits Referer for ${row.resourceType}`);
      }
      const state = {id, fileId: file.id, child, hashes, email: newEmail, password: recovered, consumedReset: reset};
      await verifyData(state);
      const samples = [
        ['/api/files', 'listing'], ['/folders/' + child, 'folder'], ['/profile', 'profile'],
        ['/api/files/' + file.id, 'metadata'],
      ];
      for (const [path, label] of samples) {
        const latency = [];
        for (let i = 0; i < 5; i++) {
          const began = performance.now();
          await api(path, 200);
          latency.push(performance.now() - began);
        }
        console.log(`Local ${label}, n=5, max ${Math.max(...latency).toFixed(0)} ms`);
      }
      await verifyServerPages(child);
      await verifyWorkspaceNavigation(child);
      await navigate('/task5-nonexistent', 'main h1', 404);
      assert.ok(await evaluate("document.querySelector('main h1').textContent.trim().length > 0"));
      assert.equal(await evaluate("document.contentType"), 'text/html');
      await navigate('/files', '#app-view');
      assert.ok(requests.some(row => row.path === '/assets/styles.css' && row.status === 200));
      assert.ok(requests.some(row => row.path === '/assets/workspace-api.js' && row.status === 200));
      console.log('PASS: browser HTML 404 and workspace assets');
      await api('/assets/task3-not-found.css', 404);
      await api('/api/files', 415, 'POST', {});
      for (const suffix of ['b', 'c']) {
        await submit('/logout', 'form[action="/logout"]', {}, 302);
        const otherEmail = `readiness-${suffix}@example.test`;
        const otherPassword = randomBytes(24).toString('hex');
        if (suffix === 'c') {
          const cliRegistration = spawnSync('java', ['-cp', join(directory, 'cli'), 'DocsClient', origin], {
            input: ['2', otherEmail, otherPassword, '14', ''].join('\n'),
            timeout: 20000,
          });
          assert.equal(cliRegistration.status, 0, 'Java registration client exited normally');
          await signIn(otherEmail, otherPassword);
        } else {
          await navigate('/register', '#auth-form');
          await submit('/register', '#auth-form', {email: otherEmail, password: otherPassword}, 302);
          await visible('#user-email');
        }
        assert.notEqual((await account()).id, id);
        await api('/api/files/' + file.id + '/download', 404);
        await api(versions + '/1/download', 404);
        await api('/api/folders/' + child + '/contents', 404);
      }
      await writeFile(join(directory, 'restart-fixture'), JSON.stringify(state), {mode: 0o600});
      assert.deepEqual(consoleErrors, []);
      console.log('PASS: six native forms, CSRF rejection, token referrer safety, session revocation, and browser/Java SHA-256');
    }
  }
} finally {
  socket.close();
}
