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

package ai.intellistream.chat.service;

import io.micronaut.context.annotation.Value;
import jakarta.inject.Singleton;

import java.io.InputStream;
import java.util.Arrays;
import java.util.List;
import java.util.Properties;
import java.util.Set;

/**
 * Resolves content-versioned JS/CSS bundle URLs built by {@code assets.gradle} (prod) or
 * original source file URLs when {@code ichat.assets.unbundled=true} (dev).
 */
@Singleton
public class AssetService {

    private static final String REGISTRY = "asset-bundles.properties";
    private static final Set<String> DARK_THEMES =
            Set.of("dark", "midnight", "carbon", "forest", "dusk");
    private static final String HLJS_DARK_URL = "/css/vendor/highlight-github-dark.min.css?v=11.12.0";
    private static final String HLJS_LIGHT_URL = "/css/vendor/highlight-github.min.css?v=11.12.0";

    private final boolean unbundled;
    private final Properties registry;

    public AssetService(@Value("${ichat.assets.unbundled:false}") boolean unbundled) {
        this.unbundled = unbundled;
        this.registry = loadRegistry();
    }

    public boolean isUnbundled() {
        return unbundled;
    }

    public String hljsThemeUrl(String theme) {
        return theme != null && DARK_THEMES.contains(theme) ? HLJS_DARK_URL : HLJS_LIGHT_URL;
    }

    public String url(String bundleName) {
        var list = urls(bundleName);
        return list.isEmpty() ? "" : list.getFirst();
    }

    public List<String> urls(String bundleName) {
        String bundleUrl = registry.getProperty(bundleName + ".bundle");
        if (bundleUrl == null) {
            throw new IllegalArgumentException("Unknown asset bundle: " + bundleName);
        }
        if (!unbundled) {
            return List.of(bundleUrl);
        }
        String sources = registry.getProperty(bundleName + ".sources", "");
        return sources.isBlank() ? List.of() : Arrays.asList(sources.split(","));
    }

    private static Properties loadRegistry() {
        Properties props = new Properties();
        try (InputStream in = AssetService.class.getClassLoader().getResourceAsStream(REGISTRY)) {
            if (in == null) {
                throw new IllegalStateException(
                        REGISTRY + " not found on the classpath — build the assets first (./gradlew buildAssets).");
            }
            props.load(in);
        } catch (IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("Failed to load " + REGISTRY, e);
        }
        return props;
    }
}
