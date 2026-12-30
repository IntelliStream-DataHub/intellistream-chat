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

import io.micronaut.context.annotation.ConfigurationProperties;

/**
 * Connection settings for an optional Postgres read replica ({@code ichat.datasource.replica.*}).
 *
 * <p>Off by default: when {@code enabled=false} (or absent), {@link ReadReplicaDataSourceConfig}
 * is not instantiated and the single default Hikari pool runs untouched. Blank {@code username} /
 * {@code password} inherit the primary's credentials.
 */
@ConfigurationProperties("ichat.datasource.replica")
public class ReadReplicaProperties {

    private boolean enabled = false;
    private String url = "";
    private String username = "";
    private String password = "";
    private Hikari hikari = new Hikari();

    public boolean isEnabled() { return enabled; }
    public void setEnabled(boolean enabled) { this.enabled = enabled; }

    public String getUrl() { return url; }
    public void setUrl(String url) { this.url = url == null ? "" : url; }

    public String getUsername() { return username; }
    public void setUsername(String username) { this.username = username == null ? "" : username; }

    public String getPassword() { return password; }
    public void setPassword(String password) { this.password = password == null ? "" : password; }

    public Hikari getHikari() { return hikari; }
    public void setHikari(Hikari hikari) { this.hikari = hikari == null ? new Hikari() : hikari; }

    public boolean hasUrl() {
        return url != null && !url.isBlank();
    }

    /** Optional HikariCP tuning knobs ({@code ichat.datasource.replica.hikari.*}). */
    @ConfigurationProperties("hikari")
    public static class Hikari {
        private Integer maximumPoolSize;
        private Integer minimumIdle;
        private Long connectionTimeout;
        private Long idleTimeout;
        private Long maxLifetime;
        private String poolName;
        private boolean readOnly = true;

        public Integer getMaximumPoolSize() { return maximumPoolSize; }
        public void setMaximumPoolSize(Integer maximumPoolSize) { this.maximumPoolSize = maximumPoolSize; }

        public Integer getMinimumIdle() { return minimumIdle; }
        public void setMinimumIdle(Integer minimumIdle) { this.minimumIdle = minimumIdle; }

        public Long getConnectionTimeout() { return connectionTimeout; }
        public void setConnectionTimeout(Long connectionTimeout) { this.connectionTimeout = connectionTimeout; }

        public Long getIdleTimeout() { return idleTimeout; }
        public void setIdleTimeout(Long idleTimeout) { this.idleTimeout = idleTimeout; }

        public Long getMaxLifetime() { return maxLifetime; }
        public void setMaxLifetime(Long maxLifetime) { this.maxLifetime = maxLifetime; }

        public String getPoolName() { return poolName; }
        public void setPoolName(String poolName) { this.poolName = poolName; }

        public boolean isReadOnly() { return readOnly; }
        public void setReadOnly(boolean readOnly) { this.readOnly = readOnly; }
    }
}
