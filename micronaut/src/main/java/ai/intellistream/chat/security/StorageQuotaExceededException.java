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

package ai.intellistream.chat.security;

public class StorageQuotaExceededException extends RuntimeException {

    private final long quotaBytes;
    private final long usedBytes;

    public StorageQuotaExceededException(long quotaBytes, long usedBytes) {
        super("Storage quota exceeded (" + mib(usedBytes) + " of " + mib(quotaBytes) + " MiB used)");
        this.quotaBytes = quotaBytes;
        this.usedBytes = usedBytes;
    }

    public long getQuotaBytes() {
        return quotaBytes;
    }

    public long getUsedBytes() {
        return usedBytes;
    }

    public long getRemainingBytes() {
        return Math.max(0L, quotaBytes - usedBytes);
    }

    private static long mib(long bytes) {
        return bytes / (1024 * 1024);
    }
}
