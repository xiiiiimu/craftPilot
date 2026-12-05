package com.craftpilot.common;

import org.springframework.http.HttpStatus;

public class ApiFailure extends RuntimeException {
    private final HttpStatus status;
    private final String code;
    private final boolean retryable;

    private ApiFailure(HttpStatus status, String code, String message) {
        this(status, code, message, false);
    }

    private ApiFailure(HttpStatus status, String code, String message, boolean retryable) {
        super(message);
        this.status = status;
        this.code = code;
        this.retryable = retryable;
    }

    public static ApiFailure notFound() {
        return new ApiFailure(HttpStatus.NOT_FOUND, "NOT_FOUND", "Resource not found");
    }

    public static ApiFailure forbidden() {
        return new ApiFailure(HttpStatus.FORBIDDEN, "FORBIDDEN", "Insufficient permissions");
    }

    public static ApiFailure protectedOwner() {
        return new ApiFailure(HttpStatus.CONFLICT, "OWNER_MEMBERSHIP_PROTECTED", "Owner membership cannot be revoked");
    }

    public static ApiFailure idempotencyConflict() {
        return new ApiFailure(HttpStatus.CONFLICT, "IDEMPOTENCY_CONFLICT", "Command key was used for a different request");
    }

    public static ApiFailure conflict(String code, String message) {
        return new ApiFailure(HttpStatus.CONFLICT, code, message);
    }

    /** A conflict the caller may retry later (the response carries {@code retryable=true}). */
    public static ApiFailure retryableConflict(String code, String message) {
        return new ApiFailure(HttpStatus.CONFLICT, code, message, true);
    }

    public static ApiFailure unprocessable(String code, String message) {
        return new ApiFailure(HttpStatus.UNPROCESSABLE_ENTITY, code, message);
    }

    public static ApiFailure badGateway(String code, String message) {
        return new ApiFailure(HttpStatus.BAD_GATEWAY, code, message);
    }

    public static ApiFailure badRequest(String code, String message) {
        return new ApiFailure(HttpStatus.BAD_REQUEST, code, message);
    }

    public static ApiFailure unauthenticated(String code, String message) {
        return new ApiFailure(HttpStatus.UNAUTHORIZED, code, message);
    }

    public static ApiFailure invalid(String message) {
        return new ApiFailure(HttpStatus.UNPROCESSABLE_ENTITY, "INVALID_REQUEST", message);
    }

    public static ApiFailure unavailable(String code, String message) {
        return new ApiFailure(HttpStatus.SERVICE_UNAVAILABLE, code, message);
    }

    public static ApiFailure gone(String code, String message) {
        return new ApiFailure(HttpStatus.GONE, code, message);
    }

    public HttpStatus status() {
        return status;
    }

    public String code() {
        return code;
    }

    public boolean retryable() {
        return retryable;
    }
}
