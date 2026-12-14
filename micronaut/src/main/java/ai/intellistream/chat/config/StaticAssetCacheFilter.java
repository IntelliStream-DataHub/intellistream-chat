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

package ai.intellistream.chat.config;

import io.micronaut.core.annotation.Order;
import io.micronaut.core.order.Ordered;
import io.micronaut.http.HttpHeaders;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.MutableHttpResponse;
import io.micronaut.http.annotation.ResponseFilter;
import io.micronaut.http.annotation.ServerFilter;

/**
 * Sets {@code Cache-Control} per static asset URL rather than per directory: versioned URLs
 * carrying {@code ?v=<hash>} are immutable for one year; unversioned URLs revalidate after 60s.
 *
 * <p>Applied only to successful ({@code 2xx}) and {@code 304 Not Modified} responses so a transient
 * 404/500 during a rolling deploy is never pinned as {@code immutable} by a browser or proxy cache.
 */
@ServerFilter({"/js/**", "/css/**", "/img/**", "/fonts/**"})
@Order(Ordered.LOWEST_PRECEDENCE)
public final class StaticAssetCacheFilter {

    public static final String VERSIONED = "public, max-age=31536000, immutable";
    public static final String UNVERSIONED = "public, max-age=60, must-revalidate";

    @ResponseFilter
    public void applyCacheControl(HttpRequest<?> request, MutableHttpResponse<?> response) {
        int status = response.code();
        if (!((status >= 200 && status < 300) || status == 304)) {
            return;
        }
        String query = request.getUri().getRawQuery();
        var headers = response.getHeaders();
        headers.set(HttpHeaders.CACHE_CONTROL, hasVersionParam(query) ? VERSIONED : UNVERSIONED);
        headers.remove(HttpHeaders.PRAGMA);
        headers.remove(HttpHeaders.EXPIRES);
    }

    public static boolean hasVersionParam(String rawQuery) {
        if (rawQuery == null || rawQuery.isEmpty()) {
            return false;
        }
        for (String pair : rawQuery.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0 && "v".equals(pair.substring(0, eq)) && eq + 1 < pair.length()) {
                return true;
            }
        }
        return false;
    }
}
