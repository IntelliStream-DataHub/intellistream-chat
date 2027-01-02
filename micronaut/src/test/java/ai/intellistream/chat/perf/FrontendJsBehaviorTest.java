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
 * </ul>
 */
class FrontendJsBehaviorTest {

    @Test
    void frontendJsOptimizationsBehaveCorrectlyUnderNode() throws Exception {
        Assumptions.assumeTrue(isNodeAvailable(), "node is not installed on PATH");

        String script = """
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

                console.log('JS_BEHAVIOR_OK');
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
