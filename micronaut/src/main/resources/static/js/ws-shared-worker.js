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
 * SharedWorker native JSON-over-WebSocket multiplexer (zero STOMP dependency): holds ONE
 * WebSocket connection per browser profile strictly partitioned by `ichat-ws-v3:{tenantSlug}:{username}`
 * and fans subscriptions/events out to every open tab in that same workspace.
 *
 * Key invariants:
 * - `ownerKey` locks this worker instance to its first `{tenantSlug}:{username}`; mismatched tabs
 *   are rejected immediately.
 * - `socket.onopen` clears `destSubs` and every port's `meta.subs` BEFORE broadcasting `connected`
 *   so tabs re-establish clean server-side subscriptions after reconnect (preventing stale sub IDs).
 * - Close code `1008` never auto-reconnects blindly (including `suspended`, `identity_relinked`,
 *   `forbidden`, `tenant_required`, `tenant_switched`); for `1008 token_expired`, the worker probes
 *   `GET /api/session` (triggering server-side OIDC org refresh), reconnects immediately if still
 *   authenticated in `ownerTenantSlug`, stops only on definitive `401`/`403` or parsed signed-out /
 *   switched responses, and retries the probe with capped backoff on transient network/5xx errors.
 */

const IDLE_GRACE_MS = 3000;
const LIVENESS_INTERVAL_MS = 30000;
const MAX_MISSED_PONGS = 2;
const EVENT_PREFIX = '{"op":"event","dest":"';
const BODY_MARKER = ',"body":';

/**
 * Zero-parse / zero-re-stringify extractor for the server's canonical event wire frame
 * `{"op":"event","dest":"<dest>","body":<body>}`. Avoids parsing and re-serializing every
 * message payload inside the SharedWorker before postMessage hands it to tabs.
 */
function extractEventFrame(raw) {
  if (!raw.startsWith(EVENT_PREFIX) || raw.charCodeAt(raw.length - 1) !== 125 /* '}' */) {
    return null;
  }
  const destStart = EVENT_PREFIX.length;
  const destEnd = raw.indexOf('"', destStart);
  if (destEnd < destStart) return null;
  const dest = raw.slice(destStart, destEnd);
  if (dest.indexOf('\\') !== -1) return null;
  if (!raw.startsWith(BODY_MARKER, destEnd + 1)) return null;
  const bodyStart = destEnd + 1 + BODY_MARKER.length;
  if (bodyStart >= raw.length - 1) return null;
  return {
    dest: dest,
    bodyStr: raw.slice(bodyStart, raw.length - 1),
  };
}

/** @type {Set<MessagePort>} */
const ports = new Set();
/** @type {Map<MessagePort, { activated: boolean, missedPongs: number, subs: Map<string, string> }>} */
const portMeta = new Map();
/** @type {Map<string, { subscribed: boolean, listeners: Map<MessagePort, Set<string>> }>} */
const destSubs = new Map();

let ws = null;
let brokerUrl = null;
let ownerKey = null;
let ownerTenantSlug = '';
let ownerUsername = '';
let isConnected = false;
let wantActive = false;
let reconnectDelayMs = 4000;
let probeRetryDelayMs = 4000;
let heartbeatIntervalMs = 25000;
let reconnectTimer = null;
let probeRetryTimer = null;
let heartbeatTimer = null;
let disconnectTimer = null;
let lastActivityAtMs = 0;
let missedPongs = 0;

function postSafe(port, msg) {
  try {
    port.postMessage(msg);
  } catch (e) {
    removePort(port);
  }
}

function broadcastActivated(msg) {
  for (const port of Array.from(ports)) {
    const meta = portMeta.get(port);
    if (meta && meta.activated) {
      postSafe(port, msg);
    }
  }
}

function wsSend(obj) {
  if (ws && ws.readyState === WebSocket.OPEN) {
    try {
      ws.send(JSON.stringify(obj));
    } catch (_) { /* ignore transient disconnect */ }
  }
}

function stopTimers() {
  if (heartbeatTimer) {
    clearInterval(heartbeatTimer);
    heartbeatTimer = null;
  }
  if (reconnectTimer) {
    clearTimeout(reconnectTimer);
    reconnectTimer = null;
  }
  if (probeRetryTimer) {
    clearTimeout(probeRetryTimer);
    probeRetryTimer = null;
  }
}

