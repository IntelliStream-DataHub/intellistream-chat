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

/*
 * Drop-in STOMP client factory that shares one WebSocket connection across all open tabs of a
 * browser profile via SharedWorker (/js/ws-shared-worker.js), strictly partitioned by username,
 * falling back transparently to a direct StompJs.Client on browsers without SharedWorker (e.g.
 * iOS Safari) or if worker initialization fails.
 */
window.SharedStomp = (() => {
  const WORKER_URL = '/js/ws-shared-worker.js';
  const DEFAULT_HEARTBEAT_MS = 25000;
  const SESSION_CHANNEL = 'ichat-session';

  function createDirect(options) {
    return new StompJs.Client(Object.assign({
      heartbeatIncoming: DEFAULT_HEARTBEAT_MS,
      heartbeatOutgoing: DEFAULT_HEARTBEAT_MS,
    }, options || {}));
  }

  function currentUsername() {
    return document.querySelector('meta[name="me-username"]')?.getAttribute('content') || '';
  }

  function readIdleMs(options) {
    if (typeof options.beforeConnect !== 'function') return '0';
    const probe = { connectHeaders: {} };
    try { options.beforeConnect(probe); } catch (_) { /* ignore */ }
    if (probe.connectHeaders && probe.connectHeaders['idle-ms'] != null) {
      return String(probe.connectHeaders['idle-ms']);
    }
    return '0';
  }

  function createShared(options, username) {
    const callbacks = new Map();
    let subSeq = 0;
    let connected = false;
    let closed = false;
    let explicitlyDeactivated = false;
    let fallback = null;
    let activated = false;
    let worker = null;
    let port = null;
    let sessionBc = null;

    const proxy = {
      onConnect: null,
      onWebSocketClose: null,
      onWebSocketError: null,
      onStompError: null,
      get connected() { return fallback ? !!fallback.connected : connected; },
      activate() {
        if (explicitlyDeactivated) return;
        closed = false;
        activated = true;
        if (fallback) { fallback.activate(); return; }
        if (!port) attachWorker();
        if (!port) return;
        port.postMessage({
          type: 'activate',
          username: username,
          brokerURL: options.brokerURL,
          reconnectDelay: options.reconnectDelay || 4000,
          heartbeatMs: options.heartbeatIncoming || DEFAULT_HEARTBEAT_MS,
          idleMs: readIdleMs(options),
        });
      },
      subscribe(destination, callback) {
        if (fallback) return fallback.subscribe(destination, callback);
        const subId = 's-' + (++subSeq);
        callbacks.set(subId, callback);
        if (port && !closed) {
          port.postMessage({ type: 'subscribe', subId: subId, destination: destination });
        }
        return {
          id: subId,
          unsubscribe() {
            callbacks.delete(subId);
            if (port && !closed) {
              try { port.postMessage({ type: 'unsubscribe', subId: subId }); } catch (_) { /* ignore */ }
            }
          },
        };
      },
      publish(params) {
        if (!params || !params.destination) return;
        if (fallback) { fallback.publish(params); return; }
        if (closed || !connected || !port) {
          throw new TypeError('There is no underlying STOMP connection');
        }
        port.postMessage({
          type: 'publish',
          destination: params.destination,
          body: params.body || '',
          headers: params.headers || {},
        });
      },
      deactivate() {
        if (explicitlyDeactivated) return;
        explicitlyDeactivated = true;
        closed = true;
        connected = false;
        callbacks.clear();
        if (sessionBc) {
          try { sessionBc.close(); } catch (_) { /* ignore */ }
          sessionBc = null;
        }
        if (fallback) { fallback.deactivate(); return; }
        if (port) {
          try { port.postMessage({ type: 'deactivate', global: true }); } catch (_) { /* ignore */ }
          try { port.close(); } catch (_) { /* ignore */ }
          port = null;
        }
      },
    };

    function switchToDirect() {
      if (fallback || explicitlyDeactivated || closed) return;
      if (port) {
        try { port.close(); } catch (_) { /* ignore */ }
        port = null;
      }
      fallback = createDirect(options);
      fallback.onConnect = (f) => { if (typeof proxy.onConnect === 'function') proxy.onConnect(f); };
      fallback.onWebSocketClose = (e) => { if (typeof proxy.onWebSocketClose === 'function') proxy.onWebSocketClose(e); };
      fallback.onWebSocketError = (e) => { if (typeof proxy.onWebSocketError === 'function') proxy.onWebSocketError(e); };
      fallback.onStompError = (f) => { if (typeof proxy.onStompError === 'function') proxy.onStompError(f); };
      if (activated) fallback.activate();
    }

    function reattachWorker() {
      if (explicitlyDeactivated || fallback) return;
      connected = false;
      callbacks.clear();
      if (port) {
        try { port.close(); } catch (_) { /* ignore */ }
        port = null;
      }
      closed = false;
      attachWorker();
      if (activated && port) {
        port.postMessage({
          type: 'activate',
          username: username,
          brokerURL: options.brokerURL,
          reconnectDelay: options.reconnectDelay || 4000,
          heartbeatMs: options.heartbeatIncoming || DEFAULT_HEARTBEAT_MS,
          idleMs: readIdleMs(options),
        });
      }
    }

    function attachWorker() {
      try {
        // Partition SharedWorker strictly by authenticated username so signing out and signing in
        // as another user can never attach to the previous user's live socket.
        worker = new SharedWorker(WORKER_URL, { name: 'ichat-stomp-v1:' + username });
        port = worker.port;
      } catch (_) {
        switchToDirect();
        return;
      }

      worker.onerror = () => switchToDirect();

      port.onmessage = (e) => {
        if (fallback || closed || explicitlyDeactivated) return;
        const msg = e.data;
        if (!msg || typeof msg !== 'object') return;
        switch (msg.type) {
          case 'ping':
            try { port.postMessage({ type: 'pong' }); } catch (_) { /* ignore */ }
            break;
          case 'reaped':
            // This tab was frozen/paused long enough to miss liveness pongs; transparently
            // re-attach a fresh port so thawing never leaves a silent zombie tab.
            connected = false;
            if (typeof proxy.onWebSocketClose === 'function') {
              proxy.onWebSocketClose({ code: 1006, reason: 'Tab thawed' });
            }
            reattachWorker();
            break;
          case 'deactivated':
            // Another tab (idle-logout, session-watch, or explicit sign-out) deactivated the
            // shared socket — clear local state so sends fail fast and probe session status.
            explicitlyDeactivated = true;
            closed = true;
            connected = false;
            callbacks.clear();
            if (sessionBc) {
              try { sessionBc.close(); } catch (_) { /* ignore */ }
              sessionBc = null;
            }
            if (port) {
              try { port.close(); } catch (_) { /* ignore */ }
              port = null;
            }
            if (typeof proxy.onWebSocketClose === 'function') {
              proxy.onWebSocketClose({ code: 1000, reason: 'Signed out' });
            }
            if (window.ChatSession && typeof window.ChatSession.check === 'function') {
              window.ChatSession.check();
            }
            break;
          case 'connected':
            connected = true;
            callbacks.clear();
            if (typeof proxy.onConnect === 'function') {
              proxy.onConnect({});
            }
            break;
          case 'message': {
            const cb = callbacks.get(msg.subId);
            if (typeof cb === 'function') {
              cb({ body: msg.body, headers: msg.headers || {} });
            }
            break;
          }
          case 'ws-close':
            connected = false;
            if (typeof proxy.onWebSocketClose === 'function') {
              proxy.onWebSocketClose({ code: msg.code, reason: msg.reason });
            }
            break;
          case 'ws-error':
            if (typeof proxy.onWebSocketError === 'function') {
              proxy.onWebSocketError({});
            }
            break;
          case 'stomp-error':
            if (typeof proxy.onStompError === 'function') {
              proxy.onStompError({ headers: msg.headers || {}, body: msg.body || '' });
            }
            break;
          default:
            break;
        }
      };

      port.start();
    }

    attachWorker();

    // Cross-tab logout listener: presence-menu.js posts 'logout' here before programmatic
    // #logout-form.submit() on any page (including /profile, /admin, /search), immediately
    // tearing down the SharedWorker socket across all tabs.
    if (typeof BroadcastChannel === 'function') {
      try {
        sessionBc = new BroadcastChannel(SESSION_CHANNEL);
        sessionBc.onmessage = (e) => {
          if (e.data && e.data.type === 'logout') {
            proxy.deactivate();
          }
        };
      } catch (_) { /* ignore */ }
    }

    window.addEventListener('pagehide', () => {
      if (closed) return;
      closed = true;
      connected = false;
      callbacks.clear();
      if (port) {
        try { port.postMessage({ type: 'tab-close' }); } catch (_) { /* ignore */ }
        try { port.close(); } catch (_) { /* ignore */ }
        port = null;
      }
    });

    // If the tab is restored from BFCache after pagehide, re-attach cleanly.
    window.addEventListener('pageshow', (e) => {
      if (e.persisted && !explicitlyDeactivated && !fallback && !port) {
        reattachWorker();
      }
    });

    return proxy;
  }

  function create(options) {
    const username = currentUsername();
    if (username && typeof SharedWorker === 'function') {
      try {
        return createShared(options || {}, username);
      } catch (_) {
        // Fall through to direct per-tab STOMP client (e.g. private browsing / restricted context).
      }
    }
    return createDirect(options);
  }

  return { create: create };
})();
