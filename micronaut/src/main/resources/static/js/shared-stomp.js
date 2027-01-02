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
 * Native JSON-over-WebSocket client facade (zero STOMP dependency) preserving the exact
 * window.SharedStomp API used across chat, DM, presence, and calls scripts.
 *
 * Architecture & security invariants:
 * - SharedWorker partitioning: names workers `ichat-ws-v3:{tenantSlug}:{username}` so two tabs in
 *   different workspaces (or signed in as different users after reload) NEVER share a socket.
 * - Unversioned WORKER_URL (`/js/ws-shared-worker.js` without `?v=`): StaticAssetCacheFilter serves
 *   unversioned static files with a 60s revalidation cache rather than `immutable`, allowing
 *   SharedWorker code updates to take effect after deploys.
 * - Close code 1008 contract: server-enforced 1008 Policy Violation (suspended, identity_relinked,
 *   origin denied, tenant_required, tenant_switched) NEVER auto-reconnects and triggers
 *   `ChatSession.check()`. For `1008 identity_relinked`, if `ChatSession.check()` resolves to `true`
 *   (session cookie still accepted) or `null` (transient network/5xx probe error), we surface a
 *   clean reload banner (`identity-relinked`, never suspended) so the tab never stalls on a
 *   permanently closed socket with a misleading "Reconnecting…" strip. The sole auto-reconnect
 *   exception is `1008 token_expired`: the client probes `GET /api/session` (triggering server-side
 *   Keycloak org refresh) and reconnects immediately if still authenticated in the same workspace,
 *   stops only on definitive 401/403 or parsed unauthenticated/switched responses, and retries the
 *   probe with capped backoff on transient network/5xx errors so tabs never stall offline.
 * - Falls back to a direct per-tab WebSocket on browsers without SharedWorker (e.g. iOS Safari).
 */
