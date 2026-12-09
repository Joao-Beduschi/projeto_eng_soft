package com.cloudstorage.exception;

import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;

public final class BrowserErrorPages {
    private BrowserErrorPages() {
    }

    public static boolean send(HttpServletRequest request, HttpServletResponse response, int status)
            throws IOException {
        String path = request.getRequestURI().substring(request.getContextPath().length());
        String accept = request.getHeader(HttpHeaders.ACCEPT);
        if (request.getDispatcherType() == DispatcherType.ERROR || response.isCommitted()
                || path.equals("/api") || path.startsWith("/api/")
                || accept == null || !accept.contains(MediaType.TEXT_HTML_VALUE)) {
            return false;
        }
        response.sendError(status);
        return true;
    }
}
