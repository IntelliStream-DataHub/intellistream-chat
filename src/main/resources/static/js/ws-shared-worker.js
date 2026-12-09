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
 * SharedWorker STOMP multiplexer: holds ONE WebSocket / STOMP connection per browser profile
 * (strictly partitioned by username) and fans subscriptions/frames out to every open tab.
 *
 * Benefits:
 *  - N open tabs per user -> 1 active WebSocket connection on the server (2x-5x connection capacity)
 *  - Reference-counted destinations -> 1 /topic/presence, 1 /topic/users, 1 /user/queue/* per user
 *  - 3s navigation grace window -> clicking between channels/DMs reuses the same live socket with
 *    zero handshake churn and no OFFLINE/ONLINE presence flicker
 *  - Worker-native timers -> heartbeats are never throttled when all tabs are backgrounded
 */
/* global importScripts, StompJs */

importScripts('/js/vendor/stomp.umd.min.js?v=7.5.0');

const IDLE_GRACE_MS = 3000;
const LIVENESS_INTERVAL_MS = 30000;
const MAX_MISSED_PONGS = 2;

/** @type {Set<MessagePort>} */
const ports = new Set();
/** @type {Map<MessagePort, { activated: boolean, missedPongs: number, subs: Map<string, string> }>} */
const portMeta = new Map();
/**
 * Destination -> { stompSub: { unsubscribe: Function } | null, listeners: Map<MessagePort, Set<string>> }
 * @type {Map<string, { stompSub: any, listeners: Map<MessagePort, Set<string>> }>}
 */
const destSubs = new Map();

let stomp = null;
let brokerUrl = null;
let ownerUsername = null;
let isConnected = false;
let disconnectTimer = null;
let lastActivityAtMs = 0;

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

function ensureStomp(url, reconnectDelay, heartbeatMs) {
  if (disconnectTimer) {
    clearTimeout(disconnectTimer);
    disconnectTimer = null;
  }
  if (stomp && brokerUrl === url) {
    if (!stomp.active) stomp.activate();
    return;
  }
  if (stomp) {
    try { stomp.deactivate(); } catch (_) { /* ignore */ }
  }
  brokerUrl = url;
  const hb = typeof heartbeatMs === 'number' && heartbeatMs >= 5000 ? heartbeatMs : 25000;
  const client = new StompJs.Client({
    brokerURL: url,
    reconnectDelay: typeof reconnectDelay === 'number' && reconnectDelay > 0 ? reconnectDelay : 4000,
    heartbeatIncoming: hb,
    heartbeatOutgoing: hb,
    beforeConnect: (c) => {
      // Compute idle time dynamically on every connect/reconnect so a reconnecting idle tab does
      // not report a stale 0ms from initial page load and flash the user back to ACTIVE.
      const idle = lastActivityAtMs > 0 ? Math.max(0, Date.now() - lastActivityAtMs) : 0;
      c.connectHeaders = { 'idle-ms': String(idle) };
    },
  });
  stomp = client;

  client.onConnect = () => {
    if (client !== stomp) return;
    isConnected = true;
    // Previous socket's server-side subscriptions died with the socket; each activated tab will
    // re-subscribe cleanly inside its onConnect handler (and backfill missed messages).
    destSubs.clear();
    for (const meta of portMeta.values()) {
      meta.subs.clear();
    }
    broadcastActivated({ type: 'connected' });
  };

  client.onWebSocketClose = (evt) => {
    if (client !== stomp) return;
    isConnected = false;
    for (const entry of destSubs.values()) {
      entry.stompSub = null;
    }
    broadcastActivated({ type: 'ws-close', code: evt ? evt.code : 1006, reason: evt ? evt.reason : '' });
  };

  client.onWebSocketError = () => {
    if (client !== stomp) return;
    broadcastActivated({ type: 'ws-error' });
  };

  client.onStompError = (frame) => {
    if (client !== stomp) return;
    broadcastActivated({
      type: 'stomp-error',
      headers: frame ? frame.headers : {},
      body: frame ? frame.body : '',
    });
  };

  client.activate();
}

function subscribeDestination(dest, entry) {
  if (!stomp || !isConnected) return null;
  return stomp.subscribe(dest, (frame) => {
    const body = frame.body;
    const headers = frame.headers || {};
    for (const [port, subIds] of Array.from(entry.listeners.entries())) {
      for (const subId of subIds) {
        postSafe(port, { type: 'message', subId: subId, body: body, headers: headers });
      }
    }
  });
}

function addSubscription(port, subId, dest) {
  const meta = portMeta.get(port);
  if (!meta || !meta.activated) return;
  meta.subs.set(subId, dest);

  let entry = destSubs.get(dest);
  if (!entry) {
    entry = { stompSub: null, listeners: new Map() };
    destSubs.set(dest, entry);
  }
  let subSet = entry.listeners.get(port);
  if (!subSet) {
    subSet = new Set();
    entry.listeners.set(port, subSet);
  }
  subSet.add(subId);

  if (isConnected && !entry.stompSub) {
    entry.stompSub = subscribeDestination(dest, entry);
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
    if (entry.stompSub) {
      try { entry.stompSub.unsubscribe(); } catch (_) { /* ignore */ }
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

  if (ports.size === 0 && stomp && !disconnectTimer) {
    disconnectTimer = setTimeout(() => {
      disconnectTimer = null;
      if (ports.size === 0 && stomp) {
        isConnected = false;
        const s = stomp;
        stomp = null;
        brokerUrl = null;
        try { s.deactivate(); } catch (_) { /* ignore */ }
      }
    }, IDLE_GRACE_MS);
  }
}

function deactivateAll() {
  if (disconnectTimer) {
    clearTimeout(disconnectTimer);
    disconnectTimer = null;
  }
  isConnected = false;
  for (const entry of destSubs.values()) {
    if (entry.stompSub) {
      try { entry.stompSub.unsubscribe(); } catch (_) { /* ignore */ }
    }
  }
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
  if (stomp) {
    const s = stomp;
    stomp = null;
    brokerUrl = null;
    try { s.deactivate(); } catch (_) { /* ignore */ }
  }
}

// Reap crashed/killed or Chromium-frozen tabs whose pagehide never fired; notify them with
// 'reaped' before closing so a thawed tab can transparently re-attach instead of turning zombie.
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
        if (typeof msg.username !== 'string' || !msg.username) {
          removePort(port);
          break;
        }
        // Fail closed on any cross-user mismatch so a worker can never share a socket across accounts.
        if (ownerUsername !== null && ownerUsername !== msg.username) {
          removePort(port);
          break;
        }
        ownerUsername = msg.username;
        const reportedIdle = Math.max(0, Number(msg.idleMs) || 0);
        const reportedActivityAt = Date.now() - reportedIdle;
        if (reportedActivityAt > lastActivityAtMs) {
          lastActivityAtMs = reportedActivityAt;
        }
        const alreadyActivated = meta.activated;
        meta.activated = true;
        ensureStomp(msg.brokerURL, msg.reconnectDelay, msg.heartbeatMs);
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
        if (stomp && isConnected) {
          try {
            stomp.publish({
              destination: msg.destination,
              body: msg.body || '',
              headers: msg.headers || {},
            });
          } catch (_) { /* ignore transient disconnect */ }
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
