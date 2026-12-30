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

package ai.intellistream.chat.calls;

import io.micronaut.context.annotation.ConfigurationProperties;

import java.time.Duration;
import java.util.List;

/** Config for 1:1 WebRTC audio and video calls ({@code ichat.calls.*}). */
@ConfigurationProperties("ichat.calls")
public class CallProperties {

    private boolean enabled = true;
    private List<String> turnUrls = List.of();
    private String turnSecret = "";
    private List<String> stunUrls = List.of();
    private Duration credentialTtl = Duration.ofMinutes(10);
    private boolean forceRelay = true;
    private boolean video = true;
    private Duration ringTimeout = Duration.ofSeconds(45);

    public boolean isConfigured() {
        return enabled && turnUrls != null && !turnUrls.isEmpty()
                && turnSecret != null && !turnSecret.isBlank();
    }

    public boolean isEnabled() { return enabled; }
    public void setEnabled(boolean enabled) { this.enabled = enabled; }

    public List<String> getTurnUrls() { return turnUrls; }
    public void setTurnUrls(List<String> turnUrls) {
        this.turnUrls = turnUrls == null ? List.of() : turnUrls.stream()
                .filter(s -> s != null && !s.isBlank()).map(String::trim).toList();
    }

    public String getTurnSecret() { return turnSecret; }
    public void setTurnSecret(String turnSecret) { this.turnSecret = turnSecret == null ? "" : turnSecret; }

    public List<String> getStunUrls() { return stunUrls; }
    public void setStunUrls(List<String> stunUrls) {
        this.stunUrls = stunUrls == null ? List.of() : stunUrls.stream()
                .filter(s -> s != null && !s.isBlank()).map(String::trim).toList();
    }

    public Duration getCredentialTtl() { return credentialTtl; }
    public void setCredentialTtl(Duration credentialTtl) {
        this.credentialTtl = credentialTtl != null ? credentialTtl : Duration.ofMinutes(10);
    }

    public boolean isForceRelay() { return forceRelay; }
    public void setForceRelay(boolean forceRelay) { this.forceRelay = forceRelay; }

    public boolean isVideo() { return video; }
    public void setVideo(boolean video) { this.video = video; }

    public Duration getRingTimeout() { return ringTimeout; }
    public void setRingTimeout(Duration ringTimeout) {
        this.ringTimeout = ringTimeout != null ? ringTimeout : Duration.ofSeconds(45);
    }
}