function probeSessionAndReconnect() {
  if (!wantActive) return;
  const scheduleProbeRetry = () => {
    if (!wantActive || probeRetryTimer) return;
    const delay = probeRetryDelayMs;
    probeRetryDelayMs = Math.min(30000, Math.max(reconnectDelayMs, probeRetryDelayMs * 2));
    probeRetryTimer = setTimeout(() => {
      probeRetryTimer = null;
      probeSessionAndReconnect();
    }, delay);
  };
  fetch('/api/session', { credentials: 'same-origin', cache: 'no-store' })
    .then((res) => {
      if (!wantActive) return;
      if (res.status === 401 || res.status === 403) {
        broadcastActivated({ type: 'session-expired' });
        return;
      }
      if (!res.ok) {
        // Transient 5xx/proxy error: retry with capped backoff so shared tabs never stall offline.
        scheduleProbeRetry();
        return;
      }
      return res.json().then((info) => {
        if (!wantActive) return;
        if (!info || typeof info !== 'object' || typeof info.authenticated !== 'boolean') {
          scheduleProbeRetry();
          return;
        }
        if (info.authenticated === true && info.hasTenant === true
            && (!ownerTenantSlug || info.tenantSlug === ownerTenantSlug)
            && (!ownerUsername || info.username === ownerUsername)) {
          probeRetryDelayMs = reconnectDelayMs;
          openSocket();
        } else {
          broadcastActivated({ type: 'session-expired' });
        }
      }, () => {
        scheduleProbeRetry();
      });
    })
    .catch(() => {
      scheduleProbeRetry();
    });
}

function appendIdleParam(url, idleMs) {
  const sep = url.includes('?') ? '&' : '?';
  return url + sep + 'idleMs=' + encodeURIComponent(String(idleMs));
}

function openSocket() {
  if (!wantActive || !brokerUrl) return;
  if (ws && (ws.readyState === WebSocket.CONNECTING || ws.readyState === WebSocket.OPEN)) {
    return;
  }
  isConnected = false;
  stopTimers();
  const idle = lastActivityAtMs > 0 ? Math.max(0, Date.now() - lastActivityAtMs) : 0;
  let socket;
  try {
    socket = new WebSocket(appendIdleParam(brokerUrl, idle));
  } catch (_) {
    scheduleReconnect();
    return;
  }
  ws = socket;

  socket.onopen = () => {
    if (socket !== ws) return;
    isConnected = true;
    missedPongs = 0;
    // Reset subscription tables on every fresh socket open so tabs re-subscribe cleanly via
    // onConnect rather than assuming server-side subscriptions survived a reconnect.
    destSubs.clear();
    for (const meta of portMeta.values()) {
      meta.subs.clear();
    }
    heartbeatTimer = setInterval(() => {
      if (ws !== socket || socket.readyState !== WebSocket.OPEN) return;
      if (missedPongs >= 2) {
        try { socket.close(4000, 'Heartbeat timeout'); } catch (_) { /* ignore */ }
        return;
      }
      missedPongs += 1;
      wsSend({ op: 'ping' });
    }, heartbeatIntervalMs);
    broadcastActivated({ type: 'connected' });
  };

  socket.onmessage = (evt) => {
    if (socket !== ws || typeof evt.data !== 'string') return;
    missedPongs = 0;
    const fast = extractEventFrame(evt.data);
    if (fast) {
      const entry = destSubs.get(fast.dest);
      if (!entry) return;
      for (const [port, subIds] of Array.from(entry.listeners.entries())) {
        for (const subId of subIds) {
          postSafe(port, { type: 'message', subId: subId, body: fast.bodyStr, headers: {} });
        }
      }
      return;
    }
    let frame;
    try {
      frame = JSON.parse(evt.data);
    } catch (_) {
      return;
    }
    if (!frame || typeof frame !== 'object') return;
    if (frame.op === 'event' && typeof frame.dest === 'string') {
      const entry = destSubs.get(frame.dest);
      if (!entry) return;
      const bodyStr = typeof frame.body === 'string' ? frame.body : JSON.stringify(frame.body);
      for (const [port, subIds] of Array.from(entry.listeners.entries())) {
        for (const subId of subIds) {
          postSafe(port, { type: 'message', subId: subId, body: bodyStr, headers: {} });
        }
      }
    } else if (frame.op === 'err') {
      broadcastActivated({
        type: 'stomp-error',
        headers: { message: frame.message || frame.code || 'WebSocket error' },
        body: frame.message || '',
      });
    }
  };

  socket.onerror = () => {
    if (socket !== ws) return;
    broadcastActivated({ type: 'ws-error' });
  };

  socket.onclose = (evt) => {
    if (socket !== ws) return;
    stopTimers();
    isConnected = false;
    ws = null;
    for (const entry of destSubs.values()) {
      entry.subscribed = false;
    }
    const code = evt ? evt.code : 1006;
    const reason = evt ? evt.reason : '';
    broadcastActivated({ type: 'ws-close', code: code, reason: reason });
    if (wantActive && code === 1008 && reason === 'token_expired') {
      probeRetryDelayMs = reconnectDelayMs;
      probeSessionAndReconnect();
      return;
    }
    // Do not auto-reconnect on 1008 Policy Violation (suspended / identity_relinked / forbidden / tenant_required).
    if (wantActive && code !== 1008) {
      scheduleReconnect();
    }
  };
}

