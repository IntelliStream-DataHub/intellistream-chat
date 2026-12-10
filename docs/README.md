# Marketing site

Three standalone, self-contained pages for **intellistream.ai** — none are part of the Spring Boot
build and none are served by the app (the app's in-product landing page is
`src/main/resources/templates/landing.html`, and the in-app API reference is served at `/api-docs`).
Deploy them to any static host, side by side, so the relative links between them resolve.

- `index.html` — the landing page. Header nav, hero, quick start, screenshots, and the
  Why / Features / Performance / Stack / Secrets sections.
- `docs.html` — the documentation site: using the app, the full `ichat.*` and `ICHAT_*`
  configuration reference, and a chapter on tuning PostgreSQL for this workload.
- `api.html` — interactive OpenAPI 3.1 REST + MCP API reference built with Redocly CLI from
  `src/main/resources/openapi/openapi.yaml` and `docs/redoc-template.hbs` (self-contained single
  HTML file with `--inlineBundle` and `--openapi.disableTelemetry=true`). Rebuild after editing the
  spec:

  ```bash
  ./docs/build-api-docs.sh
  ```

All three are single files with inline CSS and JS and no external requests, images included as data
URIs. That is deliberate: they have to work from a `file://` URL, from a bucket, and from behind a
CSP that allows nothing off-origin. Keep it that way — no CDN fonts, no analytics snippet.

`docs.html` copies `index.html`'s custom properties (`--bg`, `--brand`, `--peach`, `--band`, …)
rather than importing them. If you restyle one, restyle the other.
