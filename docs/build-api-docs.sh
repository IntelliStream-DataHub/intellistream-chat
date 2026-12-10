#!/usr/bin/env bash
# Rebuilds the standalone static Redocly API reference at docs/api.html from
# src/main/resources/openapi/openapi.yaml and docs/redoc-template.hbs.
#
# Guarantees zero telemetry and zero external CDN/font requests so docs/api.html
# satisfies docs/README.md's offline / file:// / strict-CSP invariant.
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT_DIR"

REDOCLY_VERSION="2.89.0"

echo "1/3 Linting OpenAPI specification..."
npx -y "@redocly/cli@${REDOCLY_VERSION}" lint

echo "2/3 Building standalone docs/api.html..."
npx -y "@redocly/cli@${REDOCLY_VERSION}" build-docs main \
  -o docs/api.html \
  --template docs/redoc-template.hbs \
  --inlineBundle \
  --openapi.scrollYOffset=54 \
  --openapi.disableTelemetry=true

echo "3/3 Stripping external CDN/telemetry URLs from standalone bundle..."
node -e '
const fs = require("fs");
const path = "docs/api.html";
let html = fs.readFileSync(path, "utf8");

if (!html.includes("\"disableTelemetry\":true")) {
  throw new Error("Expected disableTelemetry:true in generated docs/api.html");
}

// Keep the "API docs by Redocly" attribution complete without mounting an
// external <img> from cdn.redoc.ly when opened offline or behind a strict CSP.
// Redoc 3 renders <p>API docs by</p> + LG() when expanded and LG() alone when collapsed.
const logoImgRe = /t\?\(0,B\.jsx\)\(`img`,\{alt:`redocly logo`,onError:\(\)=>n\(!1\),src:e\?`https:\/\/cdn\.redoc\.ly\/redoc\/logo-mini-full\.svg`:`https:\/\/cdn\.redoc\.ly\/redoc\/logo-mini\.svg`\}\):null/g;
if (!logoImgRe.test(html)) {
  throw new Error("Could not locate Redocly logo <img> snippet in docs/api.html");
}
html = html.replace(logoImgRe, "t?(0,B.jsx)(`span`,{children:`Redocly`}):null");

// Blank the unused Redocly OTel endpoint and icon CDN base URLs so no off-origin
// URLs remain in the self-contained file, and swap the synthetic RFC 1918 IPv4
// sample in openapi-sampler for an RFC 5737 documentation address (TEST-NET-1).
html = html.replaceAll("https://otel.cloud.redocly.com/v1/traces", "");
html = html.replaceAll("https://cdn.redocly.com/icons/fa/7.0.0", "");
html = html.replaceAll("https://cdn.redocly.com/icons/code/5.24.0", "");
html = html.replace(/return`192\.168\.\d+\.\d+`/g, "return`192.0.2.1`");

for (const forbidden of [
  "otel.cloud.redocly.com",
  "cdn.redoc.ly",
  "cdn.redocly.com",
  "fonts.googleapis.com",
  "\"disableTelemetry\":false"
]) {
  if (html.includes(forbidden)) {
    throw new Error("Forbidden string still present in docs/api.html: " + forbidden);
  }
}
if (/192\.168\.\d+\.\d+/.test(html)) {
  throw new Error("Unexpected RFC 1918 IPv4 sample still present in docs/api.html");
}

fs.writeFileSync(path, html, "utf8");
console.log("Verified docs/api.html (" + Math.round(html.length / 1024) + " KiB, zero external requests).");
'
