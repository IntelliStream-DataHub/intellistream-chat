/*
 * Copyright 2026 IntelliStream AS
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package ai.intellistream.chat.perf;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Executes real JavaScript behavioral tests via Node.js (skipped cleanly when {@code node} is not
 * on PATH; runs automatically locally and on GitHub Actions {@code ubuntu-latest}) covering:
 * <ul>
 *   <li>{@code extractEventFrame} in both {@code ws-shared-worker.js} and {@code shared-stomp.js}</li>
 *   <li>{@code presence.js} batched single-DOM-pass updates and {@code skipUnchanged} suppression</li>
 *   <li>{@code chat-kit.js} newline-delimited pre-indexed emoji search (no cross-keyword matches)</li>
 *   <li>{@code session-watch.js} multi-tenant {@code X-Tenant} attachment, {@code 409 tenant_switched} banner,
 *       {@code BroadcastChannel} verification via {@code /api/session}, and single-tenant no-op</li>
 *   <li>{@code shared-stomp.js} {@code ?tenant=} query parameter, {@code SharedWorker} tenant partitioning,
 *       and cross-tab tenant-switch teardown</li>
 * </ul>
 */
class FrontendJsBehaviorTest {

    @Test
    void frontendJsOptimizationsBehaveCorrectlyUnderNode() throws Exception {
        Assumptions.assumeTrue(isNodeAvailable(), "node is not installed on PATH");

        String script = """
                (async () => {
                const fs = require('node:fs');
                const vm = require('node:vm');
                const assert = require('node:assert/strict');

                // 1. Test extractEventFrame from BOTH ws-shared-worker.js and shared-stomp.js
                for (const file of [
                  'src/main/resources/static/js/ws-shared-worker.js',
                  'src/main/resources/static/js/shared-stomp.js'
                ]) {
                  const src = fs.readFileSync(file, 'utf8');
                  const fnStart = src.indexOf('function extractEventFrame(raw)');
                  assert.ok(fnStart >= 0, 'extractEventFrame missing in ' + file);
                  const braceStart = src.indexOf('{', fnStart);
                  let depth = 0, fnEnd = -1;
                  for (let i = braceStart; i < src.length; i++) {
                    const ch = src[i];
                    if (ch === '/' && src[i + 1] === '*') {
                      i = src.indexOf('*/', i + 2) + 1;
                      continue;
                    }
                    if (ch === '/' && src[i + 1] === '/') {
                      const nl = src.indexOf('\\n', i + 2);
                      i = nl < 0 ? src.length : nl;
                      continue;
                    }
                    if (ch === "'" || ch === '"') {
                      const q = ch;
                      while (++i < src.length && src[i] !== q) {
                        if (src[i] === '\\\\') i++;
                      }
                      continue;
                    }
                    if (ch === '{') depth++;
                    else if (ch === '}' && --depth === 0) { fnEnd = i + 1; break; }
                  }
                  const extract = vm.runInNewContext(
                    'const EVENT_PREFIX = \\'{"op":"event","dest":"\\';' +
                    'const BODY_MARKER = \\',"body":\\';' +
                    src.slice(fnStart, fnEnd) +
                    '; extractEventFrame;'
                  );

                  // Canonical event with nested quotes, braces, backslashes, and emoji in body
                  const body = '{"type":"created","body":"hi \\"\\\\" 🚀 {nested}","id":"42"}';
                  const wire = '{"op":"event","dest":"/topic/channels/99","body":' + body + '}';
                  const parsed = extract(wire);
                  assert.ok(parsed !== null);
                  assert.equal(parsed.dest, '/topic/channels/99');
                  assert.equal(parsed.bodyStr, body);

                  // Escaped quote or backslash in dest falls back to null (JSON.parse handles it)
                  assert.equal(extract('{"op":"event","dest":"/topic/a\\\\b","body":{}}'), null);
                  // Non-event opcodes fall back to null
                  assert.equal(extract('{"op":"ack","id":"c1"}'), null);
                  assert.equal(extract('{"op":"err","code":"forbidden","message":"no"}'), null);
                  assert.equal(extract('{"op":"pong"}'), null);
                  // Truncated / malformed falls back to null
                  assert.equal(extract('{"op":"event","dest":"/topic/x","body":'), null);
                }

                // 2. Test presence.js updateBatch (single DOM sweep for N users + skipUnchanged)
                const presenceSrc = fs.readFileSync('../src/main/resources/static/js/presence.js', 'utf8');
                let allQueryCount = 0;
                let singleQueryCount = 0;
                const makeEl = (author) => {
                  const attrs = new Map([['data-author', author]]);
                  const classes = new Set(['avatar']);
                  return {
                    classList: {
                      toggle(c, on) { on ? classes.add(c) : classes.delete(c); },
                      contains(c) { return classes.has(c); },
                      add(c) { classes.add(c); },
                      remove(c) { classes.delete(c); },
                    },
                    getAttribute(k) { return attrs.get(k) ?? null; },
                    hasAttribute(k) { return attrs.has(k); },
                    setAttribute(k, v) { attrs.set(k, v); },
                    removeAttribute(k) { attrs.delete(k); },
                    querySelector() { return null; },
                    matches() { return false; },
                    _attrs: attrs,
                    _classes: classes,
                  };
                };
                const els = [makeEl('alice'), makeEl('bob'), makeEl('carol')];
                const doc = {
                  visibilityState: 'hidden',
                  documentElement: { setAttribute() {} },
                  body: null,
                  getElementById() { return null; },
                  addEventListener() {},
                  querySelector(sel) {
                    if (sel.includes('active-channel-id')) return { content: '1' };
                    return null;
                  },
                  querySelectorAll(sel) {
                    if (sel === '[data-author]') { allQueryCount++; return els; }
                    if (sel.startsWith('[data-author="')) {
                      singleQueryCount++;
                      const name = sel.slice('[data-author="'.length, -2);
                      return els.filter((e) => e.getAttribute('data-author') === name);
                    }
                    return [];
                  },
                };
                let stompHandler = null;
                const sandbox = {
                  window: { addEventListener() {}, CSS: { escape: (s) => s } },
                  document: doc,
                  Element: class {},
                  MutationObserver: class { observe() {} },
                  setTimeout() { return 1; },
                  clearTimeout() {},
                  setInterval() { return 1; },
                  clearInterval() {},
                  fetch: async () => ({ ok: false }),
                  encodeURIComponent,
                  Date,
                  Map, Set, Array, Object, JSON, Math,
                };
                sandbox.window.document = doc;
                vm.runInNewContext(presenceSrc, sandbox);
                sandbox.window.Presence.attachStomp({
                  subscribe(dest, cb) { if (dest === '/topic/presence') stompHandler = cb; },
                  publish() {},
                });
                allQueryCount = 0;
                singleQueryCount = 0;

                // Batch of 3 changed users -> ONE single [data-author] DOM scan (not 3 separate scans!)
                stompHandler({
                  body: JSON.stringify([
                    { username: 'alice', online: true, kind: 'ACTIVE' },
                    { username: 'bob', online: true, kind: 'AWAY' },
                    { username: 'carol', online: false, kind: 'OFFLINE' },
                  ]),
                });
                assert.equal(allQueryCount, 1, 'Expected 1 coalesced DOM scan for 3-user batch');
                assert.equal(singleQueryCount, 0);
                assert.equal(els[0]._attrs.get('data-presence-kind'), 'ACTIVE');
                assert.equal(els[1]._attrs.get('data-presence-kind'), 'AWAY');
                assert.equal(els[2]._attrs.get('data-presence-kind'), 'OFFLINE');

                // Re-broadcasting identical batch -> ZERO DOM scans (skipUnchanged)
                stompHandler({
                  body: JSON.stringify([
                    { username: 'alice', online: true, kind: 'ACTIVE' },
                    { username: 'bob', online: true, kind: 'AWAY' },
                    { username: 'carol', online: false, kind: 'OFFLINE' },
                  ]),
                });
                assert.equal(allQueryCount, 1, 'Unchanged presence batch must perform 0 DOM scans');
                assert.equal(singleQueryCount, 0);

                // 3. Test emoji search newline delimiter prevents cross-keyword false positives
                const chatKitSrc = fs.readFileSync('../src/main/resources/static/js/chat-kit.js', 'utf8');
                const mStart = chatKitSrc.indexOf('const matches = (emoji, lower) => {');
                assert.ok(mStart >= 0, 'emoji matches() missing');
                const mEnd = chatKitSrc.indexOf('};', mStart) + 2;
                const matches = vm.runInNewContext(chatKitSrc.slice(mStart, mEnd) + '; matches;');
                const rocket = { n: 'rocket', k: ['space', 'ship'] };
                assert.equal(matches(rocket, 'space'), true);
                assert.equal(matches(rocket, 'ship'), true);
                assert.equal(matches(rocket, 'space ship'), false, 'Adjacent keywords must not match across boundary');

                // 4. Test session-watch.js multi-tenant behavior (X-Tenant attachment, /api/session
                //    exclusion, 409 tenant_switched banner, BroadcastChannel hint -> check, and
                //    single-tenant no-op when me-tenant-slug is absent).
                const sessionWatchSrc = fs.readFileSync('../src/main/resources/static/js/session-watch.js', 'utf8');
                function makeSessionEnv(metaMap, fetchImpl) {
                  const bodyClasses = new Set();
                  const appended = [];
                  const windowEvents = [];
                  let navigatedTo = null;
                  const bcInstances = [];
                  class FakeBroadcastChannel {
                    constructor(name) {
                      this.name = name;
                      this.posted = [];
                      this.onmessage = null;
                      this.closed = false;
                      bcInstances.push(this);
                    }
                    postMessage(msg) { this.posted.push(msg); }
                    close() { this.closed = true; }
                  }
                  const makeNode = (tag) => {
                    const attrs = new Map();
                    const children = [];
                    const listeners = new Map();
                    return {
                      tagName: tag.toUpperCase(),
                      id: '',
                      className: '',
                      textContent: '',
                      type: '',
                      setAttribute(k, v) { attrs.set(k, v); },
                      getAttribute(k) { return attrs.get(k) ?? null; },
                      append(...items) { children.push(...items); },
                      appendChild(item) { children.push(item); return item; },
                      addEventListener(ev, fn) { listeners.set(ev, fn); },
                      click() { const fn = listeners.get('click'); if (fn) fn(); },
                      focus() {},
                      _children: children,
                      _attrs: attrs,
                    };
                  };
                  const doc = {
                    readyState: 'complete',
                    visibilityState: 'hidden',
                    body: {
                      classList: {
                        add(c) { bodyClasses.add(c); },
                        contains(c) { return bodyClasses.has(c); },
                      },
                      appendChild(el) { appended.push(el); return el; },
                    },
                    querySelector(sel) {
                      const m = sel.match(/^meta\\[name="([^"]+)"\\]$/);
                      if (m && metaMap[m[1]] !== undefined) return { content: metaMap[m[1]] };
                      return null;
                    },
                    getElementById() { return null; },
                    addEventListener() {},
                    createElement: makeNode,
                    createTextNode(t) { return { textContent: t }; },
                  };
                  const win = {
                    location: {
                      origin: 'https://chat.example.test',
                      assign(u) { navigatedTo = u; },
                      reload() { navigatedTo = '<reload>'; },
                    },
                    fetch: fetchImpl,
                    addEventListener() {},
                    dispatchEvent(ev) { windowEvents.push(ev); },
                    document: doc,
                  };
                  const ctx = {
                    window: win,
                    document: doc,
                    URL,
                    Headers,
                    CustomEvent: class CustomEvent { constructor(type) { this.type = type; } },
                    BroadcastChannel: FakeBroadcastChannel,
                    Element: class {},
                    setInterval() { return 1; },
                    clearInterval() {},
                    Object, Array, JSON,
                  };
                  vm.runInNewContext(sessionWatchSrc, ctx);
                  return {
                    win,
                    bodyClasses,
                    appended,
                    windowEvents,
                    bcInstances,
                    getNavigatedTo: () => navigatedTo,
                  };
                }

                // 4a. Single-tenant mode (no me-tenant-slug): window.fetch is untouched and no BroadcastChannel opened
                const origSingleFetch = async (input, init) => ({ ok: true, status: 200, json: async () => ({ authenticated: true }) });
                const singleEnv = makeSessionEnv({ 'me-username': 'alice' }, origSingleFetch);
                assert.equal(singleEnv.win.fetch, origSingleFetch, 'Single-tenant mode must leave window.fetch untouched');
                assert.equal(singleEnv.bcInstances.length, 0, 'Single-tenant mode must not open BroadcastChannel');

                // 4b. Multi-tenant mode: X-Tenant attached on /api/** (except /api/session and cross-origin),
                //     409 tenant_switched renders banner & navigates Reload to /channels
                const seenFetches = [];
                const mtEnv = makeSessionEnv(
                  { 'me-username': 'alice', 'me-tenant-slug': 'acme', 'me-tenant-name': 'Acme Corp' },
                  async (input, init) => {
                    seenFetches.push({ input, headers: init && init.headers ? new Headers(init.headers) : null });
                    if (input === '/api/channels/1/messages') {
                      const payload = { code: 'tenant_switched', activeTenant: 'globex' };
                      return {
                        ok: false,
                        status: 409,
                        clone() { return { json: async () => payload }; },
                        json: async () => payload,
                      };
                    }
                    return { ok: true, status: 200, json: async () => ({ authenticated: true, username: 'alice', hasTenant: true, tenantSlug: 'acme' }) };
                  }
                );
                assert.equal(mtEnv.bcInstances.length, 1);
                assert.equal(mtEnv.bcInstances[0].posted.length, 1);
                assert.equal(mtEnv.bcInstances[0].posted[0].type, 'tenant-switch');
                assert.equal(mtEnv.bcInstances[0].posted[0].tenantSlug, 'acme');

                await mtEnv.win.fetch('/api/me');
                await mtEnv.win.fetch('/api/session');
                await mtEnv.win.fetch('https://other.example.test/api/me');
                assert.equal(seenFetches[0].headers.get('X-Tenant'), 'acme');
                assert.equal(seenFetches[1].headers, null, '/api/session must not receive X-Tenant');
                assert.equal(seenFetches[2].headers, null, 'Cross-origin fetch must not receive X-Tenant');

                // Trigger 409 tenant_switched
                await mtEnv.win.fetch('/api/channels/1/messages');
                await new Promise((r) => setImmediate(r));
                assert.equal(mtEnv.bodyClasses.has('has-session-lost'), true);
                assert.equal(mtEnv.appended.length, 1);
                assert.equal(mtEnv.appended[0].id, 'session-lost');
                assert.equal(mtEnv.windowEvents.some((e) => e.type === 'chat:signed-out'), true);
                const reloadBtn = mtEnv.appended[0]._children[1];
                reloadBtn.click();
                assert.equal(mtEnv.getNavigatedTo(), '/channels');

                // 4c. BroadcastChannel tenant-switch hint verifies against /api/session before locking the tab
                let serverActiveTenant = 'acme';
                const bcEnv = makeSessionEnv(
                  { 'me-username': 'alice', 'me-tenant-slug': 'acme', 'me-tenant-name': 'Acme Corp' },
                  async () => ({
                    ok: true,
                    status: 200,
                    json: async () => ({
                      authenticated: true,
                      username: 'alice',
                      hasTenant: true,
                      tenantSlug: serverActiveTenant,
                    }),
                  })
                );
                // Late-loading stale tab from globex broadcasts while server is still on acme -> NO banner
                bcEnv.bcInstances[0].onmessage({ data: { type: 'tenant-switch', tenantSlug: 'globex' } });
                await new Promise((r) => setImmediate(r));
                assert.equal(bcEnv.appended.length, 0, 'Must not lock active tab when /api/session still reports acme');
                // Server switches to globex -> BroadcastChannel hint triggers check() and locks stale acme tab
                serverActiveTenant = 'globex';
                bcEnv.bcInstances[0].onmessage({ data: { type: 'tenant-switch', tenantSlug: 'globex' } });
                await new Promise((r) => setImmediate(r));
                assert.equal(bcEnv.appended.length, 1, 'Stale tab must show banner once /api/session reports globex');
                assert.equal(bcEnv.appended[0].id, 'session-lost');

                // 4d. session-watch.js 403 account_suspended via check() (multi-tenant: Switch workspace + Reload)
                const suspCheckEnv = makeSessionEnv(
                  { 'me-username': 'alice', 'me-tenant-slug': 'acme', 'me-tenant-name': 'Acme Corp' },
                  async () => ({
                    ok: false,
                    status: 403,
                    json: async () => ({ code: 'account_suspended', message: 'Suspended' }),
                  })
                );
                const suspCheckResult = await suspCheckEnv.win.ChatSession.check();
                assert.equal(suspCheckResult, false);
                assert.equal(suspCheckEnv.bodyClasses.has('has-session-lost'), true);
                assert.equal(suspCheckEnv.windowEvents.some((e) => e.type === 'chat:signed-out'), true);
                assert.equal(suspCheckEnv.appended.length, 1);
                assert.equal(suspCheckEnv.appended[0].id, 'session-lost');
                assert.equal(suspCheckEnv.appended[0].getAttribute('data-reason'), 'suspended');
                assert.equal(suspCheckEnv.appended[0]._children.length, 3, 'Multi-tenant suspended banner has text + Switch workspace + Reload');
                assert.equal(suspCheckEnv.appended[0]._children[1].textContent, 'Switch workspace');
                assert.equal(suspCheckEnv.appended[0]._children[2].textContent, 'Reload');
                suspCheckEnv.appended[0]._children[1].click();
                assert.equal(suspCheckEnv.getNavigatedTo(), '/workspaces');
                suspCheckEnv.appended[0]._children[2].click();
                assert.equal(suspCheckEnv.getNavigatedTo(), '<reload>');

                // 4e. session-watch.js 403 account_suspended via wrapped window.fetch (via res.clone())
                const suspFetchEnv = makeSessionEnv(
                  { 'me-username': 'alice', 'me-tenant-slug': 'acme', 'me-tenant-name': 'Acme Corp' },
                  async () => {
                    const payload = { code: 'account_suspended' };
                    return {
                      ok: false,
                      status: 403,
                      clone() { return { json: async () => payload }; },
                      json: async () => payload,
                    };
                  }
                );
                await suspFetchEnv.win.fetch('/api/channels/1/messages');
                await new Promise((r) => setImmediate(r));
                assert.equal(suspFetchEnv.appended.length, 1);
                assert.equal(suspFetchEnv.appended[0].getAttribute('data-reason'), 'suspended');
                assert.equal(suspFetchEnv.windowEvents.some((e) => e.type === 'chat:signed-out'), true);

                // 4f. session-watch.js single-tenant fallback on 403 account_suspended (Reload only, no Switch workspace)
                const suspSingleEnv = makeSessionEnv(
                  { 'me-username': 'alice' },
                  async () => ({
                    ok: false,
                    status: 403,
                    json: async () => ({ code: 'account_suspended' }),
                  })
                );
                assert.equal(await suspSingleEnv.win.ChatSession.check(), false);
                assert.equal(suspSingleEnv.appended.length, 1);
                assert.equal(suspSingleEnv.appended[0].getAttribute('data-reason'), 'suspended');
                assert.equal(suspSingleEnv.appended[0]._children.length, 2, 'Single-tenant suspended banner has text + Reload only');
                assert.equal(suspSingleEnv.appended[0]._children[1].textContent, 'Reload');

                // 4g. Non-suspension 403 (e.g. forbidden channel) must NOT lock the tab or show suspended banner
                const nonSuspEnv = makeSessionEnv(
                  { 'me-username': 'alice', 'me-tenant-slug': 'acme', 'me-tenant-name': 'Acme Corp' },
                  async () => {
                    const payload = { code: 'forbidden', message: 'Not a member' };
                    return {
                      ok: false,
                      status: 403,
                      clone() { return { json: async () => payload }; },
                      json: async () => payload,
                    };
                  }
                );
                assert.equal(await nonSuspEnv.win.ChatSession.check(), null);
                await nonSuspEnv.win.fetch('/api/channels/99/messages');
                await new Promise((r) => setImmediate(r));
                assert.equal(nonSuspEnv.appended.length, 0, 'Non-suspension 403 must not show session-lost banner');
                assert.equal(nonSuspEnv.windowEvents.length, 0);

                // 4h. session-watch.js announce('identity-relinked') shows reload banner (NOT suspended)
                const relinkBannerEnv = makeSessionEnv(
                  { 'me-username': 'alice', 'me-tenant-slug': 'acme', 'me-tenant-name': 'Acme Corp' },
                  async () => ({ ok: true, status: 200, json: async () => ({ authenticated: true, username: 'alice', hasTenant: true, tenantSlug: 'acme' }) })
                );
                relinkBannerEnv.win.ChatSession.announce('identity-relinked');
                assert.equal(relinkBannerEnv.appended.length, 1);
                assert.equal(relinkBannerEnv.appended[0].getAttribute('data-reason'), 'identity-relinked');
                assert.equal(relinkBannerEnv.appended[0]._children.length, 2, 'identity-relinked banner has text + Reload');
                assert.equal(relinkBannerEnv.appended[0]._children[1].textContent, 'Reload');
                relinkBannerEnv.appended[0]._children[1].click();
                assert.equal(relinkBannerEnv.getNavigatedTo(), '<reload>');

                // 5. Test shared-stomp.js multi-tenant partitioning (?tenant= query, SharedWorker name
                //    ichat-ws-v3:<slug>:<username>, ownerKey, and BroadcastChannel tenant-switch teardown)
                const sharedStompSrc = fs.readFileSync('src/main/resources/static/js/shared-stomp.js', 'utf8');
                function makeStompEnv(metaMap, enableSharedWorker, checkImpl) {
                  const workers = [];
                  const wsUrls = [];
                  const sockets = [];
                  const bcInstances = [];
                  const announcedReasons = [];
                  let sessionCheckCalls = 0;
                  let timeoutCount = 0;
                  class FakeSharedWorker {
                    constructor(url, opts) {
                      this.url = url;
                      this.opts = opts;
                      this.posted = [];
                      this.port = {
                        onmessage: null,
                        started: false,
                        closed: false,
                        start() { this.started = true; },
                        postMessage: (m) => { this.posted.push(m); },
                        close() { this.closed = true; },
                      };
                      workers.push(this);
                    }
                  }
                  class FakeWebSocket {
                    static OPEN = 1;
                    constructor(url) {
                      this.url = url;
                      this.readyState = 1;
                      this.onopen = null;
                      this.onclose = null;
                      this.onmessage = null;
                      this.onerror = null;
                      wsUrls.push(url);
                      sockets.push(this);
                    }
                    send() {}
                    close() {}
                  }
                  class FakeBC {
                    constructor(name) {
                      this.name = name;
                      this.onmessage = null;
                      this.closed = false;
                      bcInstances.push(this);
                    }
                    close() { this.closed = true; }
                  }
                  const doc = {
                    querySelector(sel) {
                      const m = sel.match(/^meta\\[name="([^"]+)"\\]$/);
                      if (m && metaMap[m[1]] !== undefined) {
                        return { getAttribute: (k) => (k === 'content' ? metaMap[m[1]] : null) };
                      }
                      return null;
                    },
                  };
                  const win = {
                    addEventListener() {},
                    ChatSession: {
                      check() {
                        sessionCheckCalls++;
                        return checkImpl ? checkImpl() : undefined;
                      },
                      announce(reason) {
                        announcedReasons.push(reason);
                      },
                    },
                    document: doc,
                  };
                  const ctx = {
                    window: win,
                    document: doc,
                    SharedWorker: enableSharedWorker ? FakeSharedWorker : undefined,
                    WebSocket: FakeWebSocket,
                    BroadcastChannel: FakeBC,
                    encodeURIComponent,
                    Promise,
                    setTimeout() { timeoutCount++; return timeoutCount; },
                    clearTimeout() {},
                    setInterval() { return 1; },
                    clearInterval() {},
                    Map, Array, Object, JSON, Number, Math, String, TypeError,
                  };
                  vm.runInNewContext(sharedStompSrc, ctx);
                  return {
                    win, workers, wsUrls, sockets, bcInstances, announcedReasons,
                    getSessionCheckCalls: () => sessionCheckCalls,
                    getTimeoutCount: () => timeoutCount,
                  };
                }

                // 5a. SharedWorker path partitions name & ownerKey by tenantSlug + username and appends ?tenant=
                const swEnv = makeStompEnv({ 'me-username': 'alice', 'me-tenant-slug': 'acme' }, true);
                const swClient = swEnv.win.SharedStomp.create({ brokerURL: 'wss://chat.example.test/ws' });
                swClient.activate();
                assert.equal(swEnv.workers.length, 1);
                assert.equal(swEnv.workers[0].opts.name, 'ichat-ws-v3:acme:alice');
                const actMsg = swEnv.workers[0].posted.find((m) => m.type === 'activate');
                assert.equal(actMsg.ownerKey, 'acme:alice');
                assert.equal(actMsg.tenantSlug, 'acme');
                assert.equal(actMsg.brokerURL, 'wss://chat.example.test/ws?tenant=acme');

                // Same-tenant broadcast does NOT deactivate; different-tenant broadcast deactivates + checks session
                swEnv.bcInstances[0].onmessage({ data: { type: 'tenant-switch', tenantSlug: 'acme' } });
                assert.equal(swEnv.workers[0].port.closed, false);
                swEnv.bcInstances[0].onmessage({ data: { type: 'tenant-switch', tenantSlug: 'globex' } });
                assert.equal(swEnv.workers[0].port.closed, true);
                assert.equal(swEnv.getSessionCheckCalls(), 1);

                // 5b. Direct WebSocket fallback appends ?tenant=<slug>&idleMs=0 (and omits ?tenant= in single-tenant)
                const directMt = makeStompEnv({ 'me-username': 'alice', 'me-tenant-slug': 'globex' }, false);
                directMt.win.SharedStomp.create({ brokerURL: 'wss://chat.example.test/ws' }).activate();
                assert.equal(directMt.wsUrls[0], 'wss://chat.example.test/ws?tenant=globex&idleMs=0');

                const directSingle = makeStompEnv({ 'me-username': 'alice' }, false);
                directSingle.win.SharedStomp.create({ brokerURL: 'wss://chat.example.test/ws' }).activate();
                assert.equal(directSingle.wsUrls[0], 'wss://chat.example.test/ws?idleMs=0');

                // 5c. 1008 identity_relinked (direct path): stops reconnect, runs ChatSession.check(),
                //     announces 'identity-relinked' (NOT 'suspended') if check() resolves to true
                const relinkDirect = makeStompEnv(
                  { 'me-username': 'alice', 'me-tenant-slug': 'acme' },
                  false,
                  async () => true
                );
                relinkDirect.win.SharedStomp.create({ brokerURL: 'wss://chat.example.test/ws' }).activate();
                assert.equal(relinkDirect.sockets.length, 1);
                relinkDirect.sockets[0].onclose({ code: 1008, reason: 'identity_relinked' });
                await new Promise((r) => setImmediate(r));
                assert.equal(relinkDirect.getTimeoutCount(), 0, '1008 identity_relinked must NOT schedule reconnect');
                assert.equal(relinkDirect.getSessionCheckCalls(), 1);
                assert.deepEqual(relinkDirect.announcedReasons, ['identity-relinked']);

                // 5d. 1008 identity_relinked (SharedWorker facade): runs ChatSession.check() and does NOT
                //     override when check() already detected sign-out (returns false)
                const relinkSharedLost = makeStompEnv(
                  { 'me-username': 'alice', 'me-tenant-slug': 'acme' },
                  true,
                  async () => false
                );
                relinkSharedLost.win.SharedStomp.create({ brokerURL: 'wss://chat.example.test/ws' }).activate();
                relinkSharedLost.workers[0].port.onmessage({
                  data: { type: 'ws-close', code: 1008, reason: 'identity_relinked' },
                });
                await new Promise((r) => setImmediate(r));
                assert.equal(relinkSharedLost.getSessionCheckCalls(), 1);
                assert.deepEqual(relinkSharedLost.announcedReasons, []);

                const relinkSharedStillValid = makeStompEnv(
                  { 'me-username': 'alice', 'me-tenant-slug': 'acme' },
                  true,
                  async () => true
                );
                relinkSharedStillValid.win.SharedStomp.create({ brokerURL: 'wss://chat.example.test/ws' }).activate();
                relinkSharedStillValid.workers[0].port.onmessage({
                  data: { type: 'ws-close', code: 1008, reason: 'identity_relinked' },
                });
                await new Promise((r) => setImmediate(r));
                assert.equal(relinkSharedStillValid.getSessionCheckCalls(), 1);
                assert.deepEqual(relinkSharedStillValid.announcedReasons, ['identity-relinked']);

                // Transient probe failure (check() resolves to null) MUST still announce 'identity-relinked'
                // so the tab never stalls indefinitely with a closed socket and "Reconnecting…" strip.
                const relinkSharedTransient = makeStompEnv(
                  { 'me-username': 'alice', 'me-tenant-slug': 'acme' },
                  true,
                  async () => null
                );
                relinkSharedTransient.win.SharedStomp.create({ brokerURL: 'wss://chat.example.test/ws' }).activate();
                relinkSharedTransient.workers[0].port.onmessage({
                  data: { type: 'ws-close', code: 1008, reason: 'identity_relinked' },
                });
                await new Promise((r) => setImmediate(r));
                assert.equal(relinkSharedTransient.getSessionCheckCalls(), 1);
                assert.deepEqual(relinkSharedTransient.announcedReasons, ['identity-relinked']);

                // 5e. ws-shared-worker.js itself: 1008 identity_relinked broadcasts ws-close, stops reconnect,
                //     and does NOT call /api/session probe (unlike 1008 token_expired)
                const workerSrc = fs.readFileSync('src/main/resources/static/js/ws-shared-worker.js', 'utf8');
                const workerSockets = [];
                const workerPosted = [];
                let workerTimeouts = 0;
                let workerFetches = 0;
                class WorkerFakeWS {
                  static CONNECTING = 0;
                  static OPEN = 1;
                  static CLOSING = 2;
                  static CLOSED = 3;
                  constructor(url) {
                    this.url = url;
                    this.readyState = 1;
                    workerSockets.push(this);
                  }
                  send() {}
                  close() { this.readyState = 3; }
                }
                const workerCtx = {
                  self: {},
                  WebSocket: WorkerFakeWS,
                  fetch: async () => { workerFetches++; return { ok: true, status: 200, json: async () => ({}) }; },
                  encodeURIComponent,
                  setTimeout() { workerTimeouts++; return workerTimeouts; },
                  clearTimeout() {},
                  setInterval() { return 1; },
                  clearInterval() {},
                  Date, Map, Set, Array, Object, JSON, Math, String, Number, Promise,
                };
                vm.runInNewContext(workerSrc, workerCtx);
                const fakePort = {
                  onmessage: null,
                  start() {},
                  postMessage(m) { workerPosted.push(m); },
                  close() {},
                };
                workerCtx.self.onconnect({ ports: [fakePort] });
                fakePort.onmessage({
                  data: {
                    type: 'activate',
                    ownerKey: 'acme:alice',
                    tenantSlug: 'acme',
                    username: 'alice',
                    brokerURL: 'wss://chat.example.test/ws?tenant=acme',
                    reconnectDelay: 4000,
                    heartbeatMs: 25000,
                    idleMs: 0,
                  },
                });
                assert.equal(workerSockets.length, 1);
                workerSockets[0].onclose({ code: 1008, reason: 'identity_relinked' });
                assert.equal(workerTimeouts, 0, 'Worker must NOT schedule reconnect on 1008 identity_relinked');
                assert.equal(workerFetches, 0, 'Worker must NOT probe /api/session on 1008 identity_relinked');
                const wsCloseMsg = workerPosted.find((m) => m.type === 'ws-close');
                assert.ok(wsCloseMsg, 'Worker must broadcast ws-close');
                assert.equal(wsCloseMsg.code, 1008);
                assert.equal(wsCloseMsg.reason, 'identity_relinked');

                console.log('JS_BEHAVIOR_OK');
                })().catch((err) => { console.error(err); process.exit(1); });
                """;

        Process proc = new ProcessBuilder("node", "-e", script)
                .directory(Path.of("").toAbsolutePath().toFile())
                .redirectErrorStream(true)
                .start();
        var outputFuture = java.util.concurrent.CompletableFuture.supplyAsync(() -> {
            try (var in = proc.getInputStream()) {
                return new String(in.readAllBytes(), StandardCharsets.UTF_8);
            } catch (Exception e) {
                return "<failed reading node output: " + e + ">";
            }
        });
        boolean finished = proc.waitFor(15, TimeUnit.SECONDS);
        if (!finished) {
            proc.destroyForcibly();
            proc.waitFor(5, TimeUnit.SECONDS);
        }
        String output = outputFuture.get(5, TimeUnit.SECONDS);
        assertThat(finished).as("Node JS behavior test timed out; partial output:\n%s", output).isTrue();
        assertThat(proc.exitValue()).as("Node JS behavior test failed:\n%s", output).isZero();
        assertThat(output).contains("JS_BEHAVIOR_OK");
    }

    private static boolean isNodeAvailable() {
        try {
            Process p = new ProcessBuilder("node", "--version").start();
            return p.waitFor(5, TimeUnit.SECONDS) && p.exitValue() == 0;
        } catch (Exception e) {
            return false;
        }
    }
}
