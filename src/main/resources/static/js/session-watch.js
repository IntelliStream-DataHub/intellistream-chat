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
 * window.ChatSession — notices that the session has ended and says so.
 *
 * A signed-out tab does not look signed out. The sidebar is still drawn, the composer still accepts
 * text, and every request the page makes is answered with a 302 to Keycloak that fetch follows
 * transparently and resolves as a 200 full of login-page HTML. Nothing throws. The socket is dead,
 * so no new message ever arrives, and the first honest feedback the user gets is a send that
 * silently does nothing — or, worse, a page that looks current and is hours stale.
 *
 * So: ask GET /api/session, which is permitAll and can therefore answer "no", and when it does,
 * put an unmissable bar on the page with a button that reloads. Reloading is the whole fix — the
 * page bounces through Keycloak, and if the SSO session is still alive it comes straight back to
 * where the user was, because SecurityConfig's request cache saved the page they were on.
 *
 * Three things it deliberately does not do:
 *
 *   - It does not poll a hidden tab. A forgotten background tab holding a session open forever is
 *     the failure mode this kind of watchdog usually introduces, and a tab nobody is looking at
 *     does not need to know.
 *   - It does not treat a failed request as a lost session. Offline, a flaky network and a
 *     restarting server all look like this, and telling somebody they have been signed out when
 *     they have not is worse than the silence it replaces.
 *   - It does not sign anybody out. Ending the session on a timer is idle-logout.js's job; this
 *     file only reports what has already happened.
 */
