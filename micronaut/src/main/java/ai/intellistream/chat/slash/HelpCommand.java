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

package ai.intellistream.chat.slash;

import ai.intellistream.chat.domain.Channel;
import ai.intellistream.chat.domain.User;
import io.micronaut.context.BeanProvider;
import jakarta.inject.Singleton;

@Singleton
public class HelpCommand implements SlashCommand {

    private final BeanProvider<SlashCommandService> registry;

    public HelpCommand(BeanProvider<SlashCommandService> registry) {
        this.registry = registry;
    }

    @Override public String name() { return "help"; }

    @Override public String help() { return "/help — this list"; }

    @Override
    public SlashCommandResult execute(Channel channel, User author, String args) {
        return SlashCommandResult.privately(registry.get().helpText());
    }
}
