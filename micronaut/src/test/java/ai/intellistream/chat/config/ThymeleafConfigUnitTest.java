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

import ai.intellistream.chat.web.AdminController;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class ThymeleafConfigUnitTest {

    @Test
    void spelCompatRewritesSafeNavAndElvisWithoutTouchingQuotedLiterals() {
        assertThat(ThymeleafConfig.SpelCompatOgnlEvaluator.rewriteSpelToOgnl("originChannel?.id"))
                .isEqualTo("(originChannel != null ? originChannel.id : null)");
        assertThat(ThymeleafConfig.SpelCompatOgnlEvaluator.rewriteSpelToOgnl("a?.b?.c"))
                .isEqualTo("((a != null ? a.b : null) != null ? (a != null ? a.b : null).c : null)");
        assertThat(ThymeleafConfig.SpelCompatOgnlEvaluator.rewriteSpelToOgnl("pinCount ?: 0"))
                .isEqualTo("(pinCount != null && !''.equals(pinCount) ? pinCount : 0)");
        assertThat(ThymeleafConfig.SpelCompatOgnlEvaluator.rewriteSpelToOgnl(
                "#strings.substring(me.displayName ?: me.username, 0, 1)"))
                .isEqualTo("#strings.substring((me.displayName != null && !''.equals(me.displayName) ? me.displayName : me.username), 0, 1)");
        assertThat(ThymeleafConfig.SpelCompatOgnlEvaluator.rewriteSpelToOgnl("'literal ?: untouched'"))
                .isEqualTo("'literal ?: untouched'");
    }

    @Test
    void adminMaskEmailCoversEdgeCases() {
        assertThat(AdminController.maskEmail(null)).isEqualTo("—");
        assertThat(AdminController.maskEmail("")).isEqualTo("—");
        assertThat(AdminController.maskEmail("no-at-sign")).isEqualTo("—");
        assertThat(AdminController.maskEmail("a@example.com")).isEqualTo("a…@example.com");
        assertThat(AdminController.maskEmail("alice@example.com")).isEqualTo("al…@example.com");
    }
}
