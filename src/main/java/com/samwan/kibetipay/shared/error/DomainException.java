package com.samwan.kibetipay.shared.error;

/**
 * Base for business-rule failures. Each subclass maps to one HTTP status and a stable
 * machine-readable {@code code} that clients can switch on (exposed in ProblemDetail).
 */
public abstract class DomainException extends RuntimeException {

    private final String code;

    protected DomainException(String code, String message) {
        super(message);
        this.code = code;
    }

    public String code() {
        return code;
    }

    /** 403: the operation is forbidden by policy. */
    public static class Forbidden extends DomainException {
        public Forbidden(String code, String message) {
            super(code, message);
        }
    }

    /** 404 */
    public static class NotFound extends DomainException {
        public NotFound(String code, String message) {
            super(code, message);
        }
    }

    /** 409: state conflicts (duplicate wallet, transfer not in expected state). */
    public static class Conflict extends DomainException {
        public Conflict(String code, String message) {
            super(code, message);
        }
    }

    /** 422: request is well-formed but violates a business rule. */
    public static class RuleViolation extends DomainException {
        public RuleViolation(String code, String message) {
            super(code, message);
        }
    }

    /** 503: a dependency the request needs (such as the AI model) failed; retrying later may work. */
    public static class Unavailable extends DomainException {
        public Unavailable(String code, String message, Throwable cause) {
            super(code, message);
            initCause(cause);
        }
    }

    /** 429: the caller sent too many requests of this kind; retrying later works. */
    public static class TooManyRequests extends DomainException {
        public TooManyRequests(String code, String message) {
            super(code, message);
        }
    }
}