function scheduleReconnect() {
  if (!wantActive || reconnectTimer) return;
  reconnectTimer = setTimeout(() => {
    reconnectTimer = null;
    openSocket();
  }, reconnectDelayMs);
}

function ensureSocket(url, reconnectDelay, heartbeatMs) {
  if (disconnectTimer) {
    clearTimeout(disconnectTimer);
    disconnectTimer = null;
  }
  wantActive = true;
  reconnectDelayMs = typeof reconnectDelay === 'number' && reconnectDelay > 0 ? reconnectDelay : 4000;
  heartbeatIntervalMs = typeof heartbeatMs === 'number' && heartbeatMs >= 5000 ? heartbeatMs : 25000;
  if (ws && brokerUrl === url) {
    if (ws.readyState === WebSocket.CLOSED || ws.readyState === WebSocket.CLOSING) {
      openSocket();
    }
    return;
  }
  if (ws) {
    const old = ws;
    ws = null;
    try { old.close(1000, 'Reconnecting'); } catch (_) { /* ignore */ }
  }
  brokerUrl = url;
  openSocket();
}

function addSubscription(port, subId, dest) {
  const meta = portMeta.get(port);
  if (!meta || !meta.activated) return;
  meta.subs.set(subId, dest);

  let entry = destSubs.get(dest);
  if (!entry) {
    entry = { subscribed: false, listeners: new Map() };
    destSubs.set(dest, entry);
  }
  let subSet = entry.listeners.get(port);
  if (!subSet) {
    subSet = new Set();
    entry.listeners.set(port, subSet);
  }
  subSet.add(subId);

  if (isConnected && !entry.subscribed) {
    entry.subscribed = true;
    wsSend({ op: 'sub', id: dest, dest: dest });
  }
}

function removeSubscription(port, subId) {
  const meta = portMeta.get(port);
  if (!meta) return;
  const dest = meta.subs.get(subId);
  if (!dest) return;
  meta.subs.delete(subId);

  const entry = destSubs.get(dest);
  if (!entry) return;
  const subSet = entry.listeners.get(port);
  if (subSet) {
    subSet.delete(subId);
    if (subSet.size === 0) entry.listeners.delete(port);
  }
  if (entry.listeners.size === 0) {
    if (entry.subscribed && isConnected) {
      wsSend({ op: 'unsub', id: dest, dest: dest });
    }
    destSubs.delete(dest);
  }
}

function removePort(port) {
  if (!ports.has(port)) return;
  const meta = portMeta.get(port);
  if (meta) {
    for (const subId of Array.from(meta.subs.keys())) {
      removeSubscription(port, subId);
    }
  }
  ports.delete(port);
  portMeta.delete(port);
  try { port.close(); } catch (_) { /* ignore */ }

  if (ports.size === 0 && (ws || wantActive) && !disconnectTimer) {
    disconnectTimer = setTimeout(() => {
      disconnectTimer = null;
      if (ports.size === 0) {
        wantActive = false;
        stopTimers();
        isConnected = false;
        const s = ws;
        ws = null;
        brokerUrl = null;
        if (s) {
          try { s.close(1000, 'Idle'); } catch (_) { /* ignore */ }
        }
      }
    }, IDLE_GRACE_MS);
  }
}