window.SharedStomp = (() => {
  const WORKER_URL = '/js/ws-shared-worker.js';
  const DEFAULT_HEARTBEAT_MS = 25000;
  const SESSION_CHANNEL = 'ichat-session';

  const EVENT_PREFIX = '{"op":"event","dest":"';
  const BODY_MARKER = ',"body":';

  /**
   * Zero-parse / zero-re-stringify extractor for the server's canonical event wire frame
   * `{"op":"event","dest":"<dest>","body":<body>}`. Falls back to null on escaped dest strings
   * or non-event opcodes so callers can use JSON.parse cleanly.
   */
  function extractEventFrame(raw) {
    if (!raw.startsWith(EVENT_PREFIX) || raw.charCodeAt(raw.length - 1) !== 125 /* '}' */) {
      return null;
    }
    const destStart = EVENT_PREFIX.length;
    const destEnd = raw.indexOf('"', destStart);
    if (destEnd < destStart) return null;
    const dest = raw.slice(destStart, destEnd);
    // Bail out if dest contains an escape sequence so JSON.parse unescapes it faithfully.
    if (dest.indexOf('\\') !== -1) return null;
    if (!raw.startsWith(BODY_MARKER, destEnd + 1)) return null;
    const bodyStart = destEnd + 1 + BODY_MARKER.length;
    if (bodyStart >= raw.length - 1) return null;
    return {
      dest: dest,
      bodyStr: raw.slice(bodyStart, raw.length - 1),
    };
  }

  function parseOutboundBody(raw) {
    if (raw == null || raw === '') return null;
    if (typeof raw !== 'string') return raw;
    try { return JSON.parse(raw); } catch (_) { return raw; }
  }

  function currentUsername() {
    return document.querySelector('meta[name="me-username"]')?.getAttribute('content') || '';
  }

  function currentTenantSlug() {
    return document.querySelector('meta[name="me-tenant-slug"]')?.getAttribute('content') || '';
  }

  function workerOwnerKey(tenantSlug, username) {
    return tenantSlug ? (tenantSlug + ':' + username) : username;
  }

  function appendTenantParam(url, tenantSlug) {
    if (!url || !tenantSlug) return url;
    if (/[?&]tenant=/.test(url)) return url;
    const sep = url.includes('?') ? '&' : '?';
    return url + sep + 'tenant=' + encodeURIComponent(tenantSlug);
  }

  function shouldDeactivateForSessionEvent(data, tenantSlug) {
    if (!data || typeof data !== 'object') return false;
    if (data.type === 'logout') return true;
    if (data.type === 'tenant-switch' || data.type === 'workspace-switched') {
      // Tear down whenever the active workspace changed (or no target slug was supplied).
      return !data.tenantSlug || !tenantSlug || data.tenantSlug !== tenantSlug;
    }
    return false;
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

  function handlePolicyClose(reason) {
    if (!window.ChatSession || typeof window.ChatSession.check !== 'function') return;
    const checkResult = window.ChatSession.check();
    if (reason === 'identity_relinked' && typeof window.ChatSession.announce === 'function') {
      Promise.resolve(checkResult).then((ok) => {
        // Announce 'identity-relinked' on both true (session still accepted) and null (transient
        // probe failure) so the tab never stalls with a closed socket and "Reconnecting…" strip.
        if (ok === true || ok === null) {
          window.ChatSession.announce('identity-relinked');
        }
      });
    }
  }

  function createDirect(options, tenantSlug, username) {
    const opts = options || {};
    const slug = typeof tenantSlug === 'string' ? tenantSlug : currentTenantSlug();
    const expectedUsername = typeof username === 'string' ? username : currentUsername();
    const reconnectDelay = opts.reconnectDelay || 4000;
    const heartbeatMs = opts.heartbeatIncoming || DEFAULT_HEARTBEAT_MS;
    const listenersByDest = new Map();
    const destBySubId = new Map();
    let subSeq = 0;
    let ws = null;
    let active = false;
    let connected = false;
    let reconnectTimer = null;
    let probeRetryTimer = null;
    let probeRetryDelayMs = reconnectDelay;
    let heartbeatTimer = null;
    let heartbeatWorker = null;
    let heartbeatWorkerUrl = null;
    let missedPongs = 0;
    let sessionBc = null;

    const client = {
      onConnect: null,
      onWebSocketClose: null,
      onWebSocketError: null,
      onStompError: null,
      get connected() { return connected; },
      activate() {
        active = true;
        open();
      },
      subscribe(destination, callback) {
        const subId = 'd-' + (++subSeq);
        destBySubId.set(subId, destination);
        let map = listenersByDest.get(destination);
        const firstForDest = !map;
        if (!map) {
          map = new Map();
          listenersByDest.set(destination, map);
        }
        map.set(subId, callback);
        if (firstForDest && connected && ws && ws.readyState === WebSocket.OPEN) {
          ws.send(JSON.stringify({ op: 'sub', id: destination, dest: destination }));
        }
        return {
          id: subId,
          unsubscribe() {
            const d = destBySubId.get(subId);
            if (!d) return;
            destBySubId.delete(subId);
            const m = listenersByDest.get(d);
            if (m) {
              m.delete(subId);
              if (m.size === 0) {
                listenersByDest.delete(d);
                if (connected && ws && ws.readyState === WebSocket.OPEN) {
                  ws.send(JSON.stringify({ op: 'unsub', id: d, dest: d }));
                }
              }
            }
          },
        };
      },
      publish(params) {
        if (!params || !params.destination) return;
        if (!connected || !ws || ws.readyState !== WebSocket.OPEN) {
          throw new TypeError('There is no underlying WebSocket connection');
        }
        ws.send(JSON.stringify({
          op: 'send',
          dest: params.destination,
          body: parseOutboundBody(params.body),
        }));
      },
      deactivate() {
        active = false;
        connected = false;
        clearTimers();
        listenersByDest.clear();
        destBySubId.clear();
        if (sessionBc) {
          try { sessionBc.close(); } catch (_) { /* ignore */ }
          sessionBc = null;
        }
        if (ws) {
          const s = ws;
          ws = null;
          try { s.close(1000, 'Deactivated'); } catch (_) { /* ignore */ }
        }
      },
    };

    if (typeof BroadcastChannel === 'function') {
      try {
        sessionBc = new BroadcastChannel(SESSION_CHANNEL);
        sessionBc.onmessage = (e) => {
          if (shouldDeactivateForSessionEvent(e.data, slug)) {
            client.deactivate();
            if (window.ChatSession && typeof window.ChatSession.check === 'function') {
              window.ChatSession.check();
            }
          }
        };
      } catch (_) { /* ignore */ }
    }

    function clearTimers() {
      if (heartbeatTimer) { clearInterval(heartbeatTimer); heartbeatTimer = null; }
      if (heartbeatWorker) {
        try { heartbeatWorker.terminate(); } catch (_) { /* ignore */ }
        heartbeatWorker = null;
      }
      if (heartbeatWorkerUrl) {
        try { URL.revokeObjectURL(heartbeatWorkerUrl); } catch (_) { /* ignore */ }
        heartbeatWorkerUrl = null;
      }
      if (reconnectTimer) { clearTimeout(reconnectTimer); reconnectTimer = null; }
      if (probeRetryTimer) { clearTimeout(probeRetryTimer); probeRetryTimer = null; }
    }

    function probeSessionAndReconnect() {
      if (!active) return;
      const scheduleProbeRetry = () => {
        if (!active || probeRetryTimer) return;
        const delay = probeRetryDelayMs;
        probeRetryDelayMs = Math.min(30000, Math.max(reconnectDelay, probeRetryDelayMs * 2));
        probeRetryTimer = setTimeout(() => {
          probeRetryTimer = null;
          probeSessionAndReconnect();
        }, delay);
      };
      fetch('/api/session', { credentials: 'same-origin', cache: 'no-store' })
        .then((res) => {
          if (!active) return;
          if (res.status === 401 || res.status === 403) {
            if (window.ChatSession && typeof window.ChatSession.check === 'function') {
              window.ChatSession.check();
            }
            return;
          }
          if (!res.ok) {
            // Transient 5xx/proxy error: keep retrying with backoff rather than leaving the tab dead.
            scheduleProbeRetry();
            return;
          }
          return res.json().then((info) => {
            if (!active) return;
            if (!info || typeof info !== 'object' || typeof info.authenticated !== 'boolean') {
              scheduleProbeRetry();
              return;
            }
            if (info.authenticated === true && info.hasTenant === true
                && (!slug || info.tenantSlug === slug)
                && (!expectedUsername || info.username === expectedUsername)) {
              probeRetryDelayMs = reconnectDelay;
              open();
            } else if (window.ChatSession && typeof window.ChatSession.check === 'function') {
              window.ChatSession.check();
            }
          }, () => {
            scheduleProbeRetry();
          });
        })
        .catch(() => {
          scheduleProbeRetry();
        });
    }

    function startHeartbeat(socket) {
      const onTick = () => {
        if (ws !== socket || socket.readyState !== WebSocket.OPEN) return;
        if (missedPongs >= 2) {
          try { socket.close(4000, 'Heartbeat timeout'); } catch (_) { /* ignore */ }
          return;
        }
        missedPongs += 1;
        try { socket.send('{"op":"ping"}'); } catch (_) { /* ignore */ }
      };
      // Honour heartbeatStrategy: 'worker' (default) via a Blob Web Worker so backgrounded tabs
      // are never throttled by Chrome's 1-minute hidden-tab timer cap (CSP allows worker-src blob:).
      const useWorker = opts.heartbeatStrategy !== 'interval'
        && typeof Worker === 'function' && typeof Blob === 'function' && typeof URL === 'function';
      if (useWorker) {
        try {
          const code = 'setInterval(function(){postMessage(1);},' + Math.max(5000, Number(heartbeatMs) || DEFAULT_HEARTBEAT_MS) + ');';
          const blob = new Blob([code], { type: 'application/javascript' });
          heartbeatWorkerUrl = URL.createObjectURL(blob);
          heartbeatWorker = new Worker(heartbeatWorkerUrl);
          heartbeatWorker.onmessage = onTick;
          heartbeatWorker.onerror = () => {
            if (heartbeatWorker) {
              try { heartbeatWorker.terminate(); } catch (_) { /* ignore */ }
              heartbeatWorker = null;
            }
            if (!heartbeatTimer && ws === socket) {
              heartbeatTimer = setInterval(onTick, heartbeatMs);
            }
          };
          return;
        } catch (_) {
          // Fall back to standard timer if Blob Worker creation is blocked.
        }
      }
      heartbeatTimer = setInterval(onTick, heartbeatMs);
    }

    function open() {
      if (!active || !opts.brokerURL) return;
      clearTimers();
      const idle = readIdleMs(opts);
      const baseUrl = appendTenantParam(opts.brokerURL, slug);
      const sep = baseUrl.includes('?') ? '&' : '?';
      const socket = new WebSocket(baseUrl + sep + 'idleMs=' + encodeURIComponent(idle));
      ws = socket;

      socket.onopen = () => {
        if (socket !== ws) return;
        connected = true;
        missedPongs = 0;
        listenersByDest.clear();
        destBySubId.clear();
        startHeartbeat(socket);
        if (typeof client.onConnect === 'function') client.onConnect({});
      };

      socket.onmessage = (evt) => {
        if (socket !== ws || typeof evt.data !== 'string') return;
        missedPongs = 0;
        const fast = extractEventFrame(evt.data);
        if (fast) {
          const map = listenersByDest.get(fast.dest);
          if (!map) return;
          for (const cb of Array.from(map.values())) {
            if (typeof cb === 'function') cb({ body: fast.bodyStr, headers: {} });
          }
          return;
        }
        let frame;
        try { frame = JSON.parse(evt.data); } catch (_) { return; }
        if (!frame || typeof frame !== 'object') return;
        if (frame.op === 'event' && typeof frame.dest === 'string') {
          const map = listenersByDest.get(frame.dest);
          if (!map) return;
          const bodyStr = typeof frame.body === 'string' ? frame.body : JSON.stringify(frame.body);
          for (const cb of Array.from(map.values())) {
            if (typeof cb === 'function') cb({ body: bodyStr, headers: {} });
          }
        } else if (frame.op === 'err' && typeof client.onStompError === 'function') {
          client.onStompError({
            headers: { message: frame.message || frame.code || 'WebSocket error' },
            body: frame.message || '',
          });
        }
      };

      socket.onerror = () => {
        if (socket !== ws) return;
        if (typeof client.onWebSocketError === 'function') client.onWebSocketError({});
      };

      socket.onclose = (evt) => {
        if (socket !== ws) return;
        clearTimers();
        connected = false;
        ws = null;
        const code = evt ? evt.code : 1006;
        const reason = evt ? evt.reason : '';
        if (typeof client.onWebSocketClose === 'function') {
          client.onWebSocketClose({ code: code, reason: reason });
        }
        if (code === 1008 && reason === 'token_expired' && active) {
          probeRetryDelayMs = reconnectDelay;
          probeSessionAndReconnect();
          return;
        }
        if (code === 1008) {
          handlePolicyClose(reason);
          return;
        }
        if (active) {
          reconnectTimer = setTimeout(open, reconnectDelay);
        }
      };
    }

    return client;
  }

  function createShared(options, username, tenantSlug) {
    const ownerKey = workerOwnerKey(tenantSlug, username);
    const workerBrokerURL = appendTenantParam(options.brokerURL, tenantSlug);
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
          ownerKey: ownerKey,
          tenantSlug: tenantSlug,
          username: username,
          brokerURL: workerBrokerURL,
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
          throw new TypeError('There is no underlying WebSocket connection');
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
      fallback = createDirect(options, tenantSlug, username);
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
          ownerKey: ownerKey,
          tenantSlug: tenantSlug,
          username: username,
          brokerURL: workerBrokerURL,
          reconnectDelay: options.reconnectDelay || 4000,
          heartbeatMs: options.heartbeatIncoming || DEFAULT_HEARTBEAT_MS,
          idleMs: readIdleMs(options),
        });
      }
    }

    function attachWorker() {
      try {
        worker = new SharedWorker(WORKER_URL, { name: 'ichat-ws-v3:' + ownerKey });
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
            connected = false;
            if (typeof proxy.onWebSocketClose === 'function') {
              proxy.onWebSocketClose({ code: 1006, reason: 'Tab thawed' });
            }
            reattachWorker();
            break;
          case 'deactivated':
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
            if (msg.code === 1008 && msg.reason !== 'token_expired') {
              handlePolicyClose(msg.reason);
            }
            break;
          case 'session-expired':
            if (window.ChatSession && typeof window.ChatSession.check === 'function') {
              window.ChatSession.check();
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

    if (typeof BroadcastChannel === 'function') {
      try {
        sessionBc = new BroadcastChannel(SESSION_CHANNEL);
        sessionBc.onmessage = (e) => {
          if (shouldDeactivateForSessionEvent(e.data, tenantSlug)) {
            proxy.deactivate();
            if (window.ChatSession && typeof window.ChatSession.check === 'function') {
              window.ChatSession.check();
            }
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

    window.addEventListener('pageshow', (e) => {
      if (e.persisted && !explicitlyDeactivated && !fallback && !port) {
        reattachWorker();
      }
    });

    return proxy;
  }

  function create(options) {
    const username = currentUsername();
    const tenantSlug = currentTenantSlug();
    if (username && typeof SharedWorker === 'function') {
      try {
        return createShared(options || {}, username, tenantSlug);
      } catch (_) {
        // Fall through to direct per-tab native WebSocket client.
      }
    }
    return createDirect(options, tenantSlug, username);
  }

  return { create: create };
})();
