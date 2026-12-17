package com.samwan.kibetipay.shared.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.server.PathContainer;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import org.springframework.web.util.ServletRequestPathUtils;
import org.springframework.web.util.pattern.PathPattern;

final class AdminAuditFilter extends OncePerRequestFilter {
    private static final Logger log = LoggerFactory.getLogger(AdminAuditFilter.class);
    private static final PathPatternRequestMatcher ADMIN = PathPatternRequestMatcher.pathPattern("/api/admin/**");
    private static final Set<String> MUTATIONS = Set.of("POST", "PUT", "PATCH", "DELETE");
    private final AdminRequestAudit audit;
    private final List<Route> routes = new ArrayList<>();

    AdminAuditFilter(AdminRequestAudit audit, RequestMappingHandlerMapping mappings) {
        this.audit = audit;
        // Authorization can reject a request before MVC sets its matching pattern and URI variables.
        mappings.getHandlerMethods().forEach((mapping, handler) -> {
            var paths = mapping.getPathPatternsCondition();
            if (paths != null) {
                for (PathPattern pattern : paths.getPatterns()) {
                    if (pattern.getPatternString().startsWith("/api/admin/")) {
                        var methods = mapping.getMethodsCondition().getMethods();
                        routes.add(new Route(pattern, methods, uuidVariable(handler)));
                    }
                }
            }
        });
        routes.sort(Comparator.comparing(Route::pattern));
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !MUTATIONS.contains(request.getMethod()) || !ADMIN.matches(request);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        var auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !auth.isAuthenticated() || auth instanceof AnonymousAuthenticationToken) {
            chain.doFilter(request, response);
            return;
        }

        var actor = auth.getName();
        var action = resolve(RequestMethod.valueOf(request.getMethod()),
                ServletRequestPathUtils.parse(request).pathWithinApplication());
        int status = HttpServletResponse.SC_INTERNAL_SERVER_ERROR;
        try {
            chain.doFilter(request, response);
            status = response.getStatus();
        } finally {
            try {
                audit.append(actor, action.name(), action.targetId(), status);
            } catch (RuntimeException ex) {
                // A domain operation may already have committed. Never replace its response or encourage retries.
                log.error("Failed to persist admin request audit ({})", ex.getClass().getSimpleName());
            }
        }
    }

    private Action resolve(RequestMethod method, PathContainer path) {
        for (Route route : routes) {
            if (!route.methods().isEmpty() && !route.methods().contains(method)) {
                continue;
            }
            var match = route.pattern().matchAndExtract(path);
            if (match != null) {
                String variable = route.uuidVariable();
                UUID target = variable == null ? null : parseId(match.getUriVariables().get(variable));
                return new Action(method + " " + route.pattern().getPatternString(), target);
            }
        }
        return new Action(method + " /api/admin/**", null);
    }

    private static @Nullable String uuidVariable(HandlerMethod handler) {
        for (var parameter : handler.getMethodParameters()) {
            var variable = parameter.getParameterAnnotation(PathVariable.class);
            if (variable != null && parameter.getParameterType() == UUID.class) {
                String name = variable.name().isEmpty() ? parameter.getParameter().getName() : variable.name();
                if (name.equals("id") || name.endsWith("Id")) {
                    return name;
                }
            }
        }
        return null;
    }

    private static @Nullable UUID parseId(@Nullable String value) {
        if (value == null || value.length() != 36) {
            return null;
        }
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }

    private record Route(PathPattern pattern, Set<RequestMethod> methods, @Nullable String uuidVariable) {}
    private record Action(String name, @Nullable UUID targetId) {}
}
