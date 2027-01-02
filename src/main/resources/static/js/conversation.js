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
 * Direct-message page client. Subscribes to /topic/conversations/{id} and posts
 * to /app/conversations/{id}/send via STOMP. Mirrors the channel chat patterns in
 * chat.js: messages render with reactions, edit/delete buttons, attachment trays
 * and threads.
 *
 * Threads used to be channel-only, and the reason given was that a DM is a simpler
 * surface. It is not: a DM gets long and busy exactly the way a channel does, and
 * when it does, the room three pixels to its left is visibly better at it. The
 * panel, its composer and its stale-request guard are ChatKit.createThreadPanel —
 * shared with the channel page by construction rather than by copy.
 */
(function () {
  const meta = (name) => document.querySelector(`meta[name="${name}"]`)?.content || '';
  const csrfToken = meta('_csrf');
  const csrfHeader = meta('_csrf_header');
  const myUsername = meta('me-username');
  const tenantSlug = window.ChatKit?.tenantSlug ? window.ChatKit.tenantSlug() : meta('me-tenant-slug');
  const isAdmin = meta('me-is-admin') === 'true';
  const conversationId = meta('active-conversation-id');
  const lastReadAt = meta('conversation-last-read-at');
  const isSoloConversation = meta('conversation-solo') === 'true';
  const accountNotifyDefault = meta('me-notify-default') || 'MENTIONS';
  if (!conversationId) return;

  const messagesEl = document.getElementById('messages');
  const composer = document.getElementById('composer');
  const input = document.getElementById('composer-input');

  const headers = () => {
    const h = { 'Content-Type': 'application/json', 'Accept': 'application/json' };
    if (csrfToken && csrfHeader) h[csrfHeader] = csrfToken;
    if (tenantSlug) h['X-Tenant'] = tenantSlug;
    return h;
  };

  // Shared utilities live in chat-kit.js (window.ChatKit) — destructure for terseness.
  const {
    backfillAvatarColors,
    buildAvatarEl,
    appendAuthorHandle,
    applyThreadIndicator,
    createThreadPanel,
    dayKey,
    formatTime,
    insertAtCursor,
    wireAutoResize,
    wireAllFormatToolbars,
    wireLivePreview,
    openEmojiPicker,
  } = window.ChatKit;
  backfillAvatarColors();

  const MAX_LIVE_MESSAGES = 400;

  // O(1) tail lookup walking backwards from lastElementChild instead of querySelectorAll().
  const lastMessageEl = () => {
    for (let el = messagesEl?.lastElementChild; el; el = el.previousElementSibling) {
      if (el.classList.contains('message')) return el;
    }
    return null;
  };

  const TAIL_SLACK_PX = 120;
  /**
   * Whether the reader is parked at the newest message, so late layout growth (an image arriving,
   * initial paint settling) should keep them there — and never yank someone reading back up the
   * conversation when a {@code loading="lazy"} image near the top finally loads.
   */
  let followingTail = true;
  let stuckScrollTop = null;
  messagesEl?.addEventListener('scroll', () => {
    const cur = messagesEl.scrollTop;
    if (stuckScrollTop !== null && Math.abs(cur - stuckScrollTop) <= 1) {
      stuckScrollTop = null;
      return;
    }
    stuckScrollTop = null;
    followingTail = messagesEl.scrollHeight - cur - messagesEl.clientHeight < TAIL_SLACK_PX;
  }, { passive: true });
  const stickToTail = () => {
    if (!messagesEl) return;
    const prev = messagesEl.scrollTop;
    messagesEl.scrollTop = messagesEl.scrollHeight;
    if (messagesEl.scrollTop !== prev) {
      stuckScrollTop = messagesEl.scrollTop;
    }
    followingTail = true;
  };
  const stickIfFollowingTail = () => { if (followingTail) stickToTail(); };
  const stickToBottomThroughImageLoads = (roots) => {
    stickToTail();
    const list = Array.isArray(roots) ? roots : [roots];
    list.forEach((root) => root?.querySelectorAll('img').forEach((img) => {
      if (img.complete) return;
      img.addEventListener('load', stickIfFollowingTail, { once: true });
      img.addEventListener('error', stickIfFollowingTail, { once: true });
    }));
  };

  /**
   * Safari scroll-anchoring fallback for lazy images above the viewport (see chat/index.js).
   * Browsers supporting CSS overflow-anchor compensate automatically; skip them to avoid moving
   * the viewport twice.
   */
  const FLOW_IMAGE_SELECTOR = '.attachment-image img, .link-preview-image, .message-body img';
  const nativeScrollAnchoring = typeof CSS !== 'undefined' && CSS.supports?.('overflow-anchor', 'auto');
  const holdViewThroughImageLoads = (rows) => {
    if (nativeScrollAnchoring || !messagesEl) return;
    rows.forEach((li) => li.querySelectorAll(FLOW_IMAGE_SELECTOR).forEach((img) => {
      if (img.complete) return;
      const before = img.offsetHeight;
      const settle = () => {
        if (!img.isConnected) return;
        const grown = img.offsetHeight - before;
        if (!grown) return;
        if (img.getBoundingClientRect().bottom - grown <= messagesEl.getBoundingClientRect().top) {
          messagesEl.scrollTop += grown;
        }
      };
      img.addEventListener('load', settle, { once: true });
      img.addEventListener('error', settle, { once: true });
    }));
  };

  const trimOldestIfAtTail = () => {
    if (!messagesEl) return;
    const rows = messagesEl.querySelectorAll(':scope > li.message');
    if (rows.length <= MAX_LIVE_MESSAGES) return;
    const dropCount = rows.length - MAX_LIVE_MESSAGES;
    for (let i = 0; i < dropCount; i++) rows[i].remove();
  };

  const buildMessageLi = (msg, prevDay, prevAuthor) => {
    const created = new Date(msg.createdAt);
    const curDay = dayKey(created);
    const sameAuthor = prevAuthor === msg.authorUsername && curDay === prevDay;
    const li = document.createElement('li');
    li.className = 'message' + (sameAuthor ? ' grouped' : '');
    li.dataset.id = msg.id;
    li.dataset.createdAt = msg.createdAt;
    li.dataset.author = msg.authorUsername;
    li.dataset.day = curDay;

    const name = msg.authorDisplayName || msg.authorUsername;
    const avatar = buildAvatarEl({
      username: msg.authorUsername,
      letter: (name || '?').slice(0, 1).toUpperCase(),
      hasAvatar: msg.authorHasAvatar,
      avatarVersion: msg.authorAvatarVersion,
    });

    const right = document.createElement('div');
    const meta = document.createElement('div');
    meta.className = 'message-meta';
    const author = document.createElement('span');
    author.className = 'author';
    author.dataset.author = msg.authorUsername;
    author.textContent = name;
    const time = document.createElement('time');
    time.textContent = formatTime(created);
    meta.append(author, time);
    right.appendChild(meta);

    li.dataset.bodyMarkdown = msg.bodyMarkdown || '';
    if (msg.editedAt) {
      const tag = document.createElement('span');
      tag.className = 'edited-tag';
      tag.textContent = '(edited)';
      meta.appendChild(tag);
    }

    if (msg.bodyMarkdown) {
      const body = window.ChatKit.buildMessageBodyEl(msg.bodyHtml);
      right.appendChild(body);
    }

    const preview = window.ChatKit.buildLinkPreviewEl(msg.linkPreview);
    if (preview) right.appendChild(preview);

    if (msg.attachments && msg.attachments.length) {
      right.appendChild(window.ChatKit.buildAttachmentTray(msg.attachments));
    }

    if (msg.reactions && msg.reactions.length) {
      right.appendChild(renderReactionTray(msg.reactions));
    }
    if (msg.replyCount > 0) {
      right.appendChild(window.ChatKit.buildThreadIndicator(msg.replyCount));
    }

    li.append(avatar, right);
    return { li, curDay };
  };

  /**
   * Append several messages as one piece of work: measure once, build off-document in a single
   * DocumentFragment with O(1) Set dedupe, insert once, scroll once.
   */
  const appendMessages = (rows) => {
    if (!rows || rows.length === 0 || !messagesEl) return;
    const nearBottom =
        messagesEl.scrollHeight - messagesEl.scrollTop - messagesEl.clientHeight < TAIL_SLACK_PX;
    const seen = new Set();
    messagesEl.querySelectorAll('li.message[data-id]').forEach((li) => seen.add(li.dataset.id));
    const prevEl = lastMessageEl();
    let prevDay = prevEl ? prevEl.dataset.day : null;
    let prevAuthor = prevEl ? prevEl.dataset.author : null;
    const frag = document.createDocumentFragment();
    const attached = [];
    for (const msg of rows) {
      if (!msg || !msg.id) continue;
      if (msg.parentId) {
        threadPanel?.appendReply(msg);
        bumpThreadIndicator(msg.parentId, +1);
        continue;
      }
      const key = String(msg.id);
      if (seen.has(key)) continue;
      seen.add(key);
      const { li, curDay } = buildMessageLi(msg, prevDay, prevAuthor);
      frag.appendChild(li);
      attached.push(li);
      prevDay = curDay;
      prevAuthor = msg.authorUsername;
    }
    if (!attached.length) return;
    messagesEl.appendChild(frag);
    attached.forEach(attachActions);
    if (nearBottom) trimOldestIfAtTail();
    if (attached.length && (nearBottom || rows.some((m) => m.authorUsername === myUsername))) {
      stickToBottomThroughImageLoads(attached);
    }
  };

  const liveAppendQueue = [];
  let liveAppendRaf = 0;
  let liveAppendTimer = 0;

  const flushLiveAppends = () => {
    if (liveAppendRaf) { cancelAnimationFrame(liveAppendRaf); liveAppendRaf = 0; }
    if (liveAppendTimer) { clearTimeout(liveAppendTimer); liveAppendTimer = 0; }
    if (!liveAppendQueue.length) return;
    const batch = liveAppendQueue.splice(0, liveAppendQueue.length);
    if (batch.length === 1) {
      appendMessage(batch[0]);
    } else {
      appendMessages(batch);
    }
  };

  const enqueueLiveAppend = (msg) => {
    if (!msg || !msg.id) return;
    liveAppendQueue.push(msg);
    if (liveAppendRaf || liveAppendTimer) return;
    if (document.hidden) {
      liveAppendTimer = setTimeout(flushLiveAppends, 0);
    } else {
      liveAppendRaf = requestAnimationFrame(flushLiveAppends);
    }
  };

  // Flush on BOTH transitions (hidden and visible) so a rAF scheduled just before hiding never
  // stalls the queue while the tab is backgrounded.
  document.addEventListener('visibilitychange', () => {
    if (liveAppendQueue.length) flushLiveAppends();
  });

  /**
   * @return the appended <li>, or undefined when the message was a duplicate or a thread reply
   */
  const appendMessage = (msg) => {
    if (!msg || !msg.id || !messagesEl) return;
    if (msg.parentId) {
      threadPanel?.appendReply(msg);
      bumpThreadIndicator(msg.parentId, +1);
      return;
    }
    if (messagesEl.querySelector('li.message[data-id="' + CSS.escape(String(msg.id)) + '"]')) return;
    const nearBottom =
        messagesEl.scrollHeight - messagesEl.scrollTop - messagesEl.clientHeight < TAIL_SLACK_PX;
    const prev = lastMessageEl();
    const prevDay = prev ? prev.dataset.day : null;
    const prevAuthor = prev ? prev.dataset.author : null;
    const { li } = buildMessageLi(msg, prevDay, prevAuthor);
    messagesEl.appendChild(li);
    attachActions(li);
    if (nearBottom) trimOldestIfAtTail();
    if (nearBottom || msg.authorUsername === myUsername) {
      // Scroll now and again as each image lands — only while the reader is still following the
      // tail, so scrolling up before a lazy image loads doesn't yank them back to the bottom.
      stickToBottomThroughImageLoads(li);
    }
    return li;
  };

  // ---------- Server-rendered timestamps ----------
  /*
   * Re-key the day of each server-rendered message from its instant.
   *
   * The <time> text itself is already handled generically by ChatTime.rewriteAll(), and the server
   * rendered it in the viewer's zone to begin with. What can still be stale is data-day: the server
   * computed it from the best zone it had, and when the browser's detected zone overrules that one
   * (a first sign-in whose zone was only inferred from Accept-Language, or somebody who has since
   * travelled) the key describes a different calendar day than the one the reader is in. It is read
   * as prevDay when the next live message decides whether to group under the message above it, so a
   * stale key silently breaks grouping at exactly the boundary a reader is watching.
   *
   * Cheap and idempotent: when the zones agree — the common case — every key is rewritten to the
   * value it already had.
   */
  const rekeyServerDays = () => {
    if (!messagesEl || !window.ChatTime?.adopted) return;
    messagesEl.querySelectorAll('li.message[data-created-at]').forEach((li) => {
      li.dataset.day = dayKey(new Date(li.dataset.createdAt));
    });
  };
  rekeyServerDays();

  // ---------- Reactions / actions toolbar (mirrors chat.js patterns) ----------
  const renderReactionTray = (groups) => {
    const tray = document.createElement('div');
    tray.className = 'message-reactions';
    for (const g of groups) tray.appendChild(buildReactionBubble(g));
    return tray;
  };
  const buildReactionBubble = (g) => {
    const mineDerived = g.usernames && g.usernames.includes(myUsername);
    const mine = mineDerived || g.mine;
    const btn = document.createElement('button');
    btn.type = 'button';
    btn.className = 'reaction' + (mine ? ' mine' : '');
    btn.dataset.emoji = g.emoji;
    btn.dataset.mine = String(mine);
    btn.title = (g.usernames || []).join(', ');
    btn.innerHTML = '<span class="reaction-emoji"></span><span class="reaction-count"></span>';
    btn.querySelector('.reaction-emoji').textContent = g.emoji;
    btn.querySelector('.reaction-count').textContent = g.count;
    return btn;
  };
  // ---------- Saved messages ----------
  // Which of this conversation's messages the viewer has saved, as strings so a data-id compares
  // directly. Fetched once rather than carried on every ConversationMessageDto: a save is a fact
  // about one reader, and putting it on the message would mean a join on the feed's read path to
  // serve it. Same shape as the channel page, same reasoning.
  //
  // The endpoint and its tests have been here since saved messages landed; the DM page just never
  // got the button, because its action row lives in a file that change did not touch.
  const savedMessageIds = new Set();
  const repaintActions = (id) => {
    const sel = id === undefined
        ? 'li.message'
        : 'li.message[data-id="' + CSS.escape(String(id)) + '"]';
    document.querySelectorAll(sel).forEach((el) => {
      el.querySelector('.message-actions')?.remove();
      attachActions(el);
    });
  };
  const loadSavedIds = async () => {
    try {
      const res = await fetch('/api/saved/conversation-ids?conversationId='
              + encodeURIComponent(conversationId),
          { headers: { 'Accept': 'application/json' }, credentials: 'same-origin' });
      if (!res.ok) return;
      const ids = await res.json();
      if (!Array.isArray(ids)) return;
      savedMessageIds.clear();
      if (ids.length === 0) return; // skip tearing down & rebuilding all toolbars when none saved
      for (const id of ids) savedMessageIds.add(String(id));
      // Repaint only the rows that are actually saved.
      for (const id of savedMessageIds) repaintActions(id);
    } catch (_) {
      // A failed lookup leaves every bookmark drawn as "not saved". Clicking one still saves,
      // which is idempotent server-side, so the worst case is a wrong-looking icon.
    }
  };

  async function toggleSave(id, save) {
    const res = await fetch('/api/saved/conversation-messages/' + encodeURIComponent(id), {
      method: save ? 'PUT' : 'DELETE', headers: headers(),
    });
    if (!res.ok && res.status !== 204) {
      const err = await res.json().catch(() => ({ error: res.statusText }));
      alert('Could not update your saved messages: ' + (err.message || err.error || res.statusText));
      return;
    }
    if (save) savedMessageIds.add(String(id)); else savedMessageIds.delete(String(id));
    // Repaint every copy — the feed row and, for a thread parent, the panel's twin.
    repaintActions(id);
  }

  const buildActions = (li) => {
    const authorUsername = li.dataset.author;
    const hasBody = !!(li.dataset.bodyMarkdown && li.dataset.bodyMarkdown.length > 0);
    const isMine = authorUsername === myUsername;
    const canDelete = isMine || isAdmin;
    const isThreadReply = !!li.dataset.parentId;
    const actions = document.createElement('div');
    actions.className = 'message-actions';
    // Sprite icons, matching the channel view — see the note in chat/index.js buildActions.
    const action = (name, icon, title) =>
        '<button type="button" class="msg-action" data-action="' + name + '" title="' + title + '"'
        + ' aria-label="' + title + '"><svg class="icon" aria-hidden="true"><use href="#icon-'
        + icon + '"/></svg></button>';
    let html = '';
    // React on every message including your own, as the channel row does — a ✅ on your own
    // announcement is a normal thing to want, and the server has allowed it since this session.
    html += action('react', 'face-smile', 'Add reaction');
    // A reply may not be replied to: threads are one level deep, which is what the server enforces
    // and what makes the panel a flat list. Offering the button anyway would be a guaranteed 400.
    if (!isThreadReply) html += action('reply', 'reply', 'Reply in thread');
    // Saving is a private note to yourself that leaves no trace in the conversation, so anyone who
    // can read the message can keep it. Inline rather than behind an overflow for the reason the
    // channel row keeps it inline: one click is the whole point of a to-do queue.
    html += savedMessageIds.has(String(li.dataset.id))
        ? action('unsave', 'bookmark-filled', 'Remove from saved')
        : action('save', 'bookmark', 'Save for later');
    if (isMine && hasBody) html += action('edit', 'pencil', 'Edit');
    if (canDelete) html += action('delete', 'trash', 'Delete');
    actions.innerHTML = html;
    return actions;
  };
  const attachActions = (li) => {
    if (!li || li.querySelector('.message-actions')) return;
    const actions = buildActions(li);
    if (actions.children.length > 0) li.appendChild(actions);
  };
  // Wire actions for server-rendered messages on initial load, then ask which of them are saved
  // and repaint. Drawing first and correcting means the row is usable before the round trip.
  messagesEl?.querySelectorAll('li.message').forEach(attachActions);
  loadSavedIds();

  // Feed first, then the thread panel: an older reply lives only in the panel's <ol>, so a
  // reaction or edit broadcast for it has nowhere else to land.
  const findMessageEl = (id) => {
    const sel = 'li.message[data-id="' + CSS.escape(String(id)) + '"]';
    return (messagesEl && messagesEl.querySelector(sel))
        || document.querySelector('#thread-replies ' + sel)
        || document.querySelector('#thread-parent ' + sel);
  };

  /** Move the "N replies" widget on a parent that is on screen. Silent when it isn't. */
  const bumpThreadIndicator = (parentId, delta) => {
    const li = findMessageEl(parentId);
    const right = li?.querySelector(':scope > div');
    applyThreadIndicator(right, delta);
  };

  // `target` names the row to repaint. The broadcast path has none in hand and looks one up; the
  // author's own save passes the row it just edited, so an edit made in the thread panel repaints
  // that copy rather than the feed's.
  const replaceMessageDom = (msg, target) => {
    const li = target || findMessageEl(msg.id);
    if (!li) return;
    const right = li.querySelector(':scope > div');
    if (!right) return;
    const isEdit = (msg.bodyMarkdown || '') !== (li.dataset.bodyMarkdown || '');
    // Non-edit updates (reactions, attachments): preserve .message-body, .link-preview, and any
    // open .message-edit draft untouched so code blocks / Mermaid diagrams aren't torn down.
    if (!isEdit) {
      right.querySelectorAll('.message-attachments, .message-reactions, .thread-indicator').forEach(n => n.remove());
      if (msg.attachments && msg.attachments.length) right.appendChild(window.ChatKit.buildAttachmentTray(msg.attachments));
      if (msg.reactions && msg.reactions.length) right.appendChild(renderReactionTray(msg.reactions));
      if (msg.replyCount > 0) right.appendChild(window.ChatKit.buildThreadIndicator(msg.replyCount));
      return;
    }
    li.dataset.bodyMarkdown = msg.bodyMarkdown || '';
    right.querySelectorAll('.message-body, .link-preview, .message-reactions, .message-attachments, .message-edit, .edited-tag, .thread-indicator').forEach(n => n.remove());
    const meta = right.querySelector('.message-meta');
    if (msg.bodyMarkdown) {
      const body = window.ChatKit.buildMessageBodyEl(msg.bodyHtml);
      meta.after(body);
      const preview = window.ChatKit.buildLinkPreviewEl(msg.linkPreview);
      if (preview) body.after(preview);
    }
    if (msg.editedAt && meta && !meta.querySelector('.edited-tag')) {
      const tag = document.createElement('span');
      tag.className = 'edited-tag';
      tag.textContent = '(edited)';
      meta.appendChild(tag);
    }
    if (msg.attachments && msg.attachments.length) {
      right.appendChild(window.ChatKit.buildAttachmentTray(msg.attachments));
    }
    if (msg.reactions && msg.reactions.length) {
      right.appendChild(renderReactionTray(msg.reactions));
    }
    // Re-added last so it keeps its place at the bottom of the message. It was stripped above with
    // the rest of the content column rather than preserved: leaving it in place would put the
    // freshly appended trays underneath it, which is not where they go.
    if (msg.replyCount > 0) {
      right.appendChild(window.ChatKit.buildThreadIndicator(msg.replyCount));
    }
    li.querySelector('.message-actions')?.remove();
    attachActions(li);
  };

  const removeMessageDom = (id) => {
    const li = findMessageEl(id);
    if (li) li.remove();
  };

  async function toggleReaction(messageId, emoji, currentlyMine) {
    const url = '/api/conversations/messages/' + messageId + '/reactions'
        + (currentlyMine ? '/' + encodeURIComponent(emoji) : '');
    const res = await fetch(url, {
      method: currentlyMine ? 'DELETE' : 'POST',
      headers: headers(),
      body: currentlyMine ? undefined : JSON.stringify({ emoji }),
    });
    if (!res.ok && res.status !== 204) {
      const err = await res.json().catch(() => ({ error: res.statusText }));
      alert('Reaction failed: ' + (err.error || err.message || res.statusText));
    }
  }
  // Lets the mobile long-press action sheet's emoji strip toggle reactions.
  window.ChatKit?.setQuickReaction(toggleReaction);

  async function deleteMessage(id) {
    if (!confirm('Delete this message?')) return;
    const res = await fetch('/api/conversations/messages/' + id, {
      method: 'DELETE',
      headers: headers(),
    });
    if (!res.ok && res.status !== 204) {
      const err = await res.json().catch(() => ({ error: res.statusText }));
      alert('Delete failed: ' + (err.error || err.message || res.statusText));
      return;
    }
    removeMessageDom(id);
  }

  const startEdit = (li) => {
    if (li.querySelector('.message-edit')) return;
    const right = li.querySelector(':scope > div');
    const body = right.querySelector('.message-body');
    if (!body) return;
    const original = li.dataset.bodyMarkdown || '';
    const wrap = document.createElement('div');
    wrap.className = 'message-edit';
    wrap.innerHTML =
        '<textarea class="message-edit-input" rows="3"></textarea>' +
        '<div class="message-edit-actions">' +
        '<button type="button" class="message-edit-cancel">Cancel</button>' +
        '<button type="button" class="message-edit-save">Save</button>' +
        '</div>';
    const ta = wrap.querySelector('textarea');
    ta.value = original;
    body.replaceWith(wrap);
    ta.focus();
    ta.setSelectionRange(ta.value.length, ta.value.length);
    wrap.querySelector('.message-edit-cancel').addEventListener('click', () => {
      wrap.replaceWith(body);
    });
    wrap.querySelector('.message-edit-save').addEventListener('click', async () => {
      const newBody = ta.value.trim();
      if (!newBody) { alert('Body cannot be empty'); return; }
      // Saving the text you were handed is a cancel, not an edit: no request, no index rewrite,
      // and no "(edited)" marker for a change nobody made.
      if (newBody === original.trim()) { wrap.replaceWith(body); return; }
      const id = li.dataset.id;
      const res = await fetch('/api/conversations/messages/' + id, {
        method: 'PATCH',
        headers: headers(),
        body: JSON.stringify({ body: newBody }),
      });
      if (!res.ok) {
        const err = await res.json().catch(() => ({ error: res.statusText }));
        alert('Edit failed: ' + (err.error || err.message || res.statusText));
        return;
      }
      // Retire the form here rather than leaving it to the broadcast — same reason as the channel
      // feed: an `updated` frame carries no "what changed", so replaceMessageDom infers an edit
      // from the body differing and deliberately keeps an open edit box when it doesn't, which
      // made such a save look like nothing had happened. The response is what confirms this save,
      // and the DTO it carries repaints the row without waiting for the round trip.
      // The DTO is read before either write, so closing the edit box and repainting the row happen
      // in one block. With the read between them, the browser rendered the old body in the gap —
      // a visible flash of the text the person had just changed — and laid the page out twice.
      const dto = await res.json().catch(() => null);
      wrap.replaceWith(body);
      if (dto) replaceMessageDom(dto, li);
    });
    ta.addEventListener('keydown', (ev) => {
      if (ev.key === 'Escape') { ev.preventDefault(); wrap.replaceWith(body); }
      else if (ev.key === 'Enter' && !ev.shiftKey && !ev.ctrlKey && !ev.metaKey && !ev.altKey) {
        if (ev.isComposing || ev.keyCode === 229) return;
        ev.preventDefault();
        wrap.querySelector('.message-edit-save').click();
      }
    });
    wireAutoResize(ta);
  };

  // Click delegation for reactions / edit / delete / react / reply. Bound at the document rather
  // than on #messages because the same rows exist inside the thread panel, which is a sibling of
  // the feed — a listener on the feed alone would leave every action in the panel inert.
  document.addEventListener('click', (e) => {
    if (!(e.target instanceof Element)) return;
    const indicator = e.target.closest('.thread-indicator');
    if (indicator) {
      const li = indicator.closest('li.message');
      if (li) threadPanel?.open(li.dataset.id);
      return;
    }
    const reactionBtn = e.target.closest('.reaction');
    if (reactionBtn) {
      const li = reactionBtn.closest('li.message');
      if (li) toggleReaction(li.dataset.id, reactionBtn.dataset.emoji, reactionBtn.dataset.mine === 'true');
      return;
    }
    const btn = e.target.closest('.msg-action');
    if (!btn) return;
    const li = btn.closest('li.message');
    if (!li) return;
    const id = li.dataset.id;
    if (btn.dataset.action === 'edit') startEdit(li);
    else if (btn.dataset.action === 'delete') deleteMessage(id);
    else if (btn.dataset.action === 'reply') threadPanel?.open(id);
    else if (btn.dataset.action === 'save') toggleSave(id, true);
    else if (btn.dataset.action === 'unsave') toggleSave(id, false);
    else if (btn.dataset.action === 'react') {
      openEmojiPicker(btn, (emoji) => toggleReaction(id, emoji, false));
    }
  });

  // ---------- Thread panel ----------
  // The panel itself is ChatKit.createThreadPanel; what is local to this page is where a thread
  // comes from and how one of its messages is drawn.
  const renderThreadMessage = (msg, isParent) => {
    const li = document.createElement('li');
    li.className = 'message thread-message' + (isParent ? ' thread-parent-msg' : '');
    li.dataset.id = msg.id;
    li.dataset.author = msg.authorUsername;
    li.dataset.bodyMarkdown = msg.bodyMarkdown || '';
    if (msg.parentId) li.dataset.parentId = msg.parentId;
    const name = msg.authorDisplayName || msg.authorUsername;
    const created = new Date(msg.createdAt);
    const avatar = buildAvatarEl({
      username: msg.authorUsername,
      letter: (name || '?').slice(0, 1).toUpperCase(),
      hasAvatar: msg.authorHasAvatar,
      avatarVersion: msg.authorAvatarVersion,
    });
    const right = document.createElement('div');
    const meta = document.createElement('div');
    meta.className = 'message-meta';
    const author = document.createElement('span');
    author.className = 'author';
    author.dataset.author = msg.authorUsername;
    author.textContent = name;
    meta.appendChild(author);
    appendAuthorHandle(meta, msg.authorDisplayName, msg.authorUsername);
    const time = document.createElement('time');
    time.textContent = formatTime(created);
    meta.appendChild(time);
    if (msg.editedAt) {
      const tag = document.createElement('span');
      tag.className = 'edited-tag';
      tag.textContent = '(edited)';
      meta.appendChild(tag);
    }
    right.appendChild(meta);
    if (msg.bodyMarkdown) {
      const body = window.ChatKit.buildMessageBodyEl(msg.bodyHtml);
      right.appendChild(body);
    }
    const preview = window.ChatKit.buildLinkPreviewEl(msg.linkPreview);
    if (preview) right.appendChild(preview);
    if (msg.attachments && msg.attachments.length) {
      right.appendChild(window.ChatKit.buildAttachmentTray(msg.attachments));
    }
    if (msg.reactions && msg.reactions.length) right.appendChild(renderReactionTray(msg.reactions));
    li.append(avatar, right);
    attachActions(li);
    return li;
  };

  const threadPanel = createThreadPanel({
    ids: {},
    headers,
    loadThread: async (parentId) => {
      const res = await fetch('/api/conversations/messages/' + encodeURIComponent(parentId) + '/thread',
          { headers: { 'Accept': 'application/json' }, credentials: 'same-origin' });
      if (!res.ok) throw new Error(res.statusText);
      return res.json();
    },
    postReply: async (parentId, body) => {
      const res = await fetch('/api/conversations/messages/' + encodeURIComponent(parentId) + '/replies', {
        method: 'POST', headers: headers(), body: JSON.stringify({ body }),
      });
      if (!res.ok) {
        const err = await res.json().catch(() => ({ error: res.statusText }));
        throw new Error(err.message || err.error || res.statusText);
      }
      const dto = await res.json().catch(() => null);
      if (isSoloConversation && dto && dto.id) scheduleMarkRead();
      return dto;
    },
    renderMessage: renderThreadMessage,
  });

  // ---------- Attachment rendering ----------
  // Trays are built by ChatKit.buildAttachmentTray, shared with the channel page, and so is the
  // in-page viewer behind them; this file used to carry its own copy of the chip builder and
  // opened images in a new browser tab, which is a different product decision made by accident in
  // a copy nobody compared — and how a DM would have ended up without the video player.
  window.ChatKit.wireAttachmentViewer();

  // ---------- Typing indicator ----------
  // Receiving and sending halves both come from ChatKit; what is local is the destination and the
  // decision to stop pinging once the composer is empty. An empty composer is not "typing" — a
  // ping after the last character was deleted would leave the other person watching a phantom for
  // the tracker's whole four-second grace.
  const typing = window.ChatKit.createTypingTracker(document.getElementById('typing-indicator'));
  const publishTyping = window.ChatKit.throttledPing(() => {
    if (!stomp.connected) return;
    stomp.publish({ destination: '/app/conversations/' + conversationId + '/typing', body: '{}' });
  });
  input.addEventListener('input', () => {
    if (input.value.trim().length > 0) publishTyping();
  });

  // ---------- STOMP connection ----------
  const wsUrl = (location.protocol === 'https:' ? 'wss://' : 'ws://') + location.host + '/ws';
  // Presence.stompOptions() is not optional: it is the worker-driven heartbeat that keeps this
  // socket alive in a background tab, and the idle-ms header that keeps a reconnect from reading
  // as activity. Same shape as chat/index.js; keep the two identical.
  const stompOpts = Object.assign({
    brokerURL: wsUrl,
    reconnectDelay: 4000,
  }, window.Presence ? window.Presence.stompOptions() : {});
  const stomp = window.SharedStomp
      ? window.SharedStomp.create(stompOpts)
      : new StompJs.Client(stompOpts);

  // The conversation topic carries ConversationMessageDto (new message) and lightweight
  // ConversationEvent envelopes (member-added, message-updated, message-deleted, link-preview).
  // Discriminate by the `type` field that only ConversationEvent carries.
  // ---------- Read state ----------
  // The marker advances on live traffic, but only while the tab is actually in the foreground. A
  // conversation left open in a background tab must NOT silently mark incoming messages read: that
  // would wipe the sidebar badge and the toast for messages nobody looked at. Same rule the channel
  // page follows, and the reason the refocus catch-up below exists.
  // Debounced read-marker advance + dirty refocus catch-up: coalesces live bursts into at most
  // 1 POST per 1.5s and skips no-op focus/visibilitychange POSTs when nothing arrived unfocused.
  let hasUnreadInActiveConv = false;
  let markReadTimer = null;
  const flushMarkRead = (keepalive) => {
    if (markReadTimer) { clearTimeout(markReadTimer); markReadTimer = null; }
    hasUnreadInActiveConv = false;
    fetch('/api/conversations/' + conversationId + '/read', {
      method: 'POST',
      headers: headers(),
      keepalive: !!keepalive,
    }).catch(() => {});
  };
  const scheduleMarkRead = () => {
    if (markReadTimer) return;
    markReadTimer = setTimeout(() => flushMarkRead(false), 1500);
  };
  const isForeground = () => document.visibilityState === 'visible' && document.hasFocus();
  const catchUpRead = () => {
    if (!hasUnreadInActiveConv || !isForeground()) return;
    flushMarkRead(false);
  };
  document.addEventListener('visibilitychange', catchUpRead);
  window.addEventListener('focus', catchUpRead);
  window.addEventListener('pagehide', () => {
    if (markReadTimer) flushMarkRead(true);
  });

  /**
   * Move one sidebar DM row's unread badge. The count lives in `data-unread` rather than being read
   * back out of the badge's own text — the badge renders "99+" past ninety-nine, and parsing that
   * back gives 99 and then 100, which is a number that only ever gets more wrong.
   */
  // Shared with the channel page via window.ChatKit, not reimplemented here. The local copy this
  // replaces had two faults the shared one does not: it bailed out for a conversation with no
  // sidebar row, so the first message from somebody you had never spoken to was invisible, and it
  // counted from a `data-unread` attribute the server does not render — so the first live message
  // overwrote a server-rendered "3" with "1" instead of making it "4".
  const bumpSidebarUnread = (alert) => window.ChatKit?.bumpConversationUnread(alert);

  function handleFrame(payload) {
    if (payload && (payload.type === 'member-added' || payload.type === 'member-left')) {
      if (typeof window.__refreshGroupMembers === 'function') window.__refreshGroupMembers();
      return;
    }
    if (payload && payload.type === 'message-updated') {
      flushLiveAppends();
      if (payload.message) replaceMessageDom(payload.message);
      return;
    }
    if (payload && payload.type === 'link-preview') {
      flushLiveAppends();
      // The card for a message that contained a link, a moment after the message. Every copy on
      // screen — the feed's and, if it is open on that message, the thread panel's.
      const sel = 'li.message[data-id="' + CSS.escape(payload.messageId) + '"]';
      document.querySelectorAll(sel).forEach((li) => window.ChatKit.applyLinkPreview(li, payload.linkPreview));
      return;
    }
    if (payload && payload.type === 'message-deleted') {
      flushLiveAppends();
      if (payload.messageId) removeMessageDom(payload.messageId);
      // A deleted reply takes one off its parent's count. A deleted parent takes its whole thread
      // with it, and the panel showing that thread has to close rather than sit there displaying
      // a conversation that no longer exists.
      if (payload.parentId) bumpThreadIndicator(payload.parentId, -1);
      else if (String(threadPanel?.openId()) === String(payload.messageId)) threadPanel.close();
      return;
    }
    if (payload && payload.parentId) {
      flushLiveAppends();
      appendMessage(payload);
    } else {
      enqueueLiveAppend(payload);
    }
    // A message the viewer is watching arrive is a message they have read — including a thread
    // reply, which counts toward this conversation's unread the same way a channel's does. In a
    // multi-member conversation the viewer's own messages are skipped (they do not count as unread);
    // in a solo self-DM ("You"), every message — personal notes, MCP agent updates, and /remind me —
    // carries myUsername, so foreground arrivals/sends advance last_read_at while background arrivals
    // stay unread (and eligible for unread-email notifications) until the tab is focused.
    if (payload && payload.id && (payload.authorUsername !== myUsername || isSoloConversation)) {
      if (isForeground()) scheduleMarkRead();
      else hasUnreadInActiveConv = true;
    }
  }

  let stompConnectedBefore = false;
  let backfilling = false;
  const pendingLive = [];

  // On a RECONNECT the simple broker replayed nothing, so DMs sent during the outage are missing
  // (BUG-3 — this catch-up existed on the channel page but never the DM page). Page ?after= until
  // caught up (server caps each page at 50); buffer live frames during the backfill so they can't
  // land ahead of the older rows still loading, then replay them in arrival order.
  async function backfillMissedMessages() {
    backfilling = true;
    try {
      // Fetch every page first, render once: a page per iteration rendered in its own task, and
      // every message inside it measured the list again. The cursor comes from the rows rather
      // than from the last <li>, which is what lets the DOM work leave the loop.
      const lastEl = lastMessageEl();
      let after = lastEl ? lastEl.dataset.createdAt : null;
      const missed = [];
      for (let page = 0; after && page < 50; page++) {
        const rows = await fetch('/api/conversations/' + conversationId + '/messages?after='
              + encodeURIComponent(after), { headers: headers() })
          .then((r) => (r.ok ? r.json() : []))
          .catch(() => []);
        if (!rows || rows.length === 0) break;
        missed.push(...rows);
        after = rows[rows.length - 1].createdAt;
        if (rows.length < 50) break;
      }
      appendMessages(missed);
    } finally {
      backfilling = false;
      pendingLive.splice(0).forEach(handleFrame);
    }
  }

  stomp.onConnect = () => {
    if (stompConnectedBefore) backfillMissedMessages();
    stompConnectedBefore = true;
    stomp.subscribe('/topic/conversations/' + conversationId, (frame) => {
      try {
        const payload = JSON.parse(frame.body);
        if (backfilling) { pendingLive.push(payload); return; }
        handleFrame(payload);
      } catch (e) { /* ignore malformed frame */ }
    });
    // Typing pings. Own pings are filtered here rather than not sent, because the server has to
    // broadcast to the whole conversation either way and a self-conversation would otherwise watch
    // itself type.
    stomp.subscribe('/topic/conversations/' + conversationId + '/typing', (frame) => {
      try {
        const t = JSON.parse(frame.body);
        if (t.username && t.username !== myUsername) {
          typing.note(t.username, t.displayName || t.username);
        }
      } catch (e) { /* ignore malformed frame */ }
    });
    // Messages in the user's OTHER conversations. The one on screen is handled by the topic
    // subscription above, so it is filtered out here — and so is the case where this tab is
    // showing that conversation and focused, because a notification for something the user is
    // visibly reading is the fastest way to make them turn notifications off.
    stomp.subscribe('/user/queue/conversation-alerts', (frame) => {
      try {
        const a = JSON.parse(frame.body);
        const isCurrent = String(a.conversationId) === String(conversationId);
        // The sidebar badge for a DM was server-rendered and then never moved, so a message
        // arriving in another conversation left the row saying whatever it said at page load until
        // the next navigation. It is bumped here for the same reason the channel page bumps its
        // own: an unread count that is only true immediately after a reload is not a count.
        if (!isCurrent) bumpSidebarUnread(a);
        if (!window.MentionNotifications) return;
        if (isCurrent && document.visibilityState === 'visible' && document.hasFocus()) return;
        window.MentionNotifications.show({
          author: a.author,
          channel: a.title,
          kind: a.type === 'DIRECT' ? 'direct' : 'group',
          snippet: a.preview,
          url: '/conversations/' + a.conversationId,
        });
      } catch (e) { /* ignore malformed */ }
    });
    if (window.Presence) window.Presence.attachStomp(stomp);
    // Live channel unread/mention alerts on the DM page too (O(1) single user queue).
    stomp.subscribe('/user/queue/channel-alerts', (frame) => {
      try {
        const ev = JSON.parse(frame.body);
        if (!ev || ev.type !== 'created' || ev.authorUsername === myUsername) return;
        const mentioned = !!(ev.mentions || []).includes(myUsername);
        const li = document.querySelector('.sidebar .channel-list li[data-channel-id="'
            + CSS.escape(String(ev.channelId)) + '"]');
        if (li) {
          const unread = Number(li.dataset.unread || 0) + 1;
          const mentions = Number(li.dataset.mentions || 0) + (mentioned ? 1 : 0);
          const muted = li.dataset.muted === 'true';
          li.dataset.unread = String(unread);
          li.dataset.mentions = String(mentions);
          li.dataset.unreadCue = mentions > 0 ? 'count' : (unread > 0 && !muted ? 'bold' : 'none');
          li.classList.add('has-unread');
          if (mentions > 0) {
            const a = li.querySelector('a');
            let badge = a?.querySelector('.unread-badge');
            if (a && !badge) {
              badge = document.createElement('span');
              badge.className = 'unread-badge mention' + (muted ? ' muted' : '');
              a.appendChild(badge);
            }
            if (badge) badge.textContent = mentions > 99 ? '99+' : String(mentions);
          }
        }
        if (mentioned && window.MentionInbox) window.MentionInbox.notifyMention();
        if (mentioned) window.FaviconAlert?.pulse();
      } catch (e) { /* ignore malformed */ }
    });
    // Incoming calls and the signalling for one already in progress. calls.js no-ops when the
    // panel is absent, which is what a deployment with no TURN server configured looks like.
    callsAttachedForConn = false;
    attachCalls();
  };
  let callsAttachedForConn = false;
  const attachCalls = () => {
    if (!callsAttachedForConn && stomp.connected && window.Calls) {
      callsAttachedForConn = true;
      window.Calls.attachStomp(stomp);
    }
  };
  // All deferred bundles (including calls) finish executing before DOMContentLoaded, so if STOMP
  // connected while the deferred calls bundle was still downloading, attach it now.
  if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', attachCalls, { once: true });
  }
  // Surface failures so the user can spot a CSP / handshake / auth issue in devtools
  // instead of an opaque "Not connected" with no clue why.
  stomp.onWebSocketError = (e) => console.warn('[DM] WebSocket error', e);
  stomp.onStompError = (frame) => console.warn('[DM] STOMP error', frame?.headers, frame?.body);
  // Says so when the socket is down; wraps the onConnect above, so it must come after it.
  if (window.ChatConnection) window.ChatConnection.watch(stomp);
  stomp.activate();

  // ---------- Send ----------
  // Wait briefly for STOMP to connect (covers the page-load race where the user
  // submits before the WebSocket handshake finishes). Surface a clear error if
  // we still can't reach the broker — silent drop made the previous version look
  // broken on Bob's screen even though typing worked fine.
  async function awaitConnected(timeoutMs) {
    const deadline = Date.now() + timeoutMs;
    while (!stomp.connected && Date.now() < deadline) {
      await new Promise((r) => setTimeout(r, 50));
    }
    return stomp.connected;
  }

  // Send via STOMP when connected; otherwise fall back to HTTP POST so the message
  // still reaches the server when the WebSocket handshake is blocked / failing.
  // The server broadcasts the saved DTO over /topic/conversations/{id} either way,
  // so connected peers get the same live experience.
  async function sendBody(body) {
    if (await awaitConnected(800)) {
      try {
        stomp.publish({
          destination: '/app/conversations/' + conversationId + '/send',
          body: JSON.stringify({ body }),
        });
        return true;
      } catch (err) {
        console.warn('[DM] STOMP publish failed, falling back to HTTP', err);
      }
    }
    try {
      const res = await fetch('/api/conversations/' + conversationId + '/messages', {
        method: 'POST',
        headers: headers(),
        body: JSON.stringify({ body }),
      });
      if (!res.ok) {
        const err = await res.json().catch(() => ({ error: res.statusText }));
        alert('Send failed: ' + (err.error || res.statusText));
        return false;
      }
      const dto = await res.json().catch(() => null);
      if (dto) {
        flushLiveAppends();
        appendMessage(dto);
        if (isSoloConversation && dto.id) scheduleMarkRead();
      }
      return true;
    } catch (err) {
      alert('Could not send the message: ' + (err?.message || err));
      return false;
    }
  }

  composer.addEventListener('submit', async (e) => {
    e.preventDefault();
    const body = (input.value || '').trim();
    if (!body) return;
    const ok = await sendBody(body);
    if (ok) {
      input.value = '';
      input.focus();
      input._autoResize?.();
    }
  });

  // Enter to send, Shift+Enter for newline. Skip while an IME composition is active
  // so CJK input doesn't accidentally submit.
  input.addEventListener('keydown', (e) => {
    if (e.key !== 'Enter' || e.shiftKey || e.ctrlKey || e.metaKey || e.altKey) return;
    if (e.isComposing || e.keyCode === 229) return;
    e.preventDefault();
    composer.requestSubmit();
  });

  // ---------- Composer parity (markdown toolbar, auto-resize, live preview) ----------
  wireAllFormatToolbars();
  wireAutoResize(input);
  wireLivePreview({
    textarea: input,
    pane: document.getElementById('composer-preview'),
    body: document.getElementById('composer-preview-body'),
    form: composer,
    headers,
  });
  composer.addEventListener('submit', () => input._autoResize?.());

  const emojiBtn = document.getElementById('composer-emoji');
  if (emojiBtn) {
    emojiBtn.addEventListener('click', () => {
      openEmojiPicker(emojiBtn, (e) => insertAtCursor(input, e));
    });
  }

  // ---------- Attach (file upload) ----------
  // Raw-body POST to /api/conversations/{id}/attachments. Server creates a new conversation
  // message with the attachment, broadcasts via STOMP, our subscription appends it. The
  // composer's text body, if any, is sent as a regular STOMP send before the upload so the
  // user's typed message and their file don't collapse into a single attachment caption.
  const attachBtn = document.getElementById('composer-attach');
  const fileInput = document.getElementById('composer-file');
  if (attachBtn && fileInput) {
    attachBtn.addEventListener('click', () => fileInput.click());
    fileInput.addEventListener('change', () => {
      const files = Array.from(fileInput.files || []);
      fileInput.value = '';
      uploadFiles(files);
    });
    // Dropping files on the history or the composer uploads them the same way the paperclip does.
    ChatKit.wireFileDrop({
      zones: [messagesEl?.closest('.messages-stack'), composer.closest('.composer-wrap')],
      overlayHost: messagesEl?.closest('.messages-stack'),
      verb: 'send',
      hint: 'Each file is sent straight away as its own message',
      onFiles: uploadFiles,
    });

    // The tray's status line counts what is still in it rather than tracking one batch, so a
    // second drop while the first is still going up just makes the number bigger.
    function refreshStatus(prefix = '') {
      const tray = document.getElementById('composer-attachments');
      if (!tray) return;
      const left = tray.querySelectorAll('.composer-chip').length;
      if (left === 0 && !prefix) {
        ChatKit.setUploadStatus(tray, '');
        tray.hidden = true;
        return;
      }
      const text = left === 0 ? ''
          : 'Uploading ' + (left === 1 ? '1 file' : left + ' files')
            + (left > 1 ? ' — each posts as its own message when it finishes.' : '…');
      ChatKit.setUploadStatus(tray, prefix + text, prefix ? 'warn' : undefined);
    }

    // Pasting a screenshot or a copied file sends it, the same as picking it with the paperclip.
    ChatKit.wirePasteFiles(input, (files) => uploadFiles(files));

    async function uploadFiles(files, skippedFolders = 0) {
      const tray = document.getElementById('composer-attachments');
      if (files.length === 0) {
        if (skippedFolders) {
          ChatKit.setUploadStatus(tray, ChatKit.skippedFoldersText(skippedFolders), 'warn');
          setTimeout(refreshStatus, 6000);
        }
        return;
      }

      // Flush any typed text first as its own message, before the attachments arrive,
      // so the order in the thread reads naturally.
      const typed = (input.value || '').trim();
      if (typed) {
        await sendBody(typed);
        input.value = '';
        input._autoResize?.();
      }

      // Each file gets a chip in the composer tray with a progress bar while it uploads (fetch
      // can't report upload progress — see ChatKit.uploadWithProgress), and × cancels it. All the
      // chips are drawn up front so the queue is visible; they go away as each upload lands.
      const queue = files.map((f) => {
        const item = { file: f, upload: null, cancelled: false };
        item.ui = ChatKit.buildUploadChip(f, () => {
          item.cancelled = true;
          if (item.upload) item.upload.abort();
          else dropChip(item);
        });
        tray?.append(item.ui.chip);
        return item;
      });
      if (tray && queue.length) tray.hidden = false;
      refreshStatus(ChatKit.skippedFoldersText(skippedFolders));
      function dropChip(item) {
        item.ui.chip.remove();
        refreshStatus();
      }

      for (let i = 0; i < queue.length; i++) {
        const item = queue[i];
        const f = item.file;
        if (item.cancelled) continue;
        try {
          // Raw-body upload — the File is the request body, streamed straight through to disk.
          // See the channel uploader in chat/index.js for why this isn't multipart.
          const headersOut = {
            'Content-Type': f.type || 'application/octet-stream',
            'X-Upload-Filename': encodeURIComponent(f.name),
          };
          if (csrfToken && csrfHeader) headersOut[csrfHeader] = csrfToken;
          item.ui.setProgress(0, f.size);
          item.upload = ChatKit.uploadWithProgress(
              '/api/conversations/' + conversationId + '/attachments', f, headersOut,
              (loaded, total) => item.ui.setProgress(loaded, total));
          const res = await item.upload;
          item.upload = null;
          if (!res.ok) {
            const err = await res.json().catch(() => ({ error: res.statusText }));
            let msg;
            if (res.status === 413 && typeof err.maxBytes === 'number') {
              const mib = (err.maxBytes / (1024 * 1024)).toFixed(0);
              msg = 'File too large — your account is capped at ' + mib + ' MiB per upload.';
            } else {
              msg = err.message || err.error || res.statusText;
            }
            queue.slice(i).forEach(dropChip);
            alert('Upload failed for ' + f.name + ': ' + msg);
            return;
          }
          dropChip(item);
          // The WebSocket broadcast will deliver the new ConversationMessageDto to all
          // subscribers (including us) and appendMessage handles rendering.
        } catch (err) {
          item.upload = null;
          if (err?.name === 'AbortError') {
            dropChip(item);
            continue;
          }
          queue.slice(i).forEach(dropChip);
          alert('Upload failed for ' + f.name + ': ' + (err?.message || err));
          return;
        }
      }
    }
  }

  // ---------- Notification level ----------
  // Same control the channel page has, against the same account-wide default: the row stores
  // DEFAULT ("follow the account default") rather than a copy of what it resolved to, so changing
  // the account setting moves every conversation the user has not explicitly overridden.
  (() => {
    const toggle = document.getElementById('conversation-settings-toggle');
    const panel = document.getElementById('conversation-settings-panel');
    const closeBtn = document.getElementById('conversation-settings-close');
    const select = document.getElementById('conversation-notify-level');
    const status = document.getElementById('conversation-notify-status');
    if (!toggle || !panel) return;

    const setOpen = (open) => {
      panel.hidden = !open;
      toggle.setAttribute('aria-expanded', open ? 'true' : 'false');
      // Both header panels are .channel-admin-dropdown, and both anchor to `right: 1rem` — two
      // open at once is two panels in the same place. Closing the other one here rather than
      // giving this one its own offset: they are alternatives, not a pair to compare.
      if (open) window.__closeGroupMembersPanel?.();
    };
    toggle.addEventListener('click', (e) => { e.stopPropagation(); setOpen(panel.hidden); });
    closeBtn?.addEventListener('click', () => setOpen(false));
    document.addEventListener('keydown', (e) => {
      if (e.key === 'Escape' && !panel.hidden) setOpen(false);
    });

    select?.addEventListener('change', async () => {
      const level = select.value;
      const previous = select.dataset.current || 'DEFAULT';
      try {
        const res = await fetch('/api/conversations/' + conversationId + '/notify', {
          method: 'PUT', headers: headers(), body: JSON.stringify({ level }),
        });
        if (!res.ok) throw new Error(res.statusText);
        const dto = await res.json();
        // Repaint from what the server stored, not from what we asked for — the two differ if
        // anything ever normalises the value, and a picker showing the request rather than the
        // result is a picker that can lie.
        select.value = dto.level;
        select.dataset.current = dto.level;
        applyMuteCue(dto.level);
        if (status) {
          status.hidden = false;
          status.textContent = 'Saved.';
          setTimeout(() => { status.hidden = true; }, 2000);
        }
      } catch (e) {
        select.value = previous;
        if (status) {
          status.hidden = false;
          status.textContent = 'Could not save that setting.';
        }
      }
    });

    // The sidebar row and the header bell both show mute state; both move with the picker rather
    // than waiting for a reload, since the whole point of the setting is felt immediately.
    const applyMuteCue = (rawLevel) => {
      const resolved = rawLevel === 'DEFAULT' ? accountNotifyDefault : rawLevel;
      const li = document.querySelector('#sidebar-dm-list li[data-conv-id="'
          + CSS.escape(String(conversationId)) + '"]');
      if (li) {
        li.dataset.notifyLevel = rawLevel;
        li.dataset.muted = String(resolved === 'NONE');
      }
      toggle.querySelector('use')?.setAttribute('href',
          resolved === 'NONE' ? '#icon-bell-slash' : '#icon-bell');
    };
    applyMuteCue(select?.dataset.current || 'DEFAULT');
  })();

  // ---------- Leave the group ----------
  // Two-step, mirroring the channel leave. The server revokes the socket subscription too — it has
  // to, since the broker authorises SUBSCRIBE once and never re-checks — but this page must not be
  // relying on that to stop showing a conversation it just left.
  (() => {
    const trigger = document.getElementById('conversation-leave-btn');
    const panel = document.getElementById('conversation-leave-confirm');
    const cancel = document.getElementById('conversation-leave-cancel');
    const go = document.getElementById('conversation-leave-go');
    if (!trigger || !panel || !go) return;

    trigger.addEventListener('click', () => {
      panel.hidden = false;
      trigger.hidden = true;
      go.focus();
    });
    cancel?.addEventListener('click', () => {
      panel.hidden = true;
      trigger.hidden = false;
      trigger.focus();
    });

    go.addEventListener('click', async () => {
      go.disabled = true;
      go.textContent = 'Leaving…';
      try {
        const res = await fetch('/api/conversations/' + conversationId + '/leave', {
          method: 'POST', headers: headers(),
        });
        if (!res.ok && res.status !== 204) {
          const err = await res.json().catch(() => ({}));
          throw new Error(err.message || err.error || res.statusText);
        }
        // This page is no longer ours to be on — it would render as a 403 on the next load.
        window.location.href = '/channels';
      } catch (e) {
        go.disabled = false;
        go.textContent = 'Leave group';
        alert('Could not leave: ' + (e?.message || e));
      }
    });
  })();

  // Sidebar mobile toggle (mirrors chat/index.js). The CSS slide-in keys off
  // body.sidebar-open — the earlier `.sidebar.open` class had no CSS behind it,
  // so the hamburger silently did nothing on this page.
  const sidebarToggle = document.getElementById('sidebar-toggle');
  const backdrop = document.getElementById('sidebar-backdrop');
  if (sidebarToggle) {
    const setOpen = (open) => {
      document.body.classList.toggle('sidebar-open', open);
      sidebarToggle.setAttribute('aria-expanded', open ? 'true' : 'false');
      if (backdrop) backdrop.hidden = !open;
    };
    sidebarToggle.addEventListener('click', () => setOpen(!document.body.classList.contains('sidebar-open')));
    backdrop?.addEventListener('click', () => setOpen(false));
    document.addEventListener('keydown', (e) => {
      if (e.key === 'Escape' && document.body.classList.contains('sidebar-open')) setOpen(false);
    });
    window.addEventListener('resize', () => {
      if (window.innerWidth > 768 && document.body.classList.contains('sidebar-open')) setOpen(false);
    });
  }

  // The "New message" popover beside the Direct messages header wires itself in chat-kit.js —
  // this page and the channel page carry identical markup, and this was the second copy.

  // Auto-scroll to the bottom on first paint. Re-runs after a tick and once images load — only
  // while the reader is still following the tail, so scrolling up into earlier messages while a
  // lazy image loads does not yank them back down.
  if (messagesEl) {
    // The "new messages" line goes in before the scroll, so the scroll accounts for its height.
    // Drawn once, from the marker as it stood when the page was requested, and then never moved:
    // a divider that chased the marker would slide down the screen as you read and mark nothing.
    window.ChatKit.applyUnreadDivider(messagesEl, lastReadAt, {
      me: myUsername,
      // In a conversation you are the only member of, your own messages are the only messages —
      // and a fired /remind me is one of them. Excluding them there would mean the line could
      // never appear, which is the one place it is most useful.
      countOwn: isSoloConversation,
    });
    holdViewThroughImageLoads(messagesEl.querySelectorAll('li.message'));
    stickToBottomThroughImageLoads(messagesEl);
    requestAnimationFrame(stickIfFollowingTail);
    setTimeout(stickIfFollowingTail, 50);
    setTimeout(stickIfFollowingTail, 300);
  }

  // ---------- Group members panel ----------
  // Only renders when the page is a GROUP conversation (the template already gates
  // the section + toggle button on activeConversation.type). We fetch /members on
  // demand the first time the panel opens, and refresh when a member-added event
  // arrives over /topic/conversations/{id}.
  const channelView = document.querySelector('.channel-view');
  const isGroup = channelView?.dataset.conversationType === 'GROUP';
  if (isGroup) {
    const toggle = document.getElementById('group-members-toggle');
    const panel = document.getElementById('group-members-panel');
    const closeBtn = document.getElementById('group-members-close');
    const list = document.getElementById('group-members-list');
    const countEl = document.getElementById('group-members-count');
    const addForm = document.getElementById('group-add-member-form');

    let loaded = false;
    let currentMembers = [];

    const renderMembers = (members) => {
      currentMembers = members;
      countEl.textContent = String(members.length);
      list.innerHTML = '';
      if (!members.length) {
        const empty = document.createElement('li');
        empty.className = 'dm-empty';
        empty.textContent = 'No members yet.';
        list.appendChild(empty);
        return;
      }
      const frag = document.createDocumentFragment();
      for (const m of members) {
        const li = document.createElement('li');
        const name = m.displayName || m.username;
        const av = buildAvatarEl({
          username: m.username,
          letter: (name || '?').slice(0, 1).toUpperCase(),
          hasAvatar: m.hasAvatar,
          avatarVersion: m.avatarVersion,
        });
        const label = document.createElement('span');
        label.className = 'member-name';
        label.textContent = name;
        const handle = document.createElement('small');
        handle.className = 'member-handle';
        handle.textContent = '@' + m.username;
        // Same column contract as the channel members panel — see chat/index.js.
        const meta = document.createElement('span');
        meta.className = 'member-meta';
        li.append(av, label, handle, meta);
        if (m.admin) {
          const badge = document.createElement('small');
          badge.className = 'dm-admin-tag';
          badge.title = 'Workspace administrator';
          badge.textContent = 'admin';
          meta.appendChild(badge);
        }
        frag.appendChild(li);
      }
      list.appendChild(frag);
    };

    const loadMembers = async () => {
      try {
        const res = await fetch('/api/conversations/' + conversationId + '/members',
            { headers: { 'Accept': 'application/json' }, credentials: 'same-origin' });
        if (!res.ok) throw new Error('members load failed: ' + res.status);
        renderMembers(await res.json());
        loaded = true;
      } catch (e) {
        list.innerHTML = '<li class="dm-empty">Could not load members.</li>';
      }
    };

    const setOpen = (open) => {
      if (open && !loaded) loadMembers();
      panel.hidden = !open;
      toggle.setAttribute('aria-expanded', open ? 'true' : 'false');
      // See the note on the settings panel: the two header dropdowns share an anchor point.
      if (open) document.getElementById('conversation-settings-close')?.click();
    };
    // Exposed so the settings panel can close this one when it opens. One tiny window-level surface,
    // the same trick __refreshGroupMembers already uses, rather than hoisting both panels into a
    // shared scope they otherwise have no reason to share.
    window.__closeGroupMembersPanel = () => setOpen(false);
    toggle?.addEventListener('click', (e) => {
      e.stopPropagation();
      setOpen(panel.hidden);
    });
    closeBtn?.addEventListener('click', () => setOpen(false));
    document.addEventListener('keydown', (e) => {
      if (e.key === 'Escape' && !panel.hidden) setOpen(false);
    });

    addForm?.addEventListener('submit', async (e) => {
      e.preventDefault();
      const fd = new FormData(addForm);
      const username = (fd.get('username') || '').toString().trim();
      if (!username) return;
      const res = await fetch('/api/conversations/' + conversationId + '/members', {
        method: 'POST',
        headers: headers(),
        body: JSON.stringify({ username }),
      });
      if (!res.ok) {
        const err = await res.json().catch(() => ({ message: res.statusText }));
        alert('Could not add member: ' + (err.message || err.error || res.statusText));
        return;
      }
      addForm.reset();
      await loadMembers();
    });

    // Count badge is server-rendered by HomeController; full member list loads lazily on panel open.
    window.__refreshGroupMembers = () => { if (loaded) loadMembers(); };
  }
})();
