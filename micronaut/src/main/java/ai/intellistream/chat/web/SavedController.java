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

package ai.intellistream.chat.web;

import ai.intellistream.chat.i18n.TimeFormats;
import ai.intellistream.chat.security.CurrentUser;
import ai.intellistream.chat.security.TenantContext;
import ai.intellistream.chat.service.SavedMessageService;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.MediaType;
import io.micronaut.http.annotation.Controller;
import io.micronaut.http.annotation.Get;
import io.micronaut.http.annotation.Produces;
import io.micronaut.scheduling.TaskExecutors;
import io.micronaut.scheduling.annotation.ExecuteOn;
import io.micronaut.security.annotation.Secured;
import io.micronaut.security.authentication.Authentication;
import io.micronaut.security.rules.SecurityRule;
import io.micronaut.views.ModelAndView;

import java.util.HashMap;
import java.util.Map;

@Controller
@Secured(SecurityRule.IS_AUTHENTICATED)
@ExecuteOn(TaskExecutors.BLOCKING)
public class SavedController {

    private final CurrentUser currentUser;
    private final SavedMessageService saved;
    private final TimeFormats timeFormats;

    public SavedController(CurrentUser currentUser,
                           SavedMessageService saved,
                           TimeFormats timeFormats) {
        this.currentUser = currentUser;
        this.saved = saved;
        this.timeFormats = timeFormats;
    }

    @Get("/saved")
    @Produces(MediaType.TEXT_HTML)
    public ModelAndView<Map<String, Object>> saved(Authentication auth,
                                                   TenantContext tenant,
                                                   HttpRequest<?> request) {
        var me = currentUser.resolve(auth, tenant);
        var model = new HashMap<String, Object>();
        model.put("me", me);
        timeFormats.into(model, me, request);
        model.put("savedCount", saved.countFor(me));
        return new ModelAndView<>("saved", model);
    }
}
