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

package ai.intellistream.chat.web.dto;

import io.micronaut.serde.annotation.Serdeable;
import org.jspecify.annotations.Nullable;

import java.time.Instant;
import java.util.List;

@Serdeable
public record AboutDto(
        String name,
        String version,
        @Nullable Instant buildTime,
        String license,
        String licenseUrl,
        String copyright,
        @Nullable ServerInfo server,
        @Nullable List<Component> components) {

    @Serdeable
    public record ServerInfo(
            String javaVersion,
            String javaVendor,
            String jvm,
            String os,
            String arch,
            int availableProcessors,
            long maxHeapMb,
            long uptimeSeconds,
            String timeZone) {}

    @Serdeable
    public record Component(String name, @Nullable String version) {}
}