window.ChatSession = (function () {
  'use strict';

  const POLL_MS = 60 * 1000;
  const SESSION_CHANNEL = 'ichat-session';
  const SWITCHER_ITEM_SELECTOR = '[role="menuitem"], [role="menuitemradio"]';

  const meta = (name) => document.querySelector('meta[name="' + name + '"]')?.content || '';

  // Who the server rendered this page for. A session that is valid but belongs to somebody else —
  // an account switch in another tab — is just as stale as no session, and reads as "still signed
  // in" to anything that only checks a boolean.
  const pageUser = meta('me-username');
  // Which workspace (tenant) this tab was rendered for. Empty in legacy single-tenant Spring Boot
  // mode, in which case all multi-tenant hooks below stay complete no-ops.
  const pageTenant = meta('me-tenant-slug');
  const pageTenantName = meta('me-tenant-name');

  const rawFetch = typeof window.fetch === 'function' ? window.fetch.bind(window) : null;

  let timer = null;
  let announced = false;
  let sessionBc = null;

  // ---------- The bar ----------

  /**
   * Built here rather than rendered by Thymeleaf and hidden, because the server cannot render a
   * page for a session that has already expired — by the time this is needed, a fresh page load is
   * exactly the thing that is no longer possible.
   */
  const announce = (kind) => {
    if (announced) return;
    announced = true;
    stop();
    // Tear down any live STOMP / SharedWorker socket immediately so a signed-out or
    // account-switched tab stops receiving frames rather than staying attached.
    window.dispatchEvent(new CustomEvent('chat:signed-out'));

    const bar = document.createElement('div');
    bar.id = 'session-lost';
    bar.className = 'session-lost';
    bar.setAttribute('role', 'alert');
    bar.setAttribute('data-reason', kind || 'lost');

    const text = document.createElement('p');
    text.className = 'session-lost-text';
    const strong = document.createElement('strong');
    let primaryAction = null;
    if (kind === 'suspended') {
      strong.textContent = 'Your account has been suspended.';
      if (pageTenant) {
        // Use workspace-neutral copy because /api/session intentionally omits X-Tenant: if another
        // tab switched the session into a different org where the user is suspended, naming
        // pageTenant here would blame the wrong workspace.
        text.append(strong, document.createTextNode(
            ' Access to your active workspace has been disabled by an administrator.'
            + ' Switch to another workspace or contact your administrator.'));
      } else {
        text.append(strong, document.createTextNode(
            ' Access to this workspace has been disabled by an administrator.'
            + ' Contact an administrator if you think this is a mistake, or reload to check again.'));
      }
    } else if (kind === 'tenant-switched') {
      strong.textContent = 'You switched workspaces.';
      const shown = pageTenantName || pageTenant;
      text.append(strong, document.createTextNode(
          ' This tab is still showing ' + (shown ? shown + '’s' : 'another workspace’s')
          + ' view. Reload to open the active workspace.'));
    } else if (kind === 'identity-relinked') {
      strong.textContent = 'Your account sign-in was updated.';
      text.append(strong, document.createTextNode(
          ' Live updates paused after your account was linked to a new sign-in.'
          + ' Reload to reconnect.'));
    } else if (kind === 'switched') {
      strong.textContent = 'You are signed in as someone else.';
      text.append(strong, document.createTextNode(
          ' This tab is still showing ' + (pageUser ? '@' + pageUser + '’s' : 'another account’s')
          + ' view. Reload to catch up.'));
    } else {
      strong.textContent = 'You have been signed out.';
      text.append(strong, document.createTextNode(
          ' New messages have stopped arriving and anything you send here will not go through.'
          + ' Reload to sign back in — you will come back to this page.'));
    }

    const button = document.createElement('button');
    button.type = 'button';
    button.className = 'session-lost-reload';
    button.textContent = 'Reload';
    button.addEventListener('click', () => {
      if (kind === 'tenant-switched') {
        // Navigate to /channels rather than reloading a channel/DM ID that only exists in the old workspace.
        window.location.assign('/channels');
      } else {
        window.location.reload();
      }
    });

    if (kind === 'suspended' && pageTenant) {
      // /workspaces stays reachable even when suspended in the current workspace so a multi-org
      // user can switch to another organization where they remain active.
      const switchBtn = document.createElement('button');
      switchBtn.type = 'button';
      switchBtn.className = 'session-lost-reload';
      switchBtn.textContent = 'Switch workspace';
      switchBtn.addEventListener('click', () => {
        window.location.assign('/workspaces');
      });
      bar.append(text, switchBtn, button);
      primaryAction = switchBtn;
    } else {
      bar.append(text, button);
      primaryAction = button;
    }
    document.body.classList.add('has-session-lost');
    document.body.appendChild(bar);
    // Focus the primary action. The bar is an alert, so a screen reader announces it
    // regardless; this is for everybody else who just alt-tabbed back.
    primaryAction.focus({ preventScroll: true });
  };

  // ---------- Multi-tenant stale-tab guard ----------

  const notifyTenantSwitch = (nextSlug) => {
    if (typeof BroadcastChannel !== 'function') return;
    try {
      const bc = new BroadcastChannel(SESSION_CHANNEL);
      bc.postMessage({ type: 'tenant-switch', tenantSlug: nextSlug || '' });
      bc.close();
    } catch (_) { /* ignore */ }
  };

  const handleTenantConflict = async (res) => {
    if (!res || res.status !== 409) return false;
    try {
      const body = typeof res.clone === 'function' ? await res.clone().json() : await res.json();
      if (body && body.code === 'tenant_switched') {
        announce('tenant-switched');
        return true;
      }
    } catch (_) { /* non-JSON 409 */ }
    return false;
  };

  const handleSuspendedResponse = async (res) => {
    if (!res || res.status !== 403 || typeof res.clone !== 'function') return false;
    try {
      const body = await res.clone().json();
      if (body && body.code === 'account_suspended') {
        announce('suspended');
        return true;
      }
    } catch (_) { /* non-JSON 403 */ }
    return false;
  };

  // When a tenant slug is present on the page, attach X-Tenant automatically on every same-origin
  // /api/** fetch (except /api/session) and surface 409 tenant_switched and 403 account_suspended
  // responses immediately. Completely skipped when me-tenant-slug is absent (single-tenant mode).
  if (pageTenant && rawFetch) {
    const isTenantApiUrl = (input) => {
      let rawUrl = '';
      if (typeof input === 'string') rawUrl = input;
      else if (input instanceof URL) rawUrl = input.href;
      else if (input && typeof input.url === 'string') rawUrl = input.url;
      if (!rawUrl) return false;
      try {
        const baseOrigin = (window.location && window.location.origin) ? window.location.origin : '';
        if (!baseOrigin) return false;
        const parsed = new URL(rawUrl, baseOrigin);
        if (parsed.origin !== baseOrigin) return false;
        // Exclude /api/session from X-Tenant injection: it is the probe used to discover the
        // server's actual active workspace, sign-out state, or live suspension. Sending a stale
        // tab's X-Tenant header to /api/session would conflict with the probe itself.
        if (parsed.pathname === '/api/session') return false;
        return parsed.pathname === '/api' || parsed.pathname.startsWith('/api/');
      } catch (_) {
        return false;
      }
    };

    window.fetch = function (input, init) {
      if (!isTenantApiUrl(input)) {
        return rawFetch(input, init);
      }
      const nextInit = init ? Object.assign({}, init) : {};
      const baseHeaders = nextInit.headers !== undefined
          ? nextInit.headers
          : (typeof Request === 'function' && input instanceof Request ? input.headers : undefined);
      const hdrs = new Headers(baseHeaders || undefined);
      if (!hdrs.has('X-Tenant')) {
        hdrs.set('X-Tenant', pageTenant);
      }
      nextInit.headers = hdrs;
      return rawFetch(input, nextInit).then((res) => {
        if (res && res.status === 409) {
          handleTenantConflict(res);
        } else if (res && res.status === 403) {
          handleSuspendedResponse(res);
        }
        return res;
      });
    };
  }

  // Cross-tab workspace-switch coordination via BroadcastChannel:
  // 1. A tab broadcasts { type: 'tenant-switch', tenantSlug: pageTenant } only AFTER the server
  //    has rendered a page in that workspace (never optimistically on form submit, so a failed
  //    POST /workspaces/switch cannot poison other tabs).
  // 2. Receiving tabs with a different pageTenant treat the broadcast solely as a wakeup hint and
  //    verify against GET /api/session via check(), so a slow-loading tab from an older workspace
  //    cannot falsely lock out a tab in the newly active workspace.
  if (pageTenant && typeof BroadcastChannel === 'function') {
    try {
      sessionBc = new BroadcastChannel(SESSION_CHANNEL);
      sessionBc.onmessage = (e) => {
        const data = e && e.data;
        if (!data || typeof data !== 'object') return;
        if (data.type === 'tenant-switch' || data.type === 'workspace-switched') {
          if (!data.tenantSlug || data.tenantSlug !== pageTenant) {
            // Treat cross-tab broadcasts as a hint and verify against /api/session so a
            // slow-loading tab from a previous workspace can never lock out the active workspace.
            check();
          }
        }
      };
      // Announce the active workspace only after the server has actually rendered a page in it.
      // Same-tenant tabs ignore this message, while any stale tab still open in a previous
      // workspace (whether switched via the topbar dropdown or via /workspaces) is notified
      // without risking false positives from failed switch POSTs.
      sessionBc.postMessage({ type: 'tenant-switch', tenantSlug: pageTenant });
    } catch (_) { /* ignore */ }
  }

  // ---------- Workspace switcher dropdown (click-pin + keyboard + BroadcastChannel) ----------

  const wireWorkspaceSwitcher = () => {
    const wrap = document.getElementById('workspace-switcher');
    const btn = document.getElementById('workspace-switcher-btn');
    const menu = document.getElementById('workspace-switcher-menu');
    if (!wrap || !btn || !menu || wrap.dataset.wsWired) return;
    wrap.dataset.wsWired = '1';

    let focusedIdx = -1;
    const hoverCapable = !window.matchMedia || window.matchMedia('(hover: hover)').matches;
    const menuItems = () => Array.from(menu.querySelectorAll(SWITCHER_ITEM_SELECTOR));
    const isShown = () => wrap.classList.contains('is-open') || (hoverCapable && wrap.matches(':hover'));

    const open = (focusFirst) => {
      wrap.classList.add('is-open');
      btn.setAttribute('aria-expanded', 'true');
      if (focusFirst) focusAt(0);
    };

    const close = (refocusBtn) => {
      wrap.classList.remove('is-open');
      btn.setAttribute('aria-expanded', 'false');
      focusedIdx = -1;
      if (refocusBtn) btn.focus();
    };

    const focusAt = (idx) => {
      const list = menuItems();
      if (!list.length) return;
      focusedIdx = (idx + list.length) % list.length;
      list[focusedIdx].focus();
    };

    btn.addEventListener('click', (e) => {
      e.preventDefault();
      e.stopPropagation();
      if (wrap.classList.contains('is-open')) close(false);
      else open(false);
    });

    btn.addEventListener('keydown', (e) => {
      if (e.key === 'ArrowDown') {
        e.preventDefault();
        e.stopPropagation();
        open(true);
      } else if (e.key === 'Enter' || e.key === ' ') {
        e.preventDefault();
        e.stopPropagation();
        if (wrap.classList.contains('is-open')) close(false);
        else open(true);
      }
    });

    document.addEventListener('click', (e) => {
      if (!wrap.classList.contains('is-open')) return;
      const target = e.target instanceof Element ? e.target : null;
      if (target && wrap.contains(target)) return;
      close(false);
    });

    document.addEventListener('keydown', (e) => {
      if (!isShown()) return;
      if (e.key === 'Escape') {
        const wasPinned = wrap.classList.contains('is-open');
        if (!wasPinned) return;
        e.preventDefault();
        close(true);
      } else if (e.key === 'ArrowDown') {
        e.preventDefault();
        focusAt(focusedIdx + 1);
      } else if (e.key === 'ArrowUp') {
        e.preventDefault();
        focusAt(focusedIdx - 1);
      } else if (e.key === 'Home') {
        e.preventDefault();
        focusAt(0);
      } else if (e.key === 'End') {
        e.preventDefault();
        focusAt(menuItems().length - 1);
      }
    });
  };

  if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', wireWorkspaceSwitcher);
  } else {
    wireWorkspaceSwitcher();
  }

  // ---------- The probe ----------

  /**
   * One check. Resolves to true while the session is good, false once it is not, and null when we
   * could not tell — which is treated as "no news", never as a lost session.
   */
  const check = async () => {
    if (announced || !rawFetch) return false;
    let status;
    try {
      const res = await rawFetch('/api/session', {
        credentials: 'same-origin',
        headers: { Accept: 'application/json' },
        cache: 'no-store',
      });
      // When an account is suspended mid-session, WsHub closes the WebSocket with 1008 and
      // shared-stomp.js calls ChatSession.check(). SuspensionEnforcementFilter answers
      // GET /api/session with 403 {"code":"account_suspended"} — surface it instead of
      // treating !res.ok as a transient network error and leaving the tab silently dead.
      if (res.status === 403) {
        try {
          const err = await res.json();
          if (err && err.code === 'account_suspended') {
            announce('suspended');
            return false;
          }
        } catch (_) { /* non-JSON 403 */ }
        return null;
      }
      if (!res.ok) return null;
      status = await res.json();
    } catch (offlineOrRestarting) {
      return null;
    }

    if (!status || typeof status.authenticated !== 'boolean') return null;
    if (!status.authenticated) {
      announce('lost');
      return false;
    }
    if (pageUser && status.username && status.username !== pageUser) {
      announce('switched');
      return false;
    }
    if (pageTenant) {
      if (status.hasTenant === false) {
        announce('tenant-switched');
        return false;
      }
      if (status.tenantSlug && status.tenantSlug !== pageTenant) {
        announce('tenant-switched');
        return false;
      }
    }
    return true;
  };

  // ---------- Scheduling ----------

  const stop = () => {
    if (timer) clearInterval(timer);
    timer = null;
  };

  const start = () => {
    if (timer || announced) return;
    timer = setInterval(check, POLL_MS);
  };

  // Visible tabs poll; hidden ones do not. Coming back to a tab is also the moment the answer is
  // most likely to have changed and most worth knowing — a laptop reopened after lunch — so
  // becoming visible checks immediately rather than waiting out the interval.
  document.addEventListener('visibilitychange', () => {
    if (document.visibilityState === 'visible') {
      check();
      start();
    } else {
      stop();
    }
  });

  // Regaining the network is the other moment worth a look: whatever happened while offline, this
  // is the first point at which we can find out.
  window.addEventListener('online', check);

  if (document.visibilityState === 'visible') start();

  return {
    check: check,
    announce: announce,
    stop: stop,
    notifyTenantSwitch: notifyTenantSwitch,
    handleTenantConflict: handleTenantConflict,
  };
})();
