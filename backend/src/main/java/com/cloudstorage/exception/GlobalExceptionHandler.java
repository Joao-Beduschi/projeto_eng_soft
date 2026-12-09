package com.cloudstorage.exception;

import com.cloudstorage.dto.ApiError;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.time.Instant;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.MessageSource;
import org.springframework.context.i18n.LocaleContextHolder;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.HttpMediaTypeNotAcceptableException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.multipart.MultipartException;
import org.springframework.web.multipart.support.MissingServletRequestPartException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

@RestControllerAdvice
public class GlobalExceptionHandler {
    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    private final MessageSource messages;

    @Autowired
    public GlobalExceptionHandler(MessageSource messages) {
        this.messages = messages;
    }

    @ExceptionHandler(ApiException.class)
    public ResponseEntity<ApiError> handleApi(ApiException exception, HttpServletRequest request,
                                              HttpServletResponse servletResponse) throws IOException {
        if ((exception.status() == HttpStatus.FORBIDDEN || exception.status() == HttpStatus.NOT_FOUND)
                && BrowserErrorPages.send(request, servletResponse, exception.status().value())) {
            return null;
        }
        return response(exception.status(), exception.code(), exception.resolveMessage(messages), request);
    }

    @ExceptionHandler({MethodArgumentNotValidException.class,
            HttpMessageNotReadableException.class,
            MethodArgumentTypeMismatchException.class,
            MissingServletRequestParameterException.class,
            MissingServletRequestPartException.class})
    public ResponseEntity<ApiError> handleBadRequest(Exception exception, HttpServletRequest request) {
        return response(HttpStatus.BAD_REQUEST, "invalid_request", request);
    }

    @ExceptionHandler(MaxUploadSizeExceededException.class)
    public ResponseEntity<ApiError> handleTooLarge(MaxUploadSizeExceededException exception,
                                                    HttpServletRequest request) {
        return response(HttpStatus.PAYLOAD_TOO_LARGE, "file_too_large", request);
    }

    @ExceptionHandler(MultipartException.class)
    public ResponseEntity<ApiError> handleMultipart(MultipartException exception, HttpServletRequest request) {
        if (hasCause(exception, MaxUploadSizeExceededException.class)) {
            return response(HttpStatus.PAYLOAD_TOO_LARGE, "file_too_large", request);
        }
        return response(HttpStatus.BAD_REQUEST, "invalid_multipart", request);
    }

    @ExceptionHandler(DataIntegrityViolationException.class)
    public ResponseEntity<ApiError> handleConflict(DataIntegrityViolationException exception,
                                                   HttpServletRequest request) {
        return response(HttpStatus.CONFLICT, "data_conflict", request);
    }

    @ExceptionHandler(AccessDeniedException.class)
    public ResponseEntity<ApiError> handleAccessDenied(AccessDeniedException exception,
                                                       HttpServletRequest request,
                                                       HttpServletResponse servletResponse) throws IOException {
        if (BrowserErrorPages.send(request, servletResponse, HttpStatus.FORBIDDEN.value())) {
            return null;
        }
        return response(HttpStatus.FORBIDDEN, "forbidden", request);
    }

    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    public ResponseEntity<ApiError> handleMethod(HttpRequestMethodNotSupportedException exception,
                                                 HttpServletRequest request) {
        return response(HttpStatus.METHOD_NOT_ALLOWED, "method_not_allowed", request, exception.getHeaders());
    }

    @ExceptionHandler(HttpMediaTypeNotAcceptableException.class)
    public ResponseEntity<Void> handleNotAcceptable(HttpMediaTypeNotAcceptableException exception) {
        // The client has rejected the representation used by the error envelope.
        return ResponseEntity.status(exception.getStatusCode()).headers(exception.getHeaders()).build();
    }

    @ExceptionHandler(NoResourceFoundException.class)
    public ResponseEntity<ApiError> handleMissingResource(NoResourceFoundException exception,
                                                          HttpServletRequest request,
                                                          HttpServletResponse servletResponse) throws IOException {
        if (BrowserErrorPages.send(request, servletResponse, HttpStatus.NOT_FOUND.value())) {
            return null;
        }
        return response(HttpStatus.NOT_FOUND, "resource_not_found", request);
    }

    @ExceptionHandler(HttpMediaTypeNotSupportedException.class)
    public ResponseEntity<ApiError> handleUnsupportedMediaType(HttpMediaTypeNotSupportedException exception,
                                                               HttpServletRequest request) {
        return response(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "unsupported_media_type", request, exception.getHeaders());
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ApiError> handleUnexpectedHttp(Exception exception, HttpServletRequest request,
                                                         HttpServletResponse servletResponse) throws IOException {
        ResponseEntity<ApiError> error = handleUnexpected(exception, request);
        return BrowserErrorPages.send(request, servletResponse, error.getStatusCode().value()) ? null : error;
    }

    public ResponseEntity<ApiError> handleUnexpected(Exception exception, HttpServletRequest request) {
        log.error("Unhandled API error for {} {}", request.getMethod(), request.getRequestURI(), exception);
        return response(HttpStatus.INTERNAL_SERVER_ERROR, "internal_error", request);
    }

    private ResponseEntity<ApiError> response(HttpStatus status, String code, HttpServletRequest request) {
        return response(status, code, request, HttpHeaders.EMPTY);
    }

    private ResponseEntity<ApiError> response(HttpStatus status, String code, HttpServletRequest request,
                                              HttpHeaders headers) {
        String message = messages.getMessage("error." + code, null, LocaleContextHolder.getLocale());
        return ResponseEntity.status(status).headers(headers).body(error(status, code, message, request));
    }

    private ResponseEntity<ApiError> response(HttpStatus status, String code,
                                              String message, HttpServletRequest request) {
        return ResponseEntity.status(status).body(error(status, code, message, request));
    }

    private ApiError error(HttpStatus status, String code, String message, HttpServletRequest request) {
        return new ApiError(Instant.now(), status.value(), code, message, request.getRequestURI());
    }

    private boolean hasCause(Throwable throwable, Class<? extends Throwable> causeType) {
        Throwable current = throwable;
        while (current != null) {
            if (causeType.isInstance(current)) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }
}
