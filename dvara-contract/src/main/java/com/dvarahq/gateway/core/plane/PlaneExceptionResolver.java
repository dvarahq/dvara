/*
 * Copyright 2026 DVARA Labs, Inc.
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
package com.dvarahq.gateway.core.plane;

import com.dvarahq.core.plane.GatewayPlane;
import jakarta.servlet.http.HttpServletRequest;
import org.jspecify.annotations.Nullable;
import org.springframework.core.Ordered;
import org.springframework.web.method.ControllerAdviceBean;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.method.annotation.ExceptionHandlerMethodResolver;
import org.springframework.web.servlet.HandlerExceptionResolver;
import org.springframework.web.servlet.handler.HandlerExceptionResolverComposite;
import org.springframework.web.servlet.mvc.method.annotation.ExceptionHandlerExceptionResolver;
import org.springframework.web.servlet.mvc.method.annotation.ServletInvocableHandlerMethod;
import org.springframework.web.context.request.ServletWebRequest;

import java.lang.reflect.Method;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Answers an exception raised on a plane's path with that plane's own advices, and only those.
 *
 * <p><b>Why ordering the advices could not do this.</b> The gateway hosts one {@code @RestControllerAdvice} per
 * plane, and three of them carry {@code @ExceptionHandler(Exception.class)}. Spring's
 * {@code ExceptionHandlerExceptionResolver} takes the first advice, in order, that has a method for the thrown
 * type, and does not look at the path. So whichever catch-all comes first answers for every plane:
 * {@code GlobalExceptionHandler} first renders {@code /mcp} and {@code /a2a} errors in the LLM
 * plane's envelope, and a plane advice first would render {@code /v1} errors in its own and swallow the LLM plane's
 * 405s. A {@code basePackages} scope does not help either: an exception raised before a controller is selected
 * (404, 405, 415) has no controller to match, and a scoped advice is never consulted for it.
 *
 * <p><b>What this does instead.</b> It runs ahead of the MVC exception resolver, applies only to a request on its
 * plane's path, and consults the controller's own {@code @ExceptionHandler} methods and then the advices declared in
 * its plane's package, in their declared order. It answers exactly what those advices answer; a request on any other
 * path, or an exception none of them handles, falls through to the MVC resolver unchanged, so the LLM plane's
 * errors and the neutral envelope for a path no plane claims are untouched.
 *
 * <p>It borrows the argument resolvers, return value handlers, message converters and content negotiation of the
 * MVC's own resolver, so an advice answers here exactly as it would there.
 */
public class PlaneExceptionResolver extends ExceptionHandlerExceptionResolver {

    /**
     * After Spring Boot's {@code DefaultErrorAttributes} ({@code HIGHEST_PRECEDENCE}), which only records the
     * exception, and before the MVC resolver composite (order 0).
     */
    public static final int ORDER = Ordered.HIGHEST_PRECEDENCE + 100;

    private final GatewayPlane plane;
    private final String advicePackage;
    private final Map<Class<?>, ExceptionHandlerMethodResolver> controllerHandlers = new ConcurrentHashMap<>();

    /**
     * @param plane         the plane whose path this answers for
     * @param advicePackage the package, with its subpackages, holding that plane's advices
     * @param mvc           the MVC's {@code handlerExceptionResolver}, whose configuration is copied
     */
    public PlaneExceptionResolver(GatewayPlane plane, String advicePackage, @Nullable HandlerExceptionResolver mvc) {
        this.plane = plane;
        this.advicePackage = advicePackage;
        setOrder(ORDER);
        ExceptionHandlerExceptionResolver template = find(mvc);
        if (template != null) {
            setMessageConverters(template.getMessageConverters());
            setContentNegotiationManager(template.getContentNegotiationManager());
            setErrorResponseInterceptors(template.getErrorResponseInterceptors());
            if (template.getArgumentResolvers() != null) {
                setArgumentResolvers(template.getArgumentResolvers().getResolvers());
            }
            if (template.getReturnValueHandlers() != null) {
                setReturnValueHandlers(template.getReturnValueHandlers().getHandlers());
            }
        }
    }

    public GatewayPlane plane() {
        return plane;
    }

    private static @Nullable ExceptionHandlerExceptionResolver find(@Nullable HandlerExceptionResolver mvc) {
        if (mvc instanceof ExceptionHandlerExceptionResolver direct) {
            return direct;
        }
        if (mvc instanceof HandlerExceptionResolverComposite composite) {
            for (HandlerExceptionResolver r : composite.getExceptionResolvers()) {
                if (r instanceof ExceptionHandlerExceptionResolver found && !(r instanceof PlaneExceptionResolver)) {
                    return found;
                }
            }
        }
        return null;
    }

    @Override
    protected boolean shouldApplyTo(HttpServletRequest request, @Nullable Object handler) {
        return plane.owns(pathWithinApplication(request));
    }

    @Override
    protected @Nullable ServletInvocableHandlerMethod getExceptionHandlerMethod(
            @Nullable HandlerMethod handlerMethod, Exception exception, ServletWebRequest webRequest) {

        // The controller's own @ExceptionHandler methods come first, as they do in the MVC resolver.
        if (handlerMethod != null) {
            Method local = controllerHandlers
                    .computeIfAbsent(handlerMethod.getBeanType(), ExceptionHandlerMethodResolver::new)
                    .resolveMethod(exception);
            if (local != null) {
                return new ServletInvocableHandlerMethod(handlerMethod.getBean(), local, getApplicationContext());
            }
        }

        // Then this plane's advices, in their declared order. Their basePackages scope is not consulted: on this
        // plane's path they are the authority, including for an exception raised before any controller was chosen.
        for (Map.Entry<ControllerAdviceBean, ExceptionHandlerMethodResolver> entry
                : getExceptionHandlerAdviceCache().entrySet()) {
            Class<?> adviceType = entry.getKey().getBeanType();
            if (adviceType == null || !inPlanePackage(adviceType)) {
                continue;
            }
            Method method = entry.getValue().resolveMethod(exception);
            if (method != null) {
                return new ServletInvocableHandlerMethod(entry.getKey().resolveBean(), method, getApplicationContext());
            }
        }
        return null;
    }

    private boolean inPlanePackage(Class<?> type) {
        String pkg = type.getPackageName();
        return pkg.equals(advicePackage) || pkg.startsWith(advicePackage + ".");
    }

    private static String pathWithinApplication(HttpServletRequest request) {
        String uri = request.getRequestURI();
        String context = request.getContextPath();
        if (uri == null) {
            return "";
        }
        return context != null && !context.isEmpty() && uri.startsWith(context) ? uri.substring(context.length()) : uri;
    }
}
