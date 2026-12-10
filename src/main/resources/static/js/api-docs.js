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
 * Mounts the vendored Redoc 2.5.4 standalone bundle on /api-docs without any inline <script>,
 * keeping strict CSP (`script-src 'self'`) intact and avoiding external script/font CDNs.
 * Note: the unmodified Redoc bundle renders a sidebar attribution <img> from cdn.redoc.ly, which
 * our `img-src 'self' data: blob:` CSP blocks cleanly (Redoc's onError hides the image while
 * preserving the "API docs by Redocly" link).
 */
(function () {
  'use strict';

  function mountRedoc() {
    var container = document.getElementById('redoc-container');
    if (!container || !window.Redoc || typeof window.Redoc.init !== 'function') {
      return;
    }
    var specUrl = container.getAttribute('data-spec-url') || '/openapi.yaml';
    window.Redoc.init(
      specUrl,
      {
        scrollYOffset: 54,
        pathInMiddlePanel: true,
        expandResponses: '200,201',
        jsonSampleExpandLevel: 2,
        hideDownloadButton: false,
        disableSearch: false,
        nativeScrollbars: false,
        theme: {
          colors: {
            primary: { main: '#105984' },
            success: { main: '#0f7a4f' },
            text: { primary: '#12242e', secondary: '#5a7180' },
            http: {
              get: '#105984',
              post: '#0f7a4f',
              put: '#b45309',
              patch: '#7c3aed',
              delete: '#b91c1c'
            }
          },
          typography: {
            fontSize: '15px',
            fontFamily: "'Figtree', -apple-system, BlinkMacSystemFont, 'Segoe UI', Roboto, Helvetica, Arial, sans-serif",
            headings: {
              fontFamily: "'Figtree', -apple-system, BlinkMacSystemFont, 'Segoe UI', Roboto, Helvetica, Arial, sans-serif"
            },
            code: {
              fontFamily: "'JetBrains Mono', 'SF Mono', Menlo, Consolas, monospace"
            }
          },
          sidebar: {
            backgroundColor: '#f5f6f6',
            textColor: '#12242e',
            activeTextColor: '#105984'
          },
          rightPanel: {
            backgroundColor: '#0e2230'
          }
        }
      },
      container
    );
  }

  if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', mountRedoc, { once: true });
  } else {
    mountRedoc();
  }
})();
