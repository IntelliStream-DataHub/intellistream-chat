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

import io.micronaut.core.convert.ArgumentConversionContext;
import io.micronaut.core.type.Argument;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.bind.binders.TypedRequestArgumentBinder;
import jakarta.inject.Singleton;

/**
 * Binds {@link TenantContext} directly as a controller method parameter from the request attribute
 * populated by {@link TenantResolutionFilter} ({@link TenantContext#REQUEST_ATTR}).
 *
 * <p>Returns {@link BindingResult#unsatisfied()} until {@link TenantResolutionFilter} has run
 * ({@link TenantResolutionFilter#ATTR_FILTER_APPLIED}), then returns {@link BindingResult#empty()}
 * for {@code @Nullable TenantContext} parameters on optional-tenant routes (e.g. {@code /},
 * {@code /workspaces}, {@code /api/session}, {@code /s/*}) and {@link BindingResult#unsatisfied()}
 * when a required {@code TenantContext} parameter is missing.
 */
@Singleton
public final class TenantContextBinder implements TypedRequestArgumentBinder<TenantContext> {

    private static final Argument<TenantContext> TYPE = Argument.of(TenantContext.class);

    @Override
    public Argument<TenantContext> argumentType() {
        return TYPE;
    }

    @Override
    public BindingResult<TenantContext> bind(ArgumentConversionContext<TenantContext> context,
                                             HttpRequest<?> source) {
        var opt = source.getAttribute(TenantContext.REQUEST_ATTR, TenantContext.class);
        if (opt.isPresent()) {
            return () -> opt;
        }
        boolean filterRan = Boolean.TRUE.equals(
                source.getAttribute(TenantResolutionFilter.ATTR_FILTER_APPLIED, Boolean.class).orElse(false));
        if (filterRan && context.getArgument().isNullable()) {
            return BindingResult.empty();
        }
        return BindingResult.unsatisfied();
    }
}