function deactivateAll() {
  if (disconnectTimer) {
    clearTimeout(disconnectTimer);
    disconnectTimer = null;
  }
  wantActive = false;
  stopTimers();
  isConnected = false;
  destSubs.clear();
  for (const port of Array.from(ports)) {
    const meta = portMeta.get(port);
    if (meta && meta.activated) {
      try { port.postMessage({ type: 'deactivated' }); } catch (_) { /* ignore */ }
    }
    try { port.close(); } catch (_) { /* ignore */ }
  }
  ports.clear();
  portMeta.clear();
  if (ws) {
    const s = ws;
    ws = null;
    brokerUrl = null;
    try { s.close(1000, 'Deactivated'); } catch (_) { /* ignore */ }
  }
}

setInterval(() => {
  for (const port of Array.from(ports)) {
    const meta = portMeta.get(port);
    if (!meta) continue;
    if (meta.missedPongs >= MAX_MISSED_PONGS) {
      try { port.postMessage({ type: 'reaped' }); } catch (_) { /* ignore */ }
      removePort(port);
      continue;
    }
    meta.missedPongs += 1;
    postSafe(port, { type: 'ping' });
  }
}, LIVENESS_INTERVAL_MS);

function parseOutboundBody(raw) {
  if (raw == null || raw === '') return null;
  if (typeof raw !== 'string') return raw;
  try {
    return JSON.parse(raw);
  } catch (_) {
    return raw;
  }
}

self.onconnect = (event) => {
  const port = event.ports[0];
  ports.add(port);
  portMeta.set(port, { activated: false, missedPongs: 0, subs: new Map() });

  port.onmessage = (e) => {
    const msg = e.data;
    if (!msg || typeof msg !== 'object') return;
    const meta = portMeta.get(port);
    if (!meta) return;
    meta.missedPongs = 0;

    switch (msg.type) {
      case 'pong':
        break;
      case 'activate': {
        const key = (typeof msg.ownerKey === 'string' && msg.ownerKey)
          ? msg.ownerKey
          : (typeof msg.username === 'string' ? msg.username : '');
        if (!key) {
          removePort(port);
          break;
        }
        if (ownerKey !== null && ownerKey !== key) {
          removePort(port);
          break;
        }
        ownerKey = key;
        if (typeof msg.tenantSlug === 'string' && msg.tenantSlug) {
          ownerTenantSlug = msg.tenantSlug;
        }
        if (typeof msg.username === 'string' && msg.username) {
          ownerUsername = msg.username;
        }
        const reportedIdle = Math.max(0, Number(msg.idleMs) || 0);
        const reportedActivityAt = Date.now() - reportedIdle;
        if (reportedActivityAt > lastActivityAtMs) {
          lastActivityAtMs = reportedActivityAt;
        }
        const alreadyActivated = meta.activated;
        meta.activated = true;
        ensureSocket(msg.brokerURL, msg.reconnectDelay, msg.heartbeatMs);
        if (isConnected && !alreadyActivated) {
          postSafe(port, { type: 'connected' });
        }
        break;
      }
      case 'subscribe':
        if (!meta.activated) break;
        addSubscription(port, msg.subId, msg.destination);
        break;
      case 'unsubscribe':
        if (!meta.activated) break;
        removeSubscription(port, msg.subId);
        break;
      case 'publish':
        if (!meta.activated) break;
        if (typeof msg.destination === 'string'
            && (msg.destination === '/app/presence/activity'
                || msg.destination.startsWith('/app/channels/')
                || msg.destination.startsWith('/app/conversations/'))) {
          lastActivityAtMs = Date.now();
        }
        if (isConnected) {
          wsSend({ op: 'send', dest: msg.destination, body: parseOutboundBody(msg.body) });
        }
        break;
      case 'deactivate':
        if (msg.global) {
          deactivateAll();
        } else {
          removePort(port);
        }
        break;
      case 'tab-close':
        removePort(port);
        break;
      default:
        break;
    }
  };

  port.start();
};
