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

import ai.intellistream.chat.security.CsrfProtectionFilter;
import io.micronaut.context.event.BeanCreatedEvent;
import io.micronaut.context.event.BeanCreatedEventListener;
import jakarta.inject.Singleton;
import ognl.ObjectPropertyAccessor;
import ognl.OgnlException;
import ognl.OgnlRuntime;
import org.thymeleaf.TemplateEngine;
import org.thymeleaf.context.IExpressionContext;
import org.thymeleaf.context.ITemplateContext;
import org.thymeleaf.dialect.AbstractProcessorDialect;
import org.thymeleaf.dialect.IDialect;
import org.thymeleaf.engine.AttributeName;
import org.thymeleaf.model.IOpenElementTag;
import org.thymeleaf.model.IProcessableElementTag;
import org.thymeleaf.processor.IProcessor;
import org.thymeleaf.processor.element.AbstractAttributeTagProcessor;
import org.thymeleaf.processor.element.AbstractElementTagProcessor;
import org.thymeleaf.processor.element.IElementTagStructureHandler;
import org.thymeleaf.standard.StandardDialect;
import org.thymeleaf.standard.expression.IStandardVariableExpression;
import org.thymeleaf.standard.expression.IStandardVariableExpressionEvaluator;
import org.thymeleaf.standard.expression.SelectionVariableExpression;
import org.thymeleaf.standard.expression.StandardExpressionExecutionContext;
import org.thymeleaf.standard.expression.VariableExpression;
import org.thymeleaf.standard.processor.StandardIfTagProcessor;
import org.thymeleaf.templatemode.TemplateMode;
import org.thymeleaf.util.EscapedAttributeUtils;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.RecordComponent;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Configures Thymeleaf 3.1 + OGNL for seamless rendering of the shared Spring/Micronaut templates:
 * <ul>
 *   <li>Registers {@link RecordPropertyAccessor} on {@link OgnlRuntime} so OGNL property expressions
 *       like {@code ${me.username}}, {@code ${sidebar.favourites}}, {@code ${results.hasNext}}, and
 *       {@code ${settings.exposeUserEmails}} resolve transparently on Java {@code record}s.</li>
 *   <li>Registers {@link CsrfFormDialect} so every {@code <form method="post">} automatically
 *       receives a hidden {@code _csrf} input matching {@link CsrfProtectionFilter} (parity with
 *       Spring's {@code ThymeleafRequestDataValueProcessor}).</li>
 *   <li>Registers {@link SecurityAttributeDialect} for {@code sec:authorize="hasRole('ADMIN')"}
 *       backed by the live {@code isWorkspaceAdmin} flag set by {@code CommonViewModelDecorator}.</li>
 * </ul>
 */
@Singleton
public class ThymeleafConfig implements BeanCreatedEventListener<TemplateEngine> {

    static {
        OgnlRuntime.setPropertyAccessor(Record.class, new RecordPropertyAccessor());
    }

    @Override
    public TemplateEngine onCreated(BeanCreatedEvent<TemplateEngine> event) {
        TemplateEngine engine = event.getBean();
        for (IDialect dialect : engine.getDialects()) {
            if (dialect instanceof StandardDialect sd) {
                sd.setVariableExpressionEvaluator(new SpelCompatOgnlEvaluator(sd.getVariableExpressionEvaluator()));
            }
        }
        engine.addDialect(new CsrfFormDialect());
        engine.addDialect(new SecurityAttributeDialect());
        return engine;
    }

    /**
     * Translates the two SpEL shorthands present in shared Spring/Micronaut templates ({@code a?.b}
     * safe navigation and {@code a ?: b} Elvis operator) into standard OGNL ternary expressions
     * before delegating to Thymeleaf's default {@code OGNLVariableExpressionEvaluator}.
     */
    static final class SpelCompatOgnlEvaluator implements IStandardVariableExpressionEvaluator {

        private static final ConcurrentHashMap<String, String> REWRITE_CACHE = new ConcurrentHashMap<>();
        private final IStandardVariableExpressionEvaluator delegate;

        SpelCompatOgnlEvaluator(IStandardVariableExpressionEvaluator delegate) {
            this.delegate = delegate;
        }

        @Override
        public Object evaluate(IExpressionContext context,
                               IStandardVariableExpression expression,
                               StandardExpressionExecutionContext expContext) {
            String raw = expression.getExpression();
            if (raw != null && (raw.contains("?:") || raw.contains("?."))) {
                String rewritten = REWRITE_CACHE.computeIfAbsent(raw, SpelCompatOgnlEvaluator::rewriteSpelToOgnl);
                if (!rewritten.equals(raw)) {
                    IStandardVariableExpression adapted = (expression instanceof SelectionVariableExpression)
                            ? new SelectionVariableExpression(rewritten)
                            : new VariableExpression(rewritten);
                    return delegate.evaluate(context, adapted, expContext);
                }
            }
            return delegate.evaluate(context, expression, expContext);
        }

        static String rewriteSpelToOgnl(String expr) {
            String s = rewriteSafeNav(expr);
            return rewriteElvis(s);
        }

        private static String rewriteSafeNav(String expr) {
            StringBuilder out = new StringBuilder(expr.length() + 16);
            boolean inSingleQuote = false;
            int i = 0;
            while (i < expr.length()) {
                char c = expr.charAt(i);
                if (c == '\'' && (i == 0 || expr.charAt(i - 1) != '\\')) {
                    inSingleQuote = !inSingleQuote;
                    out.append(c);
                    i++;
                    continue;
                }
                if (!inSingleQuote && c == '?' && i + 1 < expr.length() && expr.charAt(i + 1) == '.') {
                    int lhsEnd = out.length();
                    int lhsStart = scanSafeNavLhsLeft(out, lhsEnd);
                    int rhsStart = i + 2;
                    int rhsEnd = rhsStart;
                    while (rhsEnd < expr.length() && isIdentChar(expr.charAt(rhsEnd))) {
                        rhsEnd++;
                    }
                    if (lhsStart < lhsEnd && rhsStart < rhsEnd) {
                        String lhs = out.substring(lhsStart, lhsEnd);
                        String rhs = expr.substring(rhsStart, rhsEnd);
                        out.setLength(lhsStart);
                        out.append('(').append(lhs).append(" != null ? ")
                                .append(lhs).append('.').append(rhs).append(" : null)");
                        i = rhsEnd;
                        continue;
                    }
                }
                out.append(c);
                i++;
            }
            return out.toString();
        }

        private static int scanSafeNavLhsLeft(StringBuilder out, int end) {
            if (end > 0 && out.charAt(end - 1) == ')') {
                int depth = 0;
                boolean inQuote = false;
                for (int j = end - 1; j >= 0; j--) {
                    char ch = out.charAt(j);
                    if (ch == '\'' && (j == 0 || out.charAt(j - 1) != '\\')) {
                        inQuote = !inQuote;
                    } else if (!inQuote) {
                        if (ch == ')') depth++;
                        else if (ch == '(') {
                            depth--;
                            if (depth == 0) return j;
                        }
                    }
                }
                return end;
            }
            int lhsStart = end;
            while (lhsStart > 0 && isIdentOrDot(out.charAt(lhsStart - 1))) {
                lhsStart--;
            }
            return lhsStart;
        }

        private static String rewriteElvis(String expr) {
            String current = expr;
            for (int guard = 0; guard < 8; guard++) {
                int pos = findOutsideQuotes(current, "?:");
                if (pos < 0) break;
                int lhsEnd = pos;
                while (lhsEnd > 0 && Character.isWhitespace(current.charAt(lhsEnd - 1))) lhsEnd--;
                int lhsStart = scanOperandLeft(current, lhsEnd);
                int rhsStart = pos + 2;
                while (rhsStart < current.length() && Character.isWhitespace(current.charAt(rhsStart))) rhsStart++;
                int rhsEnd = scanOperandRight(current, rhsStart);
                String lhs = current.substring(lhsStart, lhsEnd);
                String rhs = current.substring(rhsStart, rhsEnd);
                if (lhs.isEmpty() || rhs.isEmpty()) break;
                current = current.substring(0, lhsStart)
                        + "(" + lhs + " != null && !''.equals(" + lhs + ") ? " + lhs + " : " + rhs + ")"
                        + current.substring(rhsEnd);
            }
            return current;
        }

        private static int findOutsideQuotes(String s, String needle) {
            boolean inSingleQuote = false;
            for (int i = 0; i <= s.length() - needle.length(); i++) {
                char c = s.charAt(i);
                if (c == '\'' && (i == 0 || s.charAt(i - 1) != '\\')) {
                    inSingleQuote = !inSingleQuote;
                } else if (!inSingleQuote && s.startsWith(needle, i)) {
                    return i;
                }
            }
            return -1;
        }

        private static int scanOperandLeft(String s, int end) {
            int depth = 0;
            boolean inSingleQuote = false;
            int i = end;
            while (i > 0) {
                char c = s.charAt(i - 1);
                if (c == '\'' && (i < 2 || s.charAt(i - 2) != '\\')) {
                    inSingleQuote = !inSingleQuote;
                } else if (!inSingleQuote) {
                    if (c == ')') depth++;
                    else if (c == '(') {
                        if (depth == 0) break;
                        depth--;
                    } else if (depth == 0 && (c == ',' || c == '?' || c == ':' || c == '+' || c == '=')) {
                        break;
                    }
                }
                i--;
            }
            while (i < end && Character.isWhitespace(s.charAt(i))) i++;
            return i;
        }

        private static int scanOperandRight(String s, int start) {
            int depth = 0;
            boolean inSingleQuote = false;
            int i = start;
            while (i < s.length()) {
                char c = s.charAt(i);
                if (c == '\'' && (i == 0 || s.charAt(i - 1) != '\\')) {
                    inSingleQuote = !inSingleQuote;
                } else if (!inSingleQuote) {
                    if (c == '(') depth++;
                    else if (c == ')') {
                        if (depth == 0) break;
                        depth--;
                    } else if (depth == 0 && c == ',') {
                        break;
                    }
                }
                i++;
            }
            while (i > start && Character.isWhitespace(s.charAt(i - 1))) i--;
            return i;
        }

        private static boolean isIdentChar(char c) {
            return Character.isLetterOrDigit(c) || c == '_';
        }

        private static boolean isIdentOrDot(char c) {
            return isIdentChar(c) || c == '.';
        }
    }

    /**
     * Resolves Java record component accessors ({@code foo()}) and zero-arg accessor methods
     * ({@code favourites()}, {@code hasNext()}, etc.) for OGNL property expressions, falling back
     * to standard JavaBean getter resolution ({@code getX}/{@code isX}).
     */
    static final class RecordPropertyAccessor extends ObjectPropertyAccessor {

        private static final ConcurrentHashMap<Class<?>, Map<String, Method>> CACHE = new ConcurrentHashMap<>();

        @Override
        @SuppressWarnings("rawtypes")
        public Object getProperty(Map context, Object target, Object name) throws OgnlException {
            if (target instanceof Record && name instanceof String prop) {
                Method accessor = accessorsFor(target.getClass()).get(prop);
                if (accessor != null) {
                    try {
                        return accessor.invoke(target);
                    } catch (ReflectiveOperationException e) {
                        throw new OgnlException("Failed to read record property " + prop
                                + " on " + target.getClass().getName(), e);
                    }
                }
            }
            return super.getProperty(context, target, name);
        }

        private static Map<String, Method> accessorsFor(Class<?> type) {
            return CACHE.computeIfAbsent(type, cls -> {
                var map = new HashMap<String, Method>();
                RecordComponent[] components = cls.getRecordComponents();
                if (components != null) {
                    for (RecordComponent rc : components) {
                        Method m = rc.getAccessor();
                        m.setAccessible(true);
                        map.put(rc.getName(), m);
                    }
                }
                for (Method m : cls.getMethods()) {
                    if (m.getParameterCount() == 0
                            && m.getReturnType() != void.class
                            && !Modifier.isStatic(m.getModifiers())
                            && m.getDeclaringClass() != Object.class) {
                        m.setAccessible(true);
                        String n = m.getName();
                        if (!map.containsKey(n)) {
                            map.put(n, m);
                        }
                        if (n.startsWith("is") && n.length() > 2
                                && (m.getReturnType() == boolean.class || m.getReturnType() == Boolean.class)) {
                            String beanName = Character.toLowerCase(n.charAt(2)) + n.substring(3);
                            map.putIfAbsent(beanName, m);
                        }
                    }
                }
                return Map.copyOf(map);
            });
        }
    }

    /** Auto-injects {@code <input type="hidden" name="_csrf" value="..."/>} into POST forms. */
    static final class CsrfFormDialect extends AbstractProcessorDialect {
        CsrfFormDialect() {
            super("IntelliStream CSRF Form Dialect", "ichat-csrf", StandardDialect.PROCESSOR_PRECEDENCE + 100);
        }

        @Override
        public Set<IProcessor> getProcessors(String dialectPrefix) {
            return Set.of(new PostFormCsrfProcessor());
        }
    }

    static final class PostFormCsrfProcessor extends AbstractElementTagProcessor {
        PostFormCsrfProcessor() {
            super(TemplateMode.HTML, null, "form", false, null, false,
                    StandardDialect.PROCESSOR_PRECEDENCE + 100);
        }

        @Override
        protected void doProcess(ITemplateContext context,
                                 IProcessableElementTag tag,
                                 IElementTagStructureHandler structureHandler) {
            if (!(tag instanceof IOpenElementTag)) {
                return;
            }
            String method = tag.getAttributeValue("method");
            if (method == null || !"post".equalsIgnoreCase(method.trim())) {
                return;
            }
            Object raw = context.getVariable("_csrf");
            if (!(raw instanceof CsrfProtectionFilter.CsrfTokenView csrf)
                    || csrf.token() == null || csrf.token().isBlank()) {
                return;
            }
            var factory = context.getModelFactory();
            var model = factory.createModel();
            var mode = context.getTemplateMode();
            var attrs = new java.util.LinkedHashMap<String, String>(3);
            attrs.put("type", "hidden");
            attrs.put("name", EscapedAttributeUtils.escapeAttribute(mode, csrf.parameterName()));
            attrs.put("value", EscapedAttributeUtils.escapeAttribute(mode, csrf.token()));
            model.add(factory.createStandaloneElementTag(
                    "input",
                    attrs,
                    org.thymeleaf.model.AttributeValueQuotes.DOUBLE,
                    false,
                    true));
            structureHandler.insertImmediatelyAfter(model, false);
        }
    }

    /** Evaluates {@code sec:authorize="hasRole('ADMIN')"} (and {@code isAuthenticated()}). */
    static final class SecurityAttributeDialect extends AbstractProcessorDialect {
        SecurityAttributeDialect() {
            super("IntelliStream Security Dialect", "sec", StandardDialect.PROCESSOR_PRECEDENCE);
        }

        @Override
        public Set<IProcessor> getProcessors(String dialectPrefix) {
            return Set.of(new AuthorizeAttributeProcessor(dialectPrefix));
        }
    }

    static final class AuthorizeAttributeProcessor extends AbstractAttributeTagProcessor {
        AuthorizeAttributeProcessor(String dialectPrefix) {
            super(TemplateMode.HTML, dialectPrefix, null, false, "authorize", true,
                    StandardIfTagProcessor.PRECEDENCE, true);
        }

        @Override
        protected void doProcess(ITemplateContext context,
                                 IProcessableElementTag tag,
                                 AttributeName attributeName,
                                 String attributeValue,
                                 IElementTagStructureHandler structureHandler) {
            String expr = attributeValue == null ? "" : attributeValue.trim();
            boolean allowed;
            if ("hasRole('ADMIN')".equals(expr) || "hasRole(\"ADMIN\")".equals(expr)
                    || "hasAuthority('ROLE_ADMIN')".equals(expr)) {
                allowed = Boolean.TRUE.equals(context.getVariable("tenantAdmin"))
                        || Boolean.TRUE.equals(context.getVariable("isWorkspaceAdmin"));
            } else if ("isAuthenticated()".equals(expr)) {
                allowed = context.getVariable("me") != null;
            } else {
                allowed = false;
            }
            if (!allowed) {
                structureHandler.removeElement();
            }
        }
    }
}
