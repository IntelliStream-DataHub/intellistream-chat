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

package ai.intellistream.chat.cleanup;

import io.micronaut.context.annotation.ConfigurationProperties;

import java.time.Duration;

/** Config for scheduled cleanup sweeps ({@code ichat.cleanup.*}). Safe dry-run default. */
@ConfigurationProperties("ichat.cleanup")
public class CleanupProperties {

    private boolean enabled = true;
    private boolean dryRun = true;
    private Duration grace = Duration.ofHours(24);

    public boolean isEnabled() { return enabled; }
    public void setEnabled(boolean enabled) { this.enabled = enabled; }

    public boolean isDryRun() { return dryRun; }
    public void setDryRun(boolean dryRun) { this.dryRun = dryRun; }

    public Duration getGrace() { return grace; }
    public void setGrace(Duration grace) { this.grace = grace != null ? grace : Duration.ofHours(24); }
}
