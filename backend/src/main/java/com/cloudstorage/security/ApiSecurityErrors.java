package com.cloudstorage.security;

import com.cloudstorage.exception.BrowserErrorPages;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.time.Instant;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.MessageSource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.access.AccessDeniedHandler;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.LocaleResolver;

@Component
public class ApiSecurityErrors {
    private final MessageSource messages;
    private final LocaleResolver localeResolver;

    @Autowired
    public ApiSecurityErrors(MessageSource messages, LocaleResolver localeResolver) {
        this.messages = messages;
        this.localeResolver = localeResolver;
    }

    public AuthenticationEntryPoint authenticationEntryPoint() {
        return (request, response, exception) -> {
            if (isWorkspaceNavigation(request)) {
                response.sendRedirect(request.getContextPath() + "/login");
                return;
            }
            write(request, response, 401, "unauthorized");
        };
    }

    private boolean isWorkspaceNavigation(HttpServletRequest request) {
        String path = request.getRequestURI().substring(request.getContextPath().length());
        String accept = request.getHeader(HttpHeaders.ACCEPT);
        return "GET".equals(request.getMethod()) && accept != null && accept.contains(MediaType.TEXT_HTML_VALUE)
                && ("/files".equals(path) || "/profile".equals(path) || path.startsWith("/folders/"));
    }

    public AccessDeniedHandler accessDeniedHandler() {
        return (request, response, exception) -> {
            if (!BrowserErrorPages.send(request, response, 403)) {
                write(request, response, 403, "forbidden");
            }
        };
    }

    private void write(HttpServletRequest request, HttpServletResponse response,
                       int status, String code) throws IOException {
        String message = messages.getMessage("error." + code, null, localeResolver.resolveLocale(request));
        response.setStatus(status);
        response.setContentType("application/json");
        response.setCharacterEncoding("UTF-8");
        response.getWriter().write("{\"timestamp\":\"" + Instant.now()
                + "\",\"status\":" + status
                + ",\"code\":\"" + code
                + "\",\"message\":\"" + escapeJson(message)
                + "\",\"path\":\"" + escapeJson(request.getRequestURI()) + "\"}");
    }

    private String escapeJson(String value) {
        return value.replace("\\", "\\\\").replace("\"", "\\\"")
                .replace("\n", "\\n").replace("\r", "\\r").replace("\t", "\\t");
    }
}
